package dev.jetstream.core.agent

import dev.jetstream.core.attention.Known
import dev.jetstream.core.attention.Moment
import dev.jetstream.core.attention.Scene
import dev.jetstream.core.within
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** What something heard turned out to be. Which of these are possible depends on the [Moment]; see [Triage.kinds]. */
enum class SpeechKind {
    /** Not for the assistant: a murmur of agreement, filler, talk with someone else, a television. */
    IGNORE,
    STOP,
    PAUSE,
    RESUME,

    /** A question about what the assistant is doing, answerable without touching the task. */
    QUESTION,

    /** Changes or cancels something the running task is doing, so work in flight may be wrong. */
    CORRECTION,

    /** One more thing to do; the work in flight is still wanted. */
    NEW_GOAL,

    /** Heard while idle: something JetStream is being asked to do now. */
    REQUEST,

    /** Heard while a question is waiting: the user's answer to it. */
    ANSWER,
    UNSURE,
}

/** [heardAs] is the sentence as the judge thinks it was said, when that is not what the recognizer wrote. */
data class Verdict(val kind: SpeechKind, val answer: String? = null, val source: String = "local", val ms: Long = 0, val heardAs: String? = null)

/** A fast model that sorts one utterance. Throws [ModelException] when it cannot be reached. */
fun interface UtteranceJudge {
    suspend fun judge(utterance: String, scene: Scene): Verdict
}

/** A fast model that writes an utterance as it was most likely said. Throws [ModelException] when it cannot be reached. */
fun interface UtteranceRepair {
    suspend fun repair(utterance: String, known: Known): String?
}

/**
 * Sorts one sentence. Words that need no judgement are settled here; the rest go to [judge]. When the judge is missing,
 * slow or broken the answer is [SpeechKind.UNSURE], and what to do about that is decided in
 * [dev.jetstream.core.attention.Attention], because it depends on what JetStream is in the middle of.
 */
class Triage(private val judge: UtteranceJudge?, private val timeoutMs: Long = 1500, private val repair: UtteranceRepair? = null) {

    suspend fun classify(utterance: String, scene: Scene): Verdict {
        // "Yes" is a murmur only during a task: at any other time it may answer something.
        if (scene.moment is Moment.Working) local(utterance)?.let { return Verdict(it) }
        judge ?: return Verdict(SpeechKind.UNSURE, source = "no judge")
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        val known = scene.known?.takeIf { repair != null && scene.moment !is Moment.Working }
        return coroutineScope {
            // Asked alongside the judge, whose own question stays as it was measured.
            val repaired = known?.let { async { repaired(utterance, it) } }
            val first = judged(utterance, scene)
            // A repair that is not back soon after the judge is done without, so a slow one costs at most this.
            val heardAs = repaired?.let { pending -> within(REPAIR_GRACE_MS) { pending.await() }.also { pending.cancel() } }
            // The label was given to the words as misheard, so the repaired sentence is judged in its own right.
            val verdict = if (heardAs == null) first else judged(heardAs, scene).takeIf { it.source == "judge" } ?: first
            verdict.copy(ms = ms(), heardAs = heardAs)
        }
    }

    private suspend fun judged(utterance: String, scene: Scene): Verdict = try {
        within(timeoutMs) { judge!!.judge(utterance, scene) } ?: Verdict(SpeechKind.UNSURE, source = "judge timed out")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Not only ModelException: a key with a stray character in it makes the HTTP client throw something else.
        Verdict(SpeechKind.UNSURE, source = "judge failed")
    }

