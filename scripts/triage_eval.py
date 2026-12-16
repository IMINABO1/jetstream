#!/usr/bin/env python3
"""Scores models at telling speech meant for JetStream from everything else, on the labelled set in triage_set.json.

  python scripts/triage_eval.py --check
  python scripts/triage_eval.py --model claude-haiku-5-5
  python scripts/triage_eval.py --model gpt-6-luna
  python scripts/triage_eval.py --model typesafe/jev-1.13

The set covers speech heard while idle, during a task and while a question waits; each is scored
on its own, and --moment picks one. --check sends nothing and needs no key: it checks the set and
the rules that need no model, and with --show prints what a model would be sent.

The prompts and the rules that need no model are read from the app's own Kotlin, so this measures
the sorting that ships. It does not cover what Attention.kt settles before asking a model while
idle: "hey JetStream", a tap on the microphone and plain commands. Keys come from the environment or the repository's .env file
(ANTHROPIC_API_KEY, OPENAI_API_KEY, OPENROUTER_KEY or OPENROUTER_API_KEY) and are never printed.
"""
import argparse, json, os, re, statistics, sys, time, urllib.error, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KOTLIN = os.path.join(ROOT, "agent-core/src/main/kotlin/dev/jetstream/core")
PROMPTS = {"working": "PROMPT", "idle": "IDLE_PROMPT", "asking": "ASKING_PROMPT"}
# For each moment, what it costs to be wrong: acting on side talk, and losing what was meant for JetStream.
ACTING = {"working": {"CORRECTION", "STOP"}, "idle": {"REQUEST"}, "asking": {"ANSWER", "STOP"}}
JEV_FLOOR = 0.9
PRICES = {"claude-haiku-5-5": (0.10, 0.50), "gpt-6-luna": (0.10, 0.50), "gpt-6.1-terra": (1.0, 5.0), "typesafe/jev-1.13": (0.042, 0.0)}


def key(*names):
    env = {}
    try:
        for line in open(os.path.join(ROOT, ".env"), encoding="utf-8"):
            m = re.match(r"\s*([A-Z_]+)\s*=\s*(.*)$", line)
            if m and m.group(2).strip():
                env[m.group(1)] = m.group(2).strip().strip("\"'")
    except OSError:
        pass
    for name in names:
        value = os.environ.get(name) or env.get(name)
        if value:
            return value
    sys.exit("no key: set one of " + ", ".join(names))


def kotlin(name):
    return open(os.path.join(KOTLIN, name), encoding="utf-8").read()


def prompt(moment):
    return re.search(r'const val ' + PROMPTS[moment] + r' = """(.*?)"""', kotlin("agent/Triage.kt"), re.S).group(1)


def labels(system):
    return re.findall(r"^([A-Z_]+): ", system, re.M)


def local_rules():
    words = lambda text: set(re.findall(r'"([^"]+)"', text))
    spoken, triage = kotlin("agent/SpokenCommand.kt"), kotlin("agent/Triage.kt")
    commands = {label: words(re.search(label + r" to setOf\((.*?)\)", spoken, re.S).group(1)) for label in ("STOP", "PAUSE", "RESUME")}
    hums = words(re.search(r"HUMS = setOf\((.*?)\)\n", triage, re.S).group(1))
    murmurs = hums | words(re.search(r"BACKCHANNEL = HUMS \+ setOf\((.*?)\n        \)", triage, re.S).group(1))
    stopping = words(re.search(r"STOPPING = setOf\((.*?)\)\n", kotlin("attention/Attention.kt"), re.S).group(1))
    never_mind = words(re.search(r"NEVER_MIND = setOf\((.*?)\)\n", kotlin("attention/Attention.kt"), re.S).group(1))

    def command(said):
        plain = re.sub(r" +", " ", re.sub(r"[^a-z ]", "", said.lower())).strip()
        plain = plain.removeprefix("okay ").removeprefix("ok ").removesuffix(" please")
        return next((label for label, group in commands.items() if plain in group), None)

    def local(task, said):
        """What the app decides without a model, or None."""
        moment = task.get("moment", "working")
        spaced = re.sub(r" +", " ", re.sub(r"[^a-z']", " ", said.lower())).strip()
        each = spaced.split()
        if command(said) == "STOP" or ("stop" in each and set(each) <= stopping):
            return "STOP"
        while each and each[0] in hums:
            each.pop(0)
        hum = not spaced or spaced in hums
        if moment == "asking":
            return "IGNORE" if hum or command(said) == "PAUSE" else None
        murmur = "IGNORE" if hum or not each or " ".join(each) in murmurs else None
        if moment == "idle":
            if hum or command(said) == "PAUSE" or spaced in never_mind:
                return "IGNORE"
            # "Yes" means something only when the last reply ended in a question.
            last = task.get("recent", [])[-1:]
            asked = last and last[0]["reply"].endswith("?") and last[0]["seconds_ago"] < 30
            return None if asked else "IGNORE" if command(said) else murmur
        return command(said) or murmur
    return local


