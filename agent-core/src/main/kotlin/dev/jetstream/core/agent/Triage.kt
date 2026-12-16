package dev.jetstream.core.agent

import dev.jetstream.core.attention.Moment
import dev.jetstream.core.attention.Scene
import dev.jetstream.core.within
import kotlinx.coroutines.CancellationException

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

/**
 * Sorts one sentence. Words that need no judgement are settled here; the rest go to [judge]. When the judge is missing,
 * slow or broken the answer is [SpeechKind.UNSURE], and what to do about that is decided in
 * [dev.jetstream.core.attention.Attention], because it depends on what JetStream is in the middle of.
 */
class Triage(
    private val judge: UtteranceJudge?,
    private val timeoutMs: Long = 1500,
    /**
     * While idle a slow judge costs little, because the model is already being asked what to do, and giving up on it
     * costs the user a tap on "Was that for me?".
     */
    private val idleTimeoutMs: Long = 2500,
) {

    suspend fun classify(utterance: String, scene: Scene): Verdict {
        // "Yes" is a murmur only during a task: at any other time it may answer something.
        if (scene.moment is Moment.Working) local(utterance)?.let { return Verdict(it) }
        judge ?: return Verdict(SpeechKind.UNSURE, source = "no judge")
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        val verdict = try {
            within(if (scene.moment == Moment.Idle) idleTimeoutMs else timeoutMs) { judge.judge(utterance, scene) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not only ModelException: a key with a stray character in it makes the HTTP client throw something else.
            return Verdict(SpeechKind.UNSURE, source = "judge failed", ms = ms())
        }
        return verdict?.copy(ms = ms(), heardAs = verdict.heardAs?.takeIf { isRepairOf(it, utterance) })
            ?: Verdict(SpeechKind.UNSURE, source = "judge timed out", ms = ms())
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

        private const val MAX_ADDED_WORDS = 2
        private const val SHORT_WORDS = 4

        /** Reads the judge's reply: a label on the first line; on the second the answer to a question during a task, and otherwise the sentence as it was likely said. */
        fun parse(reply: String, moment: Moment): Verdict {
            val lines = reply.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
            val label = lines.firstOrNull()?.uppercase()?.filter { it.isLetter() || it == '_' }.orEmpty()
            val kind = kinds(moment).firstOrNull { it.name == label } ?: SpeechKind.UNSURE
            val answer = lines.drop(1).joinToString(" ").takeIf { kind == SpeechKind.QUESTION && it.isNotBlank() && it != "?" }
            // A question it could not answer from what it was told belongs to the model doing the task.
            return if (kind == SpeechKind.QUESTION && answer == null) Verdict(SpeechKind.NEW_GOAL, source = "judge")
            else Verdict(kind, answer, "judge", heardAs = lines.getOrNull(1)?.trim('"', ' ')?.takeIf { moment !is Moment.Working && it.isNotBlank() })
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
                scene.known?.let { known ->
                    if (known.apps.isNotEmpty()) append("Installed apps: ").append(known.apps.take(MAX_APPS).joinToString(", ")).append('\n')
                    if (known.names.isNotEmpty()) append("Names on screen or used before: ").append(known.names.take(MAX_NAMES).joinToString(", ")).append('\n')
                    val others = known.alternatives.filter { it.trim() != utterance.trim() }.take(MAX_READINGS)
                    if (others.isNotEmpty()) append("Other readings from the recognizer: ").append(others.joinToString("; ") { "\"${it.take(MAX_QUOTE)}\"" }).append('\n')
                }
            }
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

        const val IDLE_PROMPT = """You sort speech picked up by a microphone that is left open all day for JetStream, an assistant that operates this phone or tablet: it opens apps, changes settings, sends messages, sets alarms and timers, plays media, searches and reads the screen. JetStream is not doing anything at the moment. Most of what it hears is not for it: its user talks to other people, on calls and to themself, and other people, a television, a video or a radio may be audible. You are told what JetStream did recently and one transcribed utterance. Reply with exactly one label on the first line, and on the second line the utterance as it was most likely said.

REQUEST: the user is telling or asking JetStream to do or find out something now. It is phrased as an order or a question to an assistant and is something a phone can do, or it is a short follow-up that only makes sense as a continuation of what JetStream has just done, or it answers a question at the end of JetStream's last reply.
IGNORE: anything else. Talk with another person, even about phones, apps, settings or JetStream itself. Thinking aloud, a wish, a plan or a habit that orders nothing now. Telling what someone said. An order to a person, a child or a pet. Narration, dialogue, advertising or instructions from a television, a video or a call. A fragment with no clear instruction.
UNSURE: it could well be a request to JetStream and could as well be meant for someone else.

Naming something a phone can do is not enough: "I should really turn on dark mode at some point" is IGNORE, "turn on dark mode" is REQUEST. A sentence that calls JetStream by name and then tells or asks it something is REQUEST, and one that tells someone about JetStream is IGNORE. The name may be misspelt, as in "jet stream". The longer ago JetStream was last used, the less likely a follow-up is.

Whom the sentence is for decides it, not how it is worded. An order or a question that an assistant on this device can carry out, about the device itself (what is on its screen, with words like tap, type, swipe, zoom or scroll, and its apps, settings, volume, brightness, alarms, timers, battery, storage, notifications) or through it (a message, a call, music, a search, the weather, directions, a reminder), is REQUEST when nothing in it points to another listener. Words that only fit a touchscreen ("tap the first result", "swipe left", "zoom out a little", "select the second one on the screen", "type hello in the search box") are REQUEST unless they name someone else's device or thing ("on yours", "swipe your card"). All of this holds however politely it is put ("can you", "could you", "would you", "I want you to", "I'd like to", "let's", "please") and however short it is: "would you turn the volume up", "could you set a timer for five minutes please", "can you play the next song", "I want you to send Tunde a message saying I'm outside", "take a screenshot", "go back", "volume up", "next page", "turn off the alarm", "which apps are open", "what app is this" are all REQUEST. A sentence is for someone else, and so IGNORE and not UNSURE, when it is about a thing in the room that only a person can handle ("could you open the window", "close the door please", "turn it down, the baby is sleeping"), when it points to the listener's own things or doings ("just open the app on your phone", "turn the light off when you leave", "did you set an alarm for tomorrow", "can you send me the photos from yesterday", "show me what you bought"), when it reports, plans or complains without ordering anything ("I need to charge this thing soon"), when it is a half sentence, and when it is instructions or announcements from a video ("first, open the camera app and point it at the code", "please turn off your mobile phones").

A wrong REQUEST makes the phone act on a private conversation, and UNSURE shows a button that the user has to tap, so keep UNSURE for a sentence that truly fits both, such as "turn it up a bit", "can you open that for me", a question that a person in the room could answer as well ("what time does the bank open", "could you check the time"), or passing something on to a named person with no word for how, since "tell Ada the food is ready" is said to people far more often than "text Ada that the food is ready".

The utterance comes from a speech recognizer, which mishears names, app names and short words, splits words in the wrong place and writes a word that sounds alike. On the second line write the utterance as it was most likely said, and label that. You may be told the installed apps, the names of people and chats on screen or used before, and other readings the recognizer offered. A name or app that is only close in sound to one of those ("a path rest" for "Epaphras", "spot if I" for "Spotify") becomes that one, and a reading among the others that makes sense where the first does not may be taken. Never put in a name or app that is in none of those and was not in the utterance, and never change words that already make sense: "she has epilepsy" and "what's up with you" stay as they are. When nothing needs changing, repeat the utterance as it is."""

        const val ASKING_PROMPT = """You sort speech picked up by an open microphone while JetStream, an assistant that operates this phone, waits for its user to answer a question. The user may be talking to someone else meanwhile, and other people or a television may be audible. You are told the question and one transcribed utterance. Reply with exactly one label on the first line, and on the second line the utterance as it was most likely said.

ANSWER: it answers the question, says the user does not know or does not mind, or tells JetStream to do something else instead.
STOP: the user wants the whole task abandoned.
IGNORE: not a reply to JetStream. Talk with another person, thinking aloud that settles nothing, a television, a fragment that does not fit the question.
UNSURE: it could be the answer and could as well be meant for someone else.

A short reply that fits the question, such as "yes", a name or "the second one", is ANSWER. Words that fit a conversation between people and not the question are IGNORE.

The utterance comes from a speech recognizer, which mishears names, app names and short words, splits words in the wrong place and writes a word that sounds alike. On the second line write the utterance as it was most likely said, and label that. You may be told the installed apps, the names of people and chats on screen or used before, and other readings the recognizer offered. A name or app that is only close in sound to one of those ("a path rest" for "Epaphras", "spot if I" for "Spotify") becomes that one, and a reading among the others that makes sense where the first does not may be taken. Never put in a name or app that is in none of those and was not in the utterance, and never change words that already make sense: "she has epilepsy" and "what's up with you" stay as they are. When nothing needs changing, repeat the utterance as it is."""
    }
}
