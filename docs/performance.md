# Performance

How long JetStream takes, where the time goes, and what each change bought. Every number here was
measured with [`scripts/benchmark.py`](../scripts/benchmark.py); nothing is estimated.

## How it is measured

The app times every step itself and keeps doing so in normal use:

- After each task the transcript gets one line: total time, number of model requests, and the split
  between the model, reading the screen, acting and waiting for the screen.
- `adb logcat -s JetStream` has a `timing: step` line per model request (screenshot and element list,
  time to the first byte of the reply, time to the full reply, time acting, time waiting for the screen,
  input, cached and output tokens, the tools called), one line per action with its duration, a
  `timing: task` line, and for speech a `voice:` line per utterance (below).

The benchmark types four fixed requests through the debug receiver, each from the home screen in a
new conversation, then checks the result from outside the app (`cmd uimode night`, the notification
list, the element dump) and puts dark theme and Do Not Disturb back:

1. `turn on dark theme`
2. `open Settings and search for bluetooth`
3. `turn on Do Not Disturb, then turn it off again`
4. `open the Clock app and start a 10 second timer`

```
python scripts/benchmark.py --serial emulator-5554 --label "my run" --instant false --warm
```

Add `--learned` to measure a first run against its repeat; see [Learned shortcuts](#learned-shortcuts).
Without it the script switches learned shortcuts off, so that every run measures the model.

`--model`, `--effort`, `--fast`, `--think`, `--long-edge` pick what is compared; `--instant false`
sends every request to the model so the model path is what gets measured; `--warm` does what opening
the microphone does a few seconds before a spoken request.

All runs below are on the Pixel Tablet emulator (Android 17, 2560x1600, software rendering) on one
PC, over home Wi-Fi, in December 2026. The emulator draws slowly: opening a settings page and
re-theming it takes it two to three seconds, which shows up as "acting". The real tablet has its own section below. Each configuration was run once or twice, so differences
of a second or two between rows are noise, and "4 of 4" means four tasks, not a success rate.

## Before

`claude-fable-5-2`, low effort, the pipeline as it was (one screenshot per step, coordinates only,
a fixed 0.6 s pause after every step):

| Task | Result | Total s | Requests | Actions | Model s | Screen s | Acting s | Waiting s | Cost |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| dark theme | ok | 22.6 | 8 | 7 | 13.0 | 3.4 | 1.8 | 4.3 | $0.25 |
| search | ok | 17.7 | 4 | 4 | 8.6 | 2.2 | 5.1 | 1.8 | $0.15 |
| Do Not Disturb | ok | 19.3 | 6 | 8 | 12.8 | 2.3 | 1.1 | 3.0 | $0.22 |
| timer | ok | 14.2 | 4 | 5 | 8.4 | 1.2 | 2.8 | 1.8 | $0.15 |
| **Sum** | | **73.8** | **22** | | 42.8 | 9.1 | 10.8 | 10.9 | **$0.77** |

Per request: 1.4 s to the first byte, 1.9 s to the full reply, 0.4 s reading the screen, 0.5 s
waiting. The model was 58% of the time, and the cost was not one slow request but the number of
them: eight round trips to flip one switch. Prompt caching already worked inside a task (9.1k of
12.1k input tokens per request read from cache).

## After

Same model and effort, model path only (`--instant false --warm`):

| Task | Result | Total s | Requests | Actions | Model s | Screen s | Acting s | Waiting s | Cost |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| dark theme | ok | 6.9 | 1 | 3 | 2.6 | 0.3 | 4.0 | 0.0 | $0.09 |
| search | ok | 14.2 | 3 | 4 | 6.2 | 1.5 | 5.2 | 1.2 | $0.10 |
| Do Not Disturb | ok | 20.8 | 4 | 10 | 9.9 | 1.4 | 8.5 | 0.9 | $0.13 |
| timer (fast mode run) | ok | 3.9 | 1 | 3 | 1.7 | 0.2 | 2.0 | 0.0 | $0.06 |
| **Sum** | | **45.8** | **9** | | | | | | **about $0.35** |

The first three rows are one standard-speed run. The timer row comes from the fast-mode run below,
because the direct timer tool was added after the standard-speed run (which took 28.2 s and seven
requests through the Clock app's own screens); at standard speed it should be a few tenths slower.

With instant commands on, which is the default, "turn on dark theme" does not reach the model: 3.6 s,
no request, no cost.

Two tasks got much faster and two did not. Search and Do Not Disturb still need the model to look at
a screen it could not predict (this Android version puts Do Not Disturb behind a "Modes" page whose
"Turn on now" button is not in the accessibility tree at all), so they still take three or four
round trips.

## On a real Pixel Tablet

The owner's Pixel Tablet (Android 17), same Wi-Fi, Fable 5.2 at low effort, model path only. The
timer task was left out there because the benchmark force-stops the Clock app around it.

| Task | Result | Total s | Requests | Actions | Model s | Screen s | Acting s | Waiting s | Cost |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| dark theme | ok | 6.1 | 1 | 3 | 2.6 | 0.6 | 2.8 | 0.0 | $0.04 |
| dark theme, instant command | ok | 2.0 | 0 | | | | | | $0.00 |
| search | ok | 8.3 | 2 | 3 | 4.2 | 0.8 | 2.2 | 1.0 | $0.07 |
| Do Not Disturb, first run | ok | 72.7 | 13 | 23 | 32.0 | 5.3 | 28.7 | 6.6 | $0.48 |
| Do Not Disturb, after the fix below | ok | 41.8 | 10 | 18 | 22.6 | 4.7 | 10.0 | 4.3 | $0.37 |

Do Not Disturb is the slow one, and it is slow for a reason the direct tools cannot fix yet. On this
Android version it is a "mode" with a "Turn on now" button that the accessibility tree does not
contain, and the first run spent 28.7 s on label lookups that could never succeed: each took 3 to 4
seconds because reading the tree on a busy device is slower than on the emulator. Lookups are now
capped at 1.2 s, the failure message tells the model to tap by coordinates when it can see the
target, and the list of labels it returns starts with the window in use and not the status bar.
That took the task to 41.8 s. It is still ten round trips of looking and tapping, which is what
every task was before this work.

## What each change bought

In the order they went in. "Requests" is model round trips for the four tasks.

| Change | Measured effect |
| --- | --- |
| Tools that act by label and check themselves: `open_settings`, `set_toggle`, `tap_text`, `scroll_to_text`; a prompt that asks for several actions per reply | Dark theme: 8 requests to 1. |
| `finish`: the last call of a reply ends the task when every other call in it confirmed its own result | Removes the closing "done" request, about 2 s per task that qualifies. A reply that only ticks its own checklist, or includes a plain tap, does not qualify. |
| Wait for the screen to go quiet (no accessibility events for 250 ms, capped at 1.5 s) instead of a fixed 600 ms | Waiting per request 0.50 s to about 0.25 s on still screens. |
| Stop a batch at its first failed action | A failed lookup costs 1.2 s once, not once per remaining action, and nothing is tapped on a screen it was not chosen for. |
| A cache breakpoint on the instructions and tools, and one shared HTTP client | A new task used to pay full price for 5.6k tokens and open a new connection. Now the first request of a task reads them from cache (6.3k of 8.5k tokens cached). |
| Warm-up when the microphone opens and when the service starts: a one-token request that opens the connection and fills the cache | The first request after a cold start took 5 to 11 s; warmed, it took 1.8 to 2.6 s in three runs out of four. Cost: a cache write when cold (about 6 cents on Fable, a tenth of a cent on Haiku) that the task would otherwise have paid itself, a cache read when warm. |
| `set_timer`, `set_alarm`, `open_url` through Android intents | Timer: 14 to 28 s and 4 to 7 requests down to 3.4 to 3.9 s and 1 request. |
| Instant commands: "open X", "go home", "go back", and six common switches handled on the device | 3.6 s for dark theme with no model request. Falls back to the model when the device does not match. |
| Approvals only before deleting | No direct timing effect in these tasks; it removes a spoken question and a wait from every send. It also uncovered a false stop: the keyboard's Delete key counted as a risky button when pressing enter. |

Tried and not adopted:

- **Smaller screenshots.** Long edge 1344, 1024 and 768 gave the same time to first byte (1.00,
  1.01 and 0.99 s over 23, 21 and 21 requests on Haiku). Reading the screen took 0.67, 0.63 and
  0.49 s, so the smallest size saves under 0.2 s a step. The default stays 1344, which reads small
  text better; the slider in Settings is there for anyone who wants the trade.
- **Text-only observation** (element list by default, screenshot on request). Taking the screenshot
  is 0.2 to 0.3 s of each step, so that is the most it could save, and the Do Not Disturb page above
  shows the price: its main button exists only in the picture. Not built.
- **Acting while the reply is still streaming.** Replies here are about 150 tokens; the gap between
  first byte and full reply is 0.4 to 1.1 s and the first action could start at most that much
  sooner. Not built; it would also complicate what happens when you speak mid-reply.
- **Turning thinking off on Haiku.** Quicker per request (1.4 s against 1.7 s) but it then finished
  2 of 4, then 3 of 4 twice, by declaring tasks done early.

## Learned shortcuts

**Not measured on a device yet.** This section says how the feature works and how to measure it.

Most of a slow task is round trips: JetStream sends a screenshot, waits for the model, acts, and
sends the next one. A request you have made before does not need that conversation again. When a run
works, JetStream saves the actions, and the next time you make the same request it repeats them on
the device. In a unit test with a stand-in Settings app, a task that took ten model requests the first
time took none the second time. That is a count of requests, not a time.

Requests that a [direct command](#direct-commands) covers gain little from this: "turn on Do Not
Disturb" takes one model request with Do Not Disturb access granted, and none as an instant command.
Shortcuts are for what has no direct command, or where that access was not granted.

### What a repeat checks

Each saved step carries the screen that it was chosen for. JetStream looks before every step, and the
first step that does not fit hands the task to the model, with a list of what was already done.

| Step | What has to match |
| --- | --- |
| Open an app or a settings page, go home, open Quick Settings or notifications, start a timer, `set_system`, wait | Nothing. The step does not depend on what is in front. |
| `set_toggle`, `scroll_to_text` on a page that the earlier steps led to | The app, and for a switch the label it was found by. `set_toggle` reads the switch and leaves it alone when it is already right. |
| The same two anywhere else, `tap_text`, `type_text`, back, recents, enter | The app, the display size, and every element in the window in use, with its state: checked, enabled, focused, "On", "Selected". |
| A tap, double tap, long press or swipe by coordinates | All of the above, and the picture around the finger. |

"Anywhere else" means at the start of a run, and after opening an app, which shows whatever was open in
it last. Otherwise "mute Alice" could mute Bob, because his chat has a switch with the same label.

Digits on screen are ignored, because clocks, percentages and counts move by themselves. They do count
on the row being touched, and everywhere when the request itself has a number in it.

The picture check exists because of Do Not Disturb. Its "Turn on now" button is not in the element
list, so it is likely that the list looks the same whether Do Not Disturb is on or off. A repeated
tap could then turn it off. JetStream therefore compares the 256x96 screenshot pixels around the tap,
as 6144 brightness values from 0 to 255, and none may differ by more than 16. With the two labels drawn
in 318 fonts at three sizes, some value always differed by 28 or more, also in the smallest screenshot,
and the same button captured twice did not differ at all. The real button has not been tried.

After the last step the screen also has to be the one on which the first run ended. If it is not, the
model looks and finishes.

### Which runs are saved

The model saying "done" is not enough, because Haiku said it too early in the runs below. A run is
saved only when all of these hold:

- It did something. A run that only used `open_app` or `open_settings` is not saved, because that is what stopping early looks like.
- Every touch had an effect that JetStream can see: the element list changed, or the picture around the finger did. A touch without one may have flipped a switch whose state cannot be read.
- No touch only moved a number. How often to press a plus button depends on where it started.
- No action half worked, the model's checklist has nothing left open, and you did not add to the request while it ran.
- The run before it finished. Otherwise this one may only have done what was left.
- You were not asked anything, no password field was on screen, and no protected app was in front.
- Typed text, timer lengths and levels such as brightness come from your own words.
- It did not use an alarm, a link, a hand-off to another app, the clipboard, or a media key. Play and pause are one key, so a repeat could do the opposite.
- The request is a command that names its subject, such as "turn on Do Not Disturb". Questions, "the latest", "tomorrow", "turn it off" and "go ahead" are left to the model, because they mean something else each time.
- The reply does not ask anything, does not say that something failed, and does not report a number that you did not say.

A run that changed fewer things than you asked for is saved but marked, because the model may have found
something as you wanted it already. "Turn on dark theme and Bluetooth" with Bluetooth already on is one
such run. Its repeat ends with one model request to check the result. If the model then has to act, the
shortcut is dropped.

A shortcut belongs to the app that was in front when you asked, because the same words can mean
something else in another app. With "Also ask before sending and paying" on, shortcuts learned while it
was off are not used.

These checks cannot prove that the run did what you meant. A shortcut is therefore dropped as soon as
it stops fitting after it has started, when you stop it or talk over it, and when the next thing you
say is a complaint such as "that didn't work" or "it's still off". If the very first screen does not
fit, the shortcut is kept.

### What is stored

The request, the app it was made from, the actions (with typed text and tapped labels), digests of the
screens, and for coordinate taps the small brightness patch. They stay in the app's private
preferences, which are excluded from cloud backup and device transfer. Only the 30 most recent are
kept. Turn the feature off or forget everything under **Settings > Model > Learned shortcuts**. If a repeat stops halfway,
the steps already done are sent to the model provider, as any task is.

### Measure it on the tablet

Install a debug build that has an API key saved. Leave Do Not Disturb access off under **Settings >
Direct controls**, or `dnd_on` will measure the direct command and not the screens. Then run from the
repository root:

```
adb devices
python3 scripts/benchmark.py --serial SERIAL --label "Pixel Tablet, learned shortcuts" --instant false --warm --learned --tasks dnd_on,search
```

Replace `SERIAL` with the tablet's serial number from the first command. `dnd_on` turns Do Not Disturb
on and reads the result from Android. Each task runs twice: "first" with its shortcut forgotten, and
"repeat". Add `--repeat 3` for three pairs of each. The last lines compare requests and seconds, and
give the reason if a run was not saved or a repeat stopped. Check that every row says `ok`. `dnd` is
refused with `--learned`, because it ends as it began and a repeat that did nothing would look right.

To see why a repeat stopped, run `adb logcat -s JetStream | grep shortcut`.

## Models

Model path only. "Verified" is how many of the four tasks the check outside the app confirmed.

| Setup | Sum of 4 tasks | Requests | Per request: first byte / full reply | Verified | Cost |
| --- | --- | --- | --- | --- | --- |
| Fable 5.2, low effort, fast mode | 42.2 s | 9 | 1.5 s / 1.9 s | 4 of 4 | $0.57 |
| Fable 5.2, low effort (default) | about 46 s (see "After") | 9 | 1.2 s / 2.3 s | 4 of 4 | about $0.35 |
| Haiku 5.5, low effort, thinking on | 44.9 s | 10 | 1.0 to 1.8 s / 1.6 to 2.4 s | 3 of 4 | $0.02 |
| Haiku 5.5, low effort, thinking off | 34.6 s (mean of 2 runs) | 10 | 1.0 s / 1.4 s | 3 of 4, twice | $0.02 |
| Sonnet 5.5, low effort, thinking off between tools (before the timer tool) | 79.7 s | 19 | 2.1 s / 2.4 s | 4 of 4 | $0.16 |

Earlier Haiku runs, before the timer tool, ranged from 57 s to 86 s for the same four tasks with
thinking on: it is quick per request but takes more of them, and how many varies a lot from run to
run. When it failed, it was by stopping early and saying it was done (searching for bluetooth turned
into opening the Bluetooth page).

**The default stays Fable 5.2 at low effort.** It is not the quickest per request, but it needs the
fewest requests and did not skip steps, so its total is the same as Haiku's and the answer is right.
The three profiles in Settings follow from this:

- **Fastest**: Fable 5.2 in fast mode. About 0.4 s less per reply, at twice the price.
- **Balanced** (default): Fable 5.2.
- **Economy**: Haiku 5.5 with thinking on. About a twentieth of the price.

Sonnet and Opus can still be picked by hand.

### GPT-6.1 Terra and GPT-6 Luna against Fable

Same four tasks, same tools, same emulator, three runs each, model path only (no instant commands),
before the direct commands below existed. OpenAI was reached directly with an OpenAI key.

| | Time per set of 4 | Requests per set | Verified | Cost per set |
| --- | --- | --- | --- | --- |
| Fable 5.2, low effort | 51.6 s | 11.7 | 12 of 12 | $0.36 |
| GPT-6.1 Terra, reasoning low | 60.2 s | 21.3 | 12 of 12 | $0.05 |
| GPT-6.1 Terra, reasoning none | 70.0 s | 21.0 | 12 of 12 | $0.05 |
| GPT-6 Luna, reasoning none | 108.0 s | 38.3 | 11 of 12 | $0.02 |

- **Fable is faster in total, by about 15%,** though Terra is faster per request (1.4 s against
  2.1 s for the full reply). Terra takes one action per reply and ends the task in a reply of its
  own, so it needs about twice the round trips. Telling it to issue its calls together, with
  `parallel_tool_calls` set, changed nothing in two trial tasks, so that change was not kept.
- **Reliability was level** between Fable and Terra on these tasks: both 12 of 12. Twelve tasks is
  a small sample. Luna ran out of steps once on Do Not Disturb and wandered more in general.
- **Terra costs about a seventh** of Fable.
- Terra with reasoning off was slower than with reasoning low. No cause found; possibly noise.

Fable stays the default. Terra is a sound choice when cost matters.

## Direct commands

Some things need no screen at all. `set_system` (Do Not Disturb, flashlight, brightness, three
volumes), `media_key`, `start_intent` and `set_clipboard` call Android directly and return the
state the device reports afterwards. Do Not Disturb needs notification-policy access and brightness
needs "modify system settings"; both are requested once under Settings > Direct controls, and
without them the tool says so and the model uses the screen as before.

Emulator, three runs each, model path:

| | Before | With direct commands |
| --- | --- | --- |
| Do Not Disturb on, then off (Fable) | 29.1 s, 8 requests (middle run) | 3.4 s, 1 request |
| Do Not Disturb on, then off (Terra, reasoning low) | 31.9 s, 11 requests | 5.8 s |
| Four tasks, Fable | 51.6 s, $0.36 | 32.2 s, $0.20 |
| Four tasks, Terra | 60.2 s | about 38 s (timer run once; the run was cut short) |
| "Turn on Do Not Disturb" as an instant command | 2.0 s class (settings page) | 12 ms, no model request |

One request also covered "turn on Do Not Disturb, set the brightness to 30 percent and the media
volume to half": three `set_system` calls and `finish`, 3.9 s. All 12 Fable runs were verified from
outside the app. The other three tasks did not change: they are not things Android lets an app do
directly. On the Pixel Tablet the direct route has not been timed, because Do Not Disturb access
has to be granted by the owner on the device first; the 41.8 s figure above is still the tablet's.

## Sorting speech heard mid-task

With the microphone open during a task, every sentence used to be sent to the main model, and any
of them cancelled the request in flight. Now a small model labels each sentence first: ignore,
stop, pause, resume, question, correction, new goal or unsure. Only a correction or stop
interrupts. Unsure and new goals are passed on without interrupting. A slow or failed call counts
as unsure, so nothing is dropped by a timeout.

70 labelled sentences over four task contexts (`scripts/triage_set.json`, run with
`scripts/triage_eval.py`); two are settled by local rules before any model is asked. Latency is
from a desktop script that opens a new connection per call, so the app should do a little better.

The figures are for speech during a task, whose prompt and request text have not changed since. Two
more of the 70 are now settled by local rules. The script also covers 59 sentences heard while idle
and 16 while a question waits. **No model has been scored on those yet**, because it costs API credit.
`python scripts/triage_eval.py --check` validates the set without calling a model.

| Judge | Right | Commands dropped | False interruptions | Median | p90 | Cost per 1,000 |
| --- | --- | --- | --- | --- | --- | --- |
| Claude Haiku 5.5 | 67 of 70 (96%) | 1 | 0 | 815 ms | 1022 ms | $0.07 |
| GPT-6 Luna, reasoning none | 67 of 70 (96%) | 1 | 0 | 615 ms | 1136 ms | $0.05 |
| Jev 1.13 through OpenRouter, raw | 65 of 70 (93%) | 4 | 0 | 157 ms | | $0.03 |
| Jev 1.13, answers under 0.9 confidence treated as unsure | 64 of 70 (91%) | 0 | 0 | 158 ms | 265 ms | $0.03 |

Jev is four to five times quicker and, with the confidence floor, never dropped a command: its
misses become "unsure", which costs nothing but a forwarded sentence. It cannot answer a question,
so those are passed on. The default is the small model of whichever provider's key is saved; Jev is
a setting for people with an OpenRouter key. A Cerebras-hosted model was not measured: there is no
Cerebras key, and through OpenRouter the round trip is dominated by the network, not the model, as
Jev's 157 ms shows. Probably not worth a key of its own for this step.

On the emulator, with sentences injected into the speech path during a three-goal task: "mm hmm
yeah" was ignored (936 ms), "she said she is coming on Friday" was ignored (703 ms), and "actually
leave bluetooth alone" was labelled a correction (921 ms) and the Bluetooth switch, queued in the
same batch, was not run. The task finished with the other two goals done. A real room with real
voices has not been tried.

What this adds to a spoken request while idle, from the code and not measured on a device:

| Heard while idle | Added before the task starts |
| --- | --- |
| A plain command, "Hey JetStream" first, or the first sentence after a tap on the microphone | No model request |
| Anything else | One request to the judge. About as long as in the table above, since the request is of a similar size. After 1.5 s JetStream gives up and asks "Was that for me?" |
| With a voice profile | At most 0.4 s of waiting for the comparison, which runs while the judge is asked |

See [listening.md](listening.md) for what is decided and why.

## Voice

JetStream uses Android's own `SpeechRecognizer` and `TextToSpeech`. There is no cloud voice model;
which recognizer runs (on-device or the default one, which may use the network) is the device's
choice and is printed in the log line below.

None of this could be measured without someone speaking to the device, so the app measures it for
you. After each utterance logcat has:

```
voice: speech 2140 ms, end-of-speech wait 700 ms, ended by words unchanged for 700 ms, on-device recognizer
voice: final transcript to first action 1830 ms
```

The wait after your last word is the part settings can change. Recognizers decide for themselves
when you have stopped, often one to two seconds after the last word, and are free to ignore the
shorter silence lengths JetStream asks for. So JetStream now acts as soon as the words it is hearing
have stayed unchanged for 0.7 s ("Act after a pause of" in Settings; 0 restores the old behaviour).
The cost is that a longer pause mid-sentence starts the task with half a sentence. The numbers in the
example above are an illustration of the format, not a measurement.

One real utterance has been measured so far, from the owner speaking to the Pixel Tablet mid-task
(the log had rotated past the rest): 1.3 s of speech, the on-device recognizer ended it by itself
31 ms after the last partial result, and the first action followed 3.3 s after the final transcript.
That 3.3 s was one model request on a long conversation (1.8 s to first byte, 2.6 s to the full
reply) plus reading a 200-element screen. On that sample the recognizer was not the slow part; the
wait for the model was. One sample is not a distribution.

### GPT-Live: audio straight into the model

An optional voice engine (Settings > Voice engine). The microphone is streamed to OpenAI's
`gpt-live-1.1` over a WebSocket as 24 kHz PCM; the model answers in speech, decides what is a
request, and hands it to the agent ("client delegation"). The agent's result goes back as a note
the model speaks. The delegation event carries no text, so the request is read from the input
transcript a moment after it.

What was verified, all with speech synthesized to a file (nobody spoke, nothing was played aloud):

- Against the real service from a desktop probe (`./gradlew :agent-core:liveProbe`): a 1.9 s
  "Turn on dark theme" was handed over 0.1 s after the last audio was sent, and the transcript read
  "Turn on dark theme". The model said "On it", then "Done" after the result was sent. A 5.7 s clip
  of side talk ("Mm hmm. Yeah, she said she is coming on Friday with the kids") produced no
  delegation and no speech.
- On the emulator, inside the app: session opened in about 1 s, the same recording was fed in place
  of the microphone, the request reached the agent 2.5 s after the feed began (the clip is 1.9 s),
  and dark theme was on 9 s later (three requests to the agent's model).
- A mock-server unit test covers the wire format.

Not verified: a person speaking; the microphone and speaker of a real device together (the emulator
has no audio, and it reported neither echo canceller nor noise suppressor available); whether the
model hears its own voice through the speaker; long sessions; a question-and-answer turn. There is
no barge-in: the WebSocket sends no event when the user talks over the model, so queued speech
plays out. Price: $0.05 per minute while the session is open.

### GPT-Live, Gemini Live and a continuous screen feed

From each provider's documentation on 16 December 2026.

| | GPT-Live (`gpt-live-1.1`) | Gemini Live (`gemini-4-live`) |
| --- | --- | --- |
| Price | $0.05 per minute active; $0.02 standby (WebRTC only) | $0.005 per minute audio in, $0.018 out: about $0.023 per minute; free tier exists, and its data is used to improve Google's products |
| Transport | WebRTC (recommended) or WebSocket | WebSocket |
| Audio | PCM 24 kHz both ways on WebSocket | PCM 16 kHz in, 24 kHz out |
| Handing work to the app | Delegation event with no text; the app reads the transcript | Function calls with arguments; non-blocking calls on the default thinking mode |
| Talking over it | No event on WebSocket; the client must drop queued audio itself | Documented: the user can interrupt at any time |
| Ignoring talk not meant for it | By instruction (worked in one test) | "Proactive audio", always on for this model |
| Noise handling | Only a threshold for how much speech wakes it | Voice-activity settings; nothing general on noise |
| Screen or camera input | No: audio and text only | Yes: JPEG frames at up to 1 per second, $0.002 per minute |
| Session length | A limit exists, value not stated | 15 minutes audio-only, 2 minutes with video, longer with context compression |
| Android | No SDK; WebSocket works from plain Kotlin, as built here | No SDK on the pages read (a Firebase SDK is linked, not checked) |
| Published latency | None | None |

Neither publishes a time-to-first-audio figure.

**A continuous screen feed** (MediaProjection frames into a realtime model) is only possible with
Gemini Live today, at one frame per second. That is slower than the current loop needs: JetStream
already reads the screen in about 0.3 s whenever it wants and gets exact element positions from the
accessibility tree, which a video frame does not carry. A feed would help a model *watch* (notice a
dialog appearing, follow a video) but not act faster, and MediaProjection adds a system consent
prompt and a persistent recording indicator. It also caps a session at 2 minutes without
compression. Recommendation: do not build it next. If a second voice engine is wanted, Gemini Live
is worth a try for half the price, real interruption handling and function calls that carry the
request; keep the screenshot and element-list loop for acting.

### Would a streaming speech service help?

Facts below are from each provider's documentation and pricing pages on 16 December 2026.

| | Deepgram | OpenAI | Gemini Live |
| --- | --- | --- | --- |
| Streaming model | Nova-3, or Flux for voice agents | `gpt-live-transcribe` | `gemini-transcribe-live-1` |
| Price per minute of audio | $0.0048 (Nova-3), $0.0065 (Flux) | $0.017 | about $0.004 to $0.006 |
| End of speech | Server-side endpointing and a "speech final" flag | None for this model: the client must detect it | Not stated on the pages read |
| Speaker labels while streaming | Add-on, $0.002 per minute | No | Not for the streaming model |
| Latency figure published | No | No, only delay settings | No, only "low-latency" |
| Needs | A Deepgram key | An OpenAI key | A Google key |

What it would buy: partial words arriving steadily, an end-of-speech signal designed for
conversation (Deepgram's is the only one of the three that provides it server-side), and one
behaviour across devices instead of whatever recognizer the device ships. What it would cost: every
second of microphone audio would leave the device for a third company for as long as the mic is
open, which today's on-device recognition avoids; a second API key to set up; and a fraction of a
cent per minute. Nothing on those pages promises better handling of background voices: speaker
labels tell voices apart after the fact but do not pick out yours.

Recommendation: not yet. Measure the two `voice:` lines on a real device first. If the end-of-speech
wait is already near 0.7 s, voice is no longer the slow part and a streaming service would mostly
add cost and exposure. If recognition quality or background voices turn out to be the problem,
Deepgram is the one to try first, as an optional provider behind its own key.

## Known gaps

- Do Not Disturb on the tablet is still the slow figure until Do Not Disturb access is granted there (Settings > Direct controls); the direct route has only been timed on the emulator.
- `start_intent`, `media_key`, `set_clipboard`, the flashlight and the ring and alarm volumes are unit-tested but were not exercised on a device.
- GPT-Live and speech sorting have only heard synthesized or injected speech. Sorting of idle speech and of answers has not been scored on any model.
- The real tablet was measured once per task.
- Learned shortcuts have not run on a device. A screen whose text changes by itself (a list of networks, a song title, a suggestion card) never matches, so requests that pass through one always go to the model. How often everyday requests do match is unknown.
- Only requests in English are learned, because a request has to start with a known command word.
- One or two runs per configuration. Model latency also varies by time of day.
- The four tasks lean on system settings, which is where the direct tools help most. A task inside a
  third-party app still costs a round trip per screen.
- The label tools and instant commands match English wording and stock Android labels.

## A conversation that stops growing

Every request used to carry every earlier screen of the conversation: about 1,900 tokens a step, across tasks too. On a
tablet a 13-request task that began with 25k tokens of earlier tasks ended at 51k, and the wait for the first byte of a
reply rose from 0.9 s to 3.1 s on the way.

Now a turn that has been answered is kept without the screenshot and element list it showed (OpenAI sessions; the
Claude API ties the model's thinking to the turns before it, so those are left whole while a task runs), and a finished
task is replaced by what was asked and a one-line account of the steps taken, for both.

Emulator (Pixel Tablet, Android 17), GPT-6.1 Terra with Priority replies, one run each of the same task told to take
one action per turn, then a follow-up request:

| | before | after |
|---|---|---|
| Input tokens, first step to last | 5.8k to 39.7k | 5.9k to 6.7k |
| First byte, median of the first 8 steps | 0.69 s | 0.59 s |
| First byte, median of the steps after the 8th | 1.40 s | 0.53 s |
| Model time for the task | 38.2 s over 19 requests | 20.6 s over 17 requests |
| Follow-up task, input at its first step | 41.6k | 5.9k |
| Estimated cost of the task | $0.07 | $0.06 |

Only the fixed part of the prompt (3.9k tokens) was read from OpenAI's cache after the change; the rest, about 2k to
2.8k a step, was not, where before nearly everything but the newest screen was. Cost came out about the same. "Undo
that" and "do the first thing again" after a finished task did the same on both builds.