    /** Null when the repair is missing, slow, broken, the same words, or strays too far from what was heard. */
    private suspend fun repaired(utterance: String, known: Known): String? = try {
        within(timeoutMs) { repair!!.repair(utterance, known) }?.trim('"', ' ')?.lines()?.firstOrNull()
            ?.takeIf { isRepairOf(it, utterance) && namesSoundAlike(it, utterance, known) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        private val HUMS = setOf("mm", "mhm", "mm hmm", "mmhmm", "uh huh", "uh", "um", "hmm", "hm", "ah", "oh", "wow")
        private val BACKCHANNEL = HUMS + setOf(
            "ok", "okay", "yeah", "yep", "yes",
            "right", "cool", "nice", "great", "good", "alright", "all right", "sure", "i see", "got it", "thanks", "thank you",
            "oh okay", "oh ok", "okay cool", "okay good", "okay great", "sounds good", "perfect", "awesome",
        )

        /** The words alone, in lower case: "Mm-hmm." is "mm hmm". An apostrophe stays, so "don't" is one word. */
        fun words(utterance: String): String =
            utterance.lowercase().replace('’', '\'').map { if (it.isLetter() || it == '\'') it else ' ' }.joinToString("").trim().replace(Regex(" +"), " ")

        /** A sound that answers nothing, even when a question is waiting. */
        fun isHum(utterance: String): Boolean = words(utterance).let { it.isEmpty() || it in HUMS }

        /** The kinds that need no model: the spoken commands, and a murmur that is the whole utterance. English only. */
        fun local(utterance: String): SpeechKind? {
            when (SpokenCommand.of(utterance)) {
                SpokenCommand.STOP -> return SpeechKind.STOP
                SpokenCommand.PAUSE -> return SpeechKind.PAUSE
                SpokenCommand.RESUME -> return SpeechKind.RESUME
                null -> Unit
            }
            // "Hmm, okay" is no more of a request than "okay" is.
            val rest = words(utterance).split(' ').dropWhile { it in HUMS }.joinToString(" ")
            return if (isHum(utterance) || rest.isEmpty() || rest in BACKCHANNEL) SpeechKind.IGNORE else null
        }

        /** The labels that [prompt] offers for this moment. */
        fun kinds(moment: Moment): Set<SpeechKind> = LABEL.findAll(prompt(moment)).mapTo(mutableSetOf()) { SpeechKind.valueOf(it.groupValues[1]) }

        fun prompt(moment: Moment): String = when (moment) {
            Moment.Idle -> IDLE_PROMPT
            is Moment.Asking -> ASKING_PROMPT
            else -> PROMPT
        }

        internal val LABEL = Regex("^([A-Z_]+): (.*)$", RegexOption.MULTILINE)

        /**
         * A repair keeps most of the sentence. One that is the same words, or that has little to do with them, is the
         * judge repeating or rambling, and the recognizer's own words are kept.
         */
        fun isRepairOf(repaired: String, heard: String): Boolean {
            val was = words(heard).split(' ')
            val now = words(repaired).split(' ')
            if (was == now || now.size > was.size + MAX_ADDED_WORDS || now.size * 2 < was.size) return false
            val kept = was.count { it in now } + now.count { it in was }
            return kept * 2 >= (was.size + now.size) || was.size <= SHORT_WORDS
        }

        /**
         * A repair may bring in a listed name or app only where the words it replaces sound like it: "carry chi"
         * is not Chidi, and a wrong person is the costly mistake. Sound is compared by consonants alone.
         */
        fun namesSoundAlike(repaired: String, heard: String, known: Known): Boolean {
            val was = words(heard).split(' ')
            val now = words(repaired).split(' ')
            val added = now.filter { it !in was }
            fun brought(listed: List<String>) = listed.partition { name -> words(name).split(' ').any { it in added } }
            val (names, otherNames) = brought(known.names)
            val (apps, otherApps) = brought(known.apps)
            if (names.isEmpty() && apps.isEmpty()) return true
            // A person is weighed against the other people and an app against the other apps.
            val others = (if (names.isEmpty()) emptyList() else otherNames) + (if (apps.isEmpty()) emptyList() else otherApps)
            val from = consonants(was.filter { it !in now }.joinToString(""))
            val score = alike(from, consonants(added.joinToString("")))
            // "and go see" is nearer Ngozi than Adaeze: a listed name that fits better means the wrong one was picked.
            return score >= SOUNDS_ALIKE && others.none { alike(from, consonants(it)) > score }
        }

        private fun alike(a: String, b: String): Double {
            val longest = maxOf(a.length, b.length)
            return if (longest == 0) 0.0 else 1 - distance(a, b).toDouble() / longest
        }

        /** Consonants by the sound they make, so that "s" and "z", or "c" and "k", count as the same. */
        internal fun consonants(text: String): String {
            val folded = text.lowercase().replace("x", "ks").replace("ph", "f").replace("ch", "x").replace("sh", "x").replace("th", "t")
            val sounds = folded.mapNotNull {
                when (it) {
                    'b', 'p' -> 'P'; 'd' -> 'D'; 't' -> 'T'; 'g', 'k', 'c', 'q' -> 'K'; 's', 'z' -> 'S'; 'x', 'j' -> 'X'
                    'f', 'v' -> 'F'; 'm' -> 'M'; 'n' -> 'N'; 'l' -> 'L'; 'r' -> 'R'; 'w' -> 'W'
                    else -> null
                }
            }
            return sounds.filterIndexed { i, c -> i == 0 || sounds[i - 1] != c }.joinToString("")
        }

        private fun distance(a: String, b: String): Int {
            var row = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val next = IntArray(b.length + 1)
                next[0] = i
                for (j in 1..b.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                row = next
            }
            return row[b.length]
        }

        private const val SOUNDS_ALIKE = 0.5
        private const val REPAIR_GRACE_MS = 400L
        private const val MAX_ADDED_WORDS = 2
        private const val SHORT_WORDS = 4

        /** Reads the judge's reply: a label on the first line, and for a question the answer on the second. */
        fun parse(reply: String, moment: Moment): Verdict {
            val lines = reply.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
            val label = lines.firstOrNull()?.uppercase()?.filter { it.isLetter() || it == '_' }.orEmpty()
            val kind = kinds(moment).firstOrNull { it.name == label } ?: SpeechKind.UNSURE
            val answer = lines.drop(1).joinToString(" ").takeIf { kind == SpeechKind.QUESTION && it.isNotBlank() && it != "?" }
            // A question it could not answer from what it was told belongs to the model doing the task.
            return if (kind == SpeechKind.QUESTION && answer == null) Verdict(SpeechKind.NEW_GOAL, source = "judge")
            else Verdict(kind, answer, "judge")
        }

        /** During a task the judge gets the task alone, which is what its prompt was measured with. */
        fun describe(scene: Scene, utterance: String): String = buildString {
            when (val moment = scene.moment) {
                Moment.Idle, is Moment.Confirming -> append("JetStream is idle: no task is running.\n")
                is Moment.Working -> {
                    append("Task the user gave: ").append(moment.request.ifBlank { "(unknown)" }).append('\n')
                    if (moment.plan.isNotEmpty()) {
                        append("Plan:\n")
                        moment.plan.forEach { append("- [").append(it.status.name.lowercase()).append("] ").append(it.title).append('\n') }
                    }
                    if (moment.doing.isNotBlank()) append("Doing right now: ").append(moment.doing).append('\n')
                }
                is Moment.Asking -> append("JetStream's question: \"").append(moment.question.take(MAX_QUOTE)).append("\"\n")
            }
            if (scene.moment !is Moment.Working) {
                if (scene.recent.isNotEmpty()) append("Earlier:\n")
                scene.recent.forEach {
                    append("- ").append(it.secondsAgo).append(" s ago, asked \"").append(it.request.take(MAX_QUOTE)).append("\", ended with \"")
                        .append(it.reply.take(MAX_QUOTE)).append("\"\n")
                }
                scene.activeSecondsAgo?.let { append("JetStream last said something ").append(it).append(" s ago.\n") }
            }
            append("Heard: \"").append(utterance).append('"')
        }

        /** What the repair is told: the apps and names it may resolve to, and the recognizer's other readings. */
        fun describe(known: Known, utterance: String): String = buildString {
            if (known.apps.isNotEmpty()) append("Installed apps: ").append(known.apps.take(MAX_APPS).joinToString(", ")).append('\n')
            if (known.names.isNotEmpty()) append("Names on screen or used before: ").append(known.names.take(MAX_NAMES).joinToString(", ")).append('\n')
            val others = known.alternatives.filter { it.trim() != utterance.trim() }.take(MAX_READINGS)
            if (others.isNotEmpty()) append("Other readings from the recognizer: ").append(others.joinToString("; ") { "\"${it.take(MAX_QUOTE)}\"" }).append('\n')
            append("Heard: \"").append(utterance).append('"')
        }

        private const val MAX_QUOTE = 160
        private const val MAX_APPS = 60
        private const val MAX_NAMES = 40
        private const val MAX_READINGS = 4

        const val PROMPT = """You sort speech picked up by an open microphone while a phone assistant is carrying out a task for its user. Other people, a television, or the user thinking aloud may be audible. You are told the task, its plan, and one transcribed utterance. Reply with exactly one label on the first line and nothing else, except where noted.

IGNORE: not an instruction to the assistant. Agreement or filler, thinking aloud, talk addressed to another person, narration or dialogue from a television or call, a fragment with no clear instruction, a remark about the world that asks for nothing.
STOP: the user wants the whole task abandoned.
PAUSE: the user wants the assistant to hold on for a moment.
RESUME: the user wants a paused assistant to carry on.
QUESTION: the user asks the assistant about the task or its progress. On a second line give the answer in at most 20 words, using only the task and plan you were given. If they do not contain the answer, put a single ? on the second line.
CORRECTION: the user changes, narrows or cancels something this task is doing or about to do, so continuing as planned would be wrong. Includes taking back one item of the plan.
NEW_GOAL: the user asks for something more, and what is under way is still wanted.
UNSURE: it could be an instruction to the assistant but you cannot tell.

Speech aimed at the assistant usually names something the assistant can do on the phone or refers to the task. Speech that fits a conversation between people, with no connection to the task or the phone, is IGNORE. When an utterance might be an instruction and might not, answer UNSURE, never IGNORE."""

        const val IDLE_PROMPT = """You sort speech picked up by a microphone that is left open all day for JetStream, an assistant that operates this phone or tablet: it opens apps, changes settings, sends messages, sets alarms and timers, plays media, searches and reads the screen. JetStream is not doing anything at the moment. Most of what it hears is not for it: its user talks to other people, on calls and to themself, and other people, a television, a video or a radio may be audible. You are told what JetStream did recently and one transcribed utterance. Reply with exactly one label on the first line and nothing else.

REQUEST: the user is telling or asking JetStream to do or find out something now. It is phrased as an order or a question to an assistant and is something a phone can do, or it is a short follow-up that only makes sense as a continuation of what JetStream has just done, or it answers a question at the end of JetStream's last reply.
IGNORE: anything else. Talk with another person, even about phones, apps, settings or JetStream itself. Thinking aloud, a wish, a plan or a habit that orders nothing now. Telling what someone said. An order to a person, a child or a pet. Narration, dialogue, advertising or instructions from a television, a video or a call. A fragment with no clear instruction.
UNSURE: it could well be a request to JetStream and could as well be meant for someone else.

Naming something a phone can do is not enough: "I should really turn on dark mode at some point" is IGNORE, "turn on dark mode" is REQUEST. A sentence that calls JetStream by name and then tells or asks it something is REQUEST, and one that tells someone about JetStream is IGNORE. The name may be misspelt, as in "jet stream". The longer ago JetStream was last used, the less likely a follow-up is. A wrong REQUEST makes the phone act on a private conversation, and UNSURE only shows a button, so between those two answer UNSURE."""

        const val REPAIR_PROMPT = """A speech recognizer wrote down something said near a phone that JetStream, a voice assistant, operates. Recognizers mishear names, app names and short words, split words in the wrong place and write a word that sounds alike. Write the utterance as it was most likely said, on one line and with nothing else.

You may be told the installed apps, the names of people and chats on screen or used before, and other readings the recognizer offered. A name or app that is only close in sound to one of those ("all you me day" for "Olumide", "spot if I" for "Spotify") becomes that one, and a reading among the others that makes sense where the first does not may be taken. Never put in a name or app that is in none of those and was not in the utterance, and never change words that already make sense: "it rained all day" and "what's up with you" stay as they are. A sentence that stops short stays short: do not finish it. Words that make no sense together and that nothing here explains stay as they are. When nothing needs changing, repeat the utterance as it is."""

        const val ASKING_PROMPT = """You sort speech picked up by an open microphone while JetStream, an assistant that operates this phone, waits for its user to answer a question. The user may be talking to someone else meanwhile, and other people or a television may be audible. You are told the question and one transcribed utterance. Reply with exactly one label on the first line and nothing else.

ANSWER: it answers the question, says the user does not know or does not mind, or tells JetStream to do something else instead.
STOP: the user wants the whole task abandoned.
IGNORE: not a reply to JetStream. Talk with another person, thinking aloud that settles nothing, a television, a fragment that does not fit the question.
UNSURE: it could be the answer and could as well be meant for someone else.

A short reply that fits the question, such as "yes", a name or "the second one", is ANSWER. Words that fit a conversation between people and not the question are IGNORE."""
    }
}