def describe(task, said):
    """The same text as Triage.describe in the app."""
    moment = task.get("moment", "working")
    if moment == "idle":
        lines = ["JetStream is idle: no task is running."]
    elif moment == "asking":
        lines = [f'JetStream\'s question: "{task["question"]}"']
    else:
        lines = ["Task the user gave: " + task["request"]]
        if task["plan"]:
            lines.append("Plan:")
            lines += [f"- [{status}] {title}" for status, title in task["plan"]]
        if task["doing"]:
            lines.append("Doing right now: " + task["doing"])
    if task.get("recent"):
        lines.append("Earlier:")
        lines += [f'- {r["seconds_ago"]} s ago, asked "{r["request"]}", ended with "{r["reply"]}"' for r in task["recent"]]
    if "active_seconds_ago" in task:
        lines.append(f'JetStream last said something {task["active_seconds_ago"]} s ago.')
    if task.get("heard"):
        lines.append("Heard just before, oldest first:")
        lines += [f'- {h["seconds_ago"]} s ago, {h["taken"]}: "{h["said"]}"' for h in task["heard"]]
    lines.append(f'Heard: "{said}"')
    return "\n".join(lines)


def post(url, headers, body):
    request = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json", **headers})
    for attempt in range(3):
        started = time.perf_counter()
        try:
            with urllib.request.urlopen(request, timeout=30) as reply:
                return json.load(reply), (time.perf_counter() - started) * 1000
        except urllib.error.HTTPError as e:
            sys.exit(f"HTTP {e.code} from {url.split('/')[2]}: {e.read().decode(errors='replace')[:300]}")
        except OSError as e:
            # A dropped connection is not an answer; one that keeps dropping ends the run.
            if attempt == 2:
                sys.exit(f"no connection to {url.split('/')[2]}: {e}")


def anthropic(model, system, text):
    reply, ms = post("https://api.anthropic.com/v1/messages",
                     {"x-api-key": key("ANTHROPIC_API_KEY"), "anthropic-version": "2023-06-01"},
                     {"model": model, "max_tokens": 60, "system": system, "thinking": {"type": "disabled"},
                      "output_config": {"effort": "low"}, "messages": [{"role": "user", "content": text}]})
    usage = reply["usage"]
    tokens_in = usage["input_tokens"] + usage.get("cache_read_input_tokens", 0) + usage.get("cache_creation_input_tokens", 0)
    return "".join(b.get("text", "") for b in reply["content"]), ms, tokens_in, usage["output_tokens"]


def openai(model, system, text):
    reply, ms = post("https://api.openai.com/v1/responses", {"Authorization": "Bearer " + key("OPENAI_API_KEY", "OPENAI_KEY")},
                     {"model": model, "instructions": system, "input": text, "reasoning": {"effort": "none"},
                      "max_output_tokens": 120, "store": False})
    out = "".join(c.get("text", "") for item in reply["output"] if item["type"] == "message" for c in item["content"])
    return out, ms, reply["usage"]["input_tokens"], reply["usage"]["output_tokens"]


def jev(model, system, text):
    criteria = dict(re.findall(r"^([A-Z_]+): (.*)$", system, re.M))
    reply, ms = post("https://openrouter.ai/api/v1/decisions", {"Authorization": "Bearer " + key("OPENROUTER_KEY", "OPENROUTER_API_KEY")},
                     {"model": model, "state": text, "questions": {"kind": {
                         "type": "choice", "instructions": system.split("\n\n")[0], "criteria": criteria}}})
    answer = reply.get("answers", {}).get("kind", {})
    label = answer.get("choice") if answer.get("choice") in criteria else "UNSURE"
    # Jev says how sure it is, so the fail-safe is applied here, as JevJudge does: acting needs a sure answer, and so does dropping speech during a task.
    to_be_sure = {"CORRECTION", "STOP", "REQUEST", "ANSWER"} | ({"IGNORE"} if "CORRECTION" in criteria else set())
    if label in to_be_sure and answer.get("probabilities", {}).get(label, 0) < JEV_FLOOR:
        label = "UNSURE"
    usage = reply.get("usage", {})
    return label, ms, usage.get("prompt_tokens", usage.get("input_tokens", 0)), 0


def score(moment, rows, tasks, model, call, show, timeout=None, started=frozenset()):
    system, local = prompt(moment), local_rules()
    offered = labels(system)
    right = lost = wrongly = locally = tokens_in = tokens_out = late = 0
    times, misses = [], []
    for row in rows:
        got = local(tasks[row["task"]], row["said"])
        if not got and moment == "idle" and row["said"] in started:
            got = "REQUEST"
        if got:
            locally += 1
        elif call is None:
            if show:
                print(describe(tasks[row["task"]], row["said"]) + f'\n  -> {"/".join(row["expect"])}\n')
            continue
        else:
            reply, ms, t_in, t_out = call(model, system, describe(tasks[row["task"]], row["said"]))
            word = re.sub(r"[^A-Z_]", "", (reply.strip().splitlines() or [""])[0].upper())
            got = word if word in offered else "UNSURE"
            if timeout and ms > timeout:
                got, late = "UNSURE", late + 1
                row["slow"] = word
            times.append(ms)
            tokens_in += t_in
            tokens_out += t_out
        ok = got in row["expect"]
        row["got"] = got
        right += ok
        lost += got == "IGNORE" and not ok
        wrongly += got in ACTING[moment] and set(row["expect"]) <= {"IGNORE", "UNSURE"}
        if not ok:
            slow = f'  (too slow; it said {row["slow"] or "nothing"})' if "slow" in row else ""
            misses.append(f'  {got:<10} expected {"/".join(row["expect"]):<24} "{row["said"]}"{slow}')
    if call is None:
        print(f"{moment}: {len(rows)} sentences, {locally} settled on the device ({right} rightly), {len(rows) - locally} would be sent")
    else:
        price_in, price_out = PRICES.get(model, (0, 0))
        cost = (tokens_in * price_in + tokens_out * price_out) / 1_000_000
        times.sort()
        speed = f"median {statistics.median(times):.0f} ms, 90th percentile {times[int(len(times) * 0.9) - 1]:.0f} ms, " if times else ""
        print(f"{model}, {moment}: {right}/{len(rows)} right ({100 * right / len(rows):.0f}%), {lost} meant for JetStream but ignored, "
              f"{wrongly} side talk acted on; {locally} settled on the device, {len(times)} sent to the model: {speed}"
              f"${cost / max(len(times), 1) * 1000:.3f} per 1000 utterances")
        if moment == "idle":
            # A sentence that can only be a request and still comes back UNSURE costs the user a tap on "Was that for me?".
            requests = [row for row in rows if row["expect"] == ["REQUEST"]]
            taps = sum(row["got"] == "UNSURE" for row in requests)
            slow_taps = sum(row["got"] == "UNSURE" and "slow" in row for row in requests)
            print(f"  plain requests that need a tap: {taps}/{len(requests)} ({100 * taps / max(len(requests), 1):.0f}%)"
                  + (f", {slow_taps} of them only because the answer took longer than {timeout} ms ({late} answers did)" if timeout else "") + f"; spent ${cost:.4f}")
    if misses and (show or call is None):
        print("\n".join(misses))
    return not misses


TAKEN = {"REQUEST": "taken as a request", "IGNORE": "ignored, not for JetStream", "UNSURE": "unclear, the user was asked"}


def plain(text):
    return re.sub(r"[^a-z0-9 ]", "", text.lower().replace("wi-fi", "wifi")).strip()


def converse(data, model, call, show, history):
    """Each conversation sentence by sentence, as the app hears it: the judge is told what it made of the sentences before."""
    system, local = prompt("idle"), local_rules()
    offered = labels(system)
    right = lost = wrongly = total = 0
    for talk in data.get("conversations", []):
        heard, clock = [], 0
        for turn in talk["turns"]:
            clock += turn["after"]
            task = {"moment": "idle"}
            if history:
                task["heard"] = [{"said": h["said"], "taken": h["taken"], "seconds_ago": clock - h["at"]} for h in heard[-6:] if clock - h["at"] < 90]
            got = local(task, turn["said"])
            if not got:
                reply, _, _, _ = call(model, system, describe(task, turn["said"]))
                word = re.sub(r"[^A-Z_]", "", (reply.strip().splitlines() or [""])[0].upper())
                got = word if word in offered else "UNSURE"
            heard.append({"said": turn["said"], "taken": TAKEN[got], "at": clock})
            ok = got in turn["expect"]
            total, right = total + 1, right + ok
            lost += got == "IGNORE" and "REQUEST" in turn["expect"]
            wrongly += got == "REQUEST" and "REQUEST" not in turn["expect"]
            if show and not ok:
                print(f'  {got:<8} expected {"/".join(turn["expect"]):<16} in "{talk["name"]}": "{turn["said"]}"')
    print(f"{model}, conversations, {'told' if history else 'not told'} what was heard before: {right}/{total} sentences right, "
          f"{wrongly} acted on wrongly, {lost} ignored wrongly")


def is_repair_of(repaired, heard):
    """The same check as Triage.isRepairOf in the app."""
    words = lambda text: re.sub(r"[^a-z' ]", " ", text.lower().replace("\u2019", "'")).split()
    was, now = words(heard), words(repaired)
    if was == now or len(now) > len(was) + 2 or len(now) * 2 < len(was):
        return False
    kept = sum(w in now for w in was) + sum(w in was for w in now)
    return kept * 2 >= len(was) + len(now) or len(was) <= 4


def consonants(text):
    """The same folding as Triage.consonants in the app."""
    for a, b in (("x", "ks"), ("ph", "f"), ("ch", "x"), ("sh", "x"), ("th", "t")):
        text = text.replace(a, b)
    sounds = [s for s in ({"b": "P", "p": "P", "d": "D", "t": "T", "g": "K", "k": "K", "c": "K", "q": "K", "s": "S", "z": "S", "x": "X", "j": "X",
                           "f": "F", "v": "F", "m": "M", "n": "N", "l": "L", "r": "R", "w": "W"}.get(c) for c in text) if s]
    return "".join(s for i, s in enumerate(sounds) if i == 0 or sounds[i - 1] != s)


def names_sound_alike(repaired, heard, names, apps):
    """The same check as Triage.namesSoundAlike in the app."""
    words = lambda text: re.sub(r"[^a-z' ]", " ", text.lower().replace("\u2019", "'")).split()
    was, now = words(heard), words(repaired)
    added = [w for w in now if w not in was]
    brought = lambda listed: [name for name in listed if any(t in added for t in words(name))]
    if not brought(names) and not brought(apps):
        return True
    others = [n for listed in (names, apps) if brought(listed) for n in listed if n not in brought(listed)]

    def alike(a, b):
        row = list(range(len(b) + 1))
        for i in range(1, len(a) + 1):
            nxt = [i] + [0] * len(b)
            for j in range(1, len(b) + 1):
                nxt[j] = min(row[j] + 1, nxt[j - 1] + 1, row[j - 1] + (a[i - 1] != b[j - 1]))
            row = nxt
        return 1 - row[len(b)] / max(len(a), len(b)) if a or b else 0.0

    heard_as = consonants("".join(w for w in was if w not in now))
    score = alike(heard_as, consonants("".join(added)))
    return score >= 0.5 and not any(alike(heard_as, consonants(name.lower())) > score for name in others)


def repair(data, model, call, show):
    """Whether the repair turns a misheard sentence into what was said, and leaves the rest alone. Scored by kind of error."""
    system = re.search(r'const val REPAIR_PROMPT = """(.*?)"""', kotlin("agent/Triage.kt"), re.S).group(1)
    set_ = data["mishearings"]
    times, tokens_in, tokens_out = [], 0, 0
    for name, rows in (("synthetic", set_["rows"]), ("from a real session", set_["patterns"])):
        tally = {}
        for row in rows:
            lines = ["Installed apps: " + ", ".join(set_["apps"]), "Names on screen or used before: " + ", ".join(set_["names"])]
            others = [r for r in row.get("readings", []) if r.strip() != row["said"].strip()]
            if others:
                lines.append("Other readings from the recognizer: " + "; ".join(f'"{r}"' for r in others))
            lines.append(f'Heard: "{row["said"]}"')
            reply, ms, t_in, t_out = call(model, system, "\n".join(lines))
            times.append(ms); tokens_in += t_in; tokens_out += t_out
            got = (reply.strip().splitlines() or [""])[0].strip('" ')
            if not is_repair_of(got, row["said"]) or not names_sound_alike(got, row["said"], set_["names"], set_["apps"]):
                got = row["said"]
            ok = plain(got) == plain(row.get("meant", row["said"]))
            # The costly miss: a sentence turned into something that was not said.
            changed_wrongly = not ok and plain(got) != plain(row["said"])
            t = tally.setdefault(row.get("kind", "all"), {"fixed": 0, "to_fix": 0, "kept": 0, "to_keep": 0, "wrong": 0})
            t["to_fix" if "meant" in row else "to_keep"] += 1
            t["fixed" if "meant" in row else "kept"] += ok
            t["wrong"] += changed_wrongly
            if show and not ok:
                print(f'  [{row.get("kind", name)}] "{row["said"]}" {"changed to" if changed_wrongly else "left as"} "{got}"; meant "{row.get("meant", row["said"])}"')
        for kind, t in tally.items():
            print(f'{model}, repair, {name}{"" if kind == "all" else ", " + kind}: {t["fixed"]}/{t["to_fix"]} repaired, '
                  f'{t["kept"]}/{t["to_keep"]} left alone rightly, {t["wrong"]} changed to something not said')
    price_in, price_out = PRICES.get(model, (0, 0))
    times.sort()
    print(f"{len(times)} calls: median {statistics.median(times):.0f} ms, 90th percentile {times[int(len(times) * 0.9) - 1]:.0f} ms; "
          f"spent ${(tokens_in * price_in + tokens_out * price_out) / 1_000_000:.4f}")


def check(data):
    """Mistakes in the set itself: a label that its moment's prompt does not offer, or a sentence listed twice."""
    problems, seen = [], set()
    for row in data["utterances"]:
        moment = data["tasks"][row["task"]].get("moment", "working")
        unknown = set(row["expect"]) - set(labels(prompt(moment)))
        if unknown or not row["expect"]:
            problems.append(f'"{row["said"]}": {unknown or "no label"} cannot happen while {moment}')
        if (row["task"], row["said"]) in seen:
            problems.append(f'"{row["said"]}" is listed twice')
        seen.add((row["task"], row["said"]))
    return problems


def main():
    parser = argparse.ArgumentParser()
    which = parser.add_mutually_exclusive_group(required=True)
    which.add_argument("--model")
    which.add_argument("--check", action="store_true", help="check the set and the rules that need no model; sends nothing")
    parser.add_argument("--moment", choices=list(PROMPTS), help="only speech heard in this moment")
    parser.add_argument("--show", action="store_true", help="list every miss")
    parser.add_argument("--conversations", choices=["told", "untold"], help="score the conversations, with or without telling the judge what it heard before")
    parser.add_argument("--repair", action="store_true", help="score the corrected sentence on the misheard ones")
    parser.add_argument("--held-out", action="store_true", help="only the sentences that no prompt or rule was written against")
    parser.add_argument("--batch", type=int, default=1, help="only sentences added in this round of tuning or later")
    parser.add_argument("--timeout", type=int, help="count an answer slower than this many ms as UNSURE, as the app does")
    parser.add_argument("--started", help="a file listing the idle sentences the app starts without a model, one a line; "
                                          "the test IdleSetTest writes it to agent-core/build/idle-started.txt")
    args = parser.parse_args()
    data = json.load(open(os.path.join(ROOT, "scripts/triage_set.json"), encoding="utf-8"))
    problems = check(data)
    if problems:
        sys.exit("\n".join(problems))
    started = frozenset(open(args.started, encoding="utf-8").read().splitlines()) if args.started else frozenset()
    call = None if args.check else jev if "jev" in args.model else openai if args.model.startswith("gpt") else anthropic
    if args.model and (args.conversations or args.repair):
        if not call or call is jev:
            sys.exit("conversations and repair need a model that writes text")
        if args.conversations:
            converse(data, args.model, call, args.show, args.conversations == "told")
        if args.repair:
            repair(data, args.model, call, args.show)
        return
    fine = True
    for moment in [args.moment] if args.moment else PROMPTS:
        rows = [row for row in data["utterances"] if data["tasks"][row["task"]].get("moment", "working") == moment
                and (row.get("held_out", False) or not args.held_out) and row.get("batch", 1) >= args.batch]
        if not rows:
            continue
        fine &= score(moment, rows, data["tasks"], args.model, call, args.show, args.timeout, started)
    if args.check and not fine:
        sys.exit(1)


if __name__ == "__main__":
    main()
