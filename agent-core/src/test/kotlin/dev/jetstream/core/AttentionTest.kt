package dev.jetstream.core

import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.SpeechKind
import dev.jetstream.core.agent.Triage
import dev.jetstream.core.agent.UtteranceJudge
import dev.jetstream.core.agent.UtteranceRepair
import dev.jetstream.core.agent.Verdict
import dev.jetstream.core.attention.Attention
import dev.jetstream.core.attention.Hearing
import dev.jetstream.core.attention.Known
import dev.jetstream.core.attention.Moment
import dev.jetstream.core.attention.Scene
import dev.jetstream.core.attention.Utterance
import dev.jetstream.core.voice.VoiceMatch
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class AttentionTest {
    private val working = Moment.Working("turn on dark theme and bluetooth")
    private val asking = Moment.Asking("Which Tunde do you mean?", number = 1)
    private val confirming = Moment.Confirming(number = 1)
    private val everyMoment = listOf(Moment.Idle, working, asking, confirming)

    /** Stands in for the model: it labels the sentences it was given and fails the test on any other. */
    private class Judge(private vararg val labels: Pair<String, SpeechKind>, private val takesMs: Long = 0) : UtteranceJudge {
        val asked = mutableListOf<Pair<String, Scene>>()
        override suspend fun judge(utterance: String, scene: Scene): Verdict {
            asked += utterance to scene
            delay(takesMs)
            return Verdict(labels.toMap()[utterance] ?: error("the judge was not expected to be asked about \"$utterance\""), source = "judge")
        }
    }

    private fun TestScope.attention(judge: UtteranceJudge? = Judge(), apps: List<String> = emptyList()) =
        Attention({ Triage(judge) }, { apps }, { currentTime })

    private suspend fun Attention.hear(text: String, moment: Moment, voice: VoiceMatch = VoiceMatch.UNKNOWN) =
        hear(Utterance(text, voice = { voice })) { moment }

    @Test
    fun `side talk while idle starts nothing`() = runTest {
        val talk = listOf(
            "I should really turn on dark mode at some point", "did you feed the dog", "and now the weather for the weekend", "where did I put my keys",
        )
        val attention = attention(Judge(*talk.map { it to SpeechKind.IGNORE }.toTypedArray()))
        talk.forEach { assertEquals(Hearing.Ignore, attention.hear(it, Moment.Idle), it) }
        listOf("okay", "mm-hmm", "wait", "go on", "").forEach { assertEquals(Hearing.Ignore, attention.hear(it, Moment.Idle), it) }
    }

    @Test
    fun `a clear request while idle starts at once, without asking a model`() = runTest {
        val attention = attention(apps = listOf("Clock"))
        listOf("turn on dark mode", "Open Clock.", "Hey JetStream, what's the weather", "jet stream turn on wifi").zip(
            listOf("turn on dark mode", "Open Clock.", "what's the weather", "turn on wifi"),
        ).forEach { (said, request) -> assertEquals(Hearing.Start(request), attention.hear(said, Moment.Idle)) }
        assertEquals(0, currentTime)
    }

    @Test
    fun `whoever would act is told before the judge answers, and only about idle sentences that go to the judge`() = runTest {
        val judge = Judge("show me the battery page" to SpeechKind.REQUEST, "did you feed the dog" to SpeechKind.IGNORE, "skip that" to SpeechKind.CORRECTION, takesMs = 500)
        val told = mutableListOf<Pair<String, Long>>()
        val attention = Attention({ Triage(judge) }, { listOf("Clock") }, { currentTime }, judging = { told += it to currentTime })

        assertEquals(Hearing.Start("show me the battery page"), attention.hear("show me the battery page", Moment.Idle))
        assertEquals(Hearing.Ignore, attention.hear("did you feed the dog", Moment.Idle))
        // Told at the moment the judge is asked, not when it answers half a second later.
        assertEquals(listOf("show me the battery page" to 0L, "did you feed the dog" to 500L), told)

        attention.hear("turn on dark mode", Moment.Idle)
        attention.hear("Hey JetStream, what's the weather", Moment.Idle)
        attention.hear("skip that", working)
        assertEquals(2, told.size)

        val unsorted = mutableListOf<String>()
        Attention({ null }, clock = { currentTime }, judging = { unsorted += it }).hear("show me the battery page", Moment.Idle)
        assertEquals(emptyList(), unsorted)
    }

    @Test
    fun `a repaired sentence is acted on as repaired, and shown first when it would reach someone`() = runTest {
        val judge = UtteranceJudge { _, _ -> Verdict(SpeechKind.REQUEST, source = "judge") }
        val repair = UtteranceRepair { said, _ ->
            when (said) {
                "open spot if I and play jazz" -> "open Spotify and play jazz"
                "send a message to all you me day" -> "send a message to Olumide"
                else -> said
            }
        }
        val attention = Attention({ Triage(judge, repair = repair) }, clock = { currentTime })
        assertEquals(Hearing.Start("open Spotify and play jazz"), attention.hear("open spot if I and play jazz", Moment.Idle))
        // The repair may have picked the wrong person, and a message cannot be taken back.
        assertEquals(Hearing.Offer("send a message to Olumide"), attention.hear("send a message to all you me day", Moment.Idle))
        assertEquals(Hearing.Start("send Tunde a message saying hello"), attention.hear("send Tunde a message saying hello", Moment.Idle))
    }

    @Test
    fun `the repair is told the apps, the names and the recognizer's other readings, the judge is not, and nothing is repaired during a task`() = runTest {
        val seen = mutableListOf<Known>()
        val told = mutableListOf<String>()
        val judge = UtteranceJudge { said, scene -> told += Triage.describe(scene, said); Verdict(SpeechKind.IGNORE, source = "judge") }
        val repair = UtteranceRepair { said, known -> seen += known; said }
        val attention = Attention({ Triage(judge, repair = repair) }, { listOf("Spotify") }, { currentTime }, names = { listOf("Olumide") })
        attention.hear(Utterance("find all you me day", alternatives = listOf("find all you me day", "find Olumide"))) { Moment.Idle }
        attention.hear(Utterance("not that one")) { working }
        assertEquals(listOf(Known(listOf("Spotify"), listOf("Olumide"), listOf("find all you me day", "find Olumide"))), seen)
        assertTrue(told.none { "Spotify" in it || "Olumide" in it }, told.toString())
        val asked = Triage.describe(seen[0], "find all you me day")
        assertTrue("Installed apps: Spotify" in asked && "Names on screen or used before: Olumide" in asked && "Other readings from the recognizer: \"find Olumide\"" in asked, asked)
    }

    @Test
    fun `opening something that is not an app is left to the judge`() = runTest {
        assertEquals(Hearing.Ignore, attention(Judge("open the door" to SpeechKind.IGNORE), apps = listOf("Clock")).hear("open the door", Moment.Idle))
    }

    @Test
    fun `a request the judge recognises starts, and one it is unsure of is offered`() = runTest {
        val attention = attention(Judge("how much storage do I have left" to SpeechKind.REQUEST, "turn it down" to SpeechKind.UNSURE))
        assertEquals(Hearing.Start("how much storage do I have left"), attention.hear("how much storage do I have left", Moment.Idle))
        assertEquals(Hearing.Offer("turn it down"), attention.hear("turn it down", Moment.Idle))
    }

    @Test
    fun `after its name alone, or a tap on the microphone, the next sentence is for it`() = runTest {
        val attention = attention(Judge("what's on my calendar" to SpeechKind.IGNORE))
        assertEquals(Hearing.Attend, attention.hear("Hey JetStream", Moment.Idle))
        delay(3_000)
        assertEquals(Hearing.Start("what's on my calendar"), attention.hear("what's on my calendar", Moment.Idle))
        assertEquals(Hearing.Ignore, attention.hear("what's on my calendar", Moment.Idle), "one sentence, not everything after it")

        attention.tapped()
        assertEquals(Hearing.Start("what's on my calendar"), attention.hear("what's on my calendar", Moment.Idle))
        attention.tapped()
        delay(Attention.AFTER_TAP_MS + 1)
        assertEquals(Hearing.Ignore, attention.hear("what's on my calendar", Moment.Idle), "the tap has worn off")
    }

    @Test
    fun `a short follow-up reaches the judge with what was just done and how long ago`() = runTest {
        val judge = Judge("and bluetooth too" to SpeechKind.REQUEST)
        val attention = attention(judge)
        attention.finished("turn on dark mode", "Dark mode is on.")
        delay(5_000)
        assertEquals(Hearing.Start("and bluetooth too"), attention.hear("and bluetooth too", Moment.Idle))
        val scene = judge.asked.single().second
        assertEquals(listOf("turn on dark mode" to 5L), scene.recent.map { it.request to it.secondsAgo })
        assertEquals(5L, scene.activeSecondsAgo)
    }

    @Test
    fun `talk with someone else, thinking aloud and a television during a task are ignored`() = runTest {
        val talk = listOf("what do you want for dinner", "hmm where did I put my keys", "and that's a wonderful goal")
        val attention = attention(Judge(*talk.map { it to SpeechKind.IGNORE }.toTypedArray()))
        talk.forEach { assertEquals(Hearing.Ignore, attention.hear(it, working), it) }
    }

    @Test
    fun `a correction still interrupts, and a possible instruction during a task is never dropped`() = runTest {
        val attention = attention(
            Judge("not that one" to SpeechKind.CORRECTION, "also turn on wifi" to SpeechKind.NEW_GOAL, "it's too bright" to SpeechKind.UNSURE),
        )
        assertEquals(Hearing.Correct("not that one"), attention.hear("not that one", working))
        assertEquals(Hearing.Add("also turn on wifi", sure = true), attention.hear("also turn on wifi", working))
        assertEquals(Hearing.Add("it's too bright", sure = false), attention.hear("it's too bright", working))
    }

    @Test
    fun `stop works at once from any state, in any voice, with no model and no voice check`() = runTest {
        val attention = attention()
        for (moment in everyMoment) for (said in listOf("stop", "Stop it!", "JetStream stop", "no no, stop", "cancel that")) {
            val heard = attention.hear(Utterance(said, voice = { error("the voice must not be waited for") })) { moment }
            assertEquals(Hearing.Stop, heard, "\"$said\" while $moment")
        }
        assertEquals(0, currentTime)
        assertEquals(Hearing.Ignore, attention(Judge("don't stop the music" to SpeechKind.IGNORE)).hear("don't stop the music", working))
    }

    @Test
    fun `nothing that was still being decided happens after a stop`() = runTest {
        for ((moment, label) in listOf(Moment.Idle to SpeechKind.REQUEST, working to SpeechKind.CORRECTION, working to SpeechKind.NEW_GOAL, asking to SpeechKind.ANSWER)) {
            for (byVoice in listOf(true, false)) {
                var now: Moment = moment
                val attention = attention(Judge("the cheaper one" to label, takesMs = 800))
                val decided = async { attention.hear(Utterance("the cheaper one")) { now } }
                delay(300)
                if (byVoice) assertEquals(Hearing.Stop, attention.hear(Utterance("stop")) { now }) else attention.stopped()
                now = Moment.Idle
                assertEquals(Hearing.Ignore, decided.await(), "$label while $moment, stopped by ${if (byVoice) "voice" else "a tap"}")
            }
        }
    }

    @Test
    fun `stop, and never mind, also end the wait for what follows the name or a tap`() = runTest {
        for (end in listOf("stop", "never mind")) {
            val attention = attention(Judge("did you feed the dog" to SpeechKind.IGNORE))
            attention.tapped()
            attention.hear(end, Moment.Idle)
            assertEquals(Hearing.Ignore, attention.hear("did you feed the dog", Moment.Idle), end)
        }
    }

    @Test
    fun `whether it was spoken to by name or about is left to the judge, who hears the name`() = runTest {
        val attention = attention(
            Judge(
                "JetStream find me a plumber" to SpeechKind.REQUEST, "JetStream opened the wrong app again" to SpeechKind.IGNORE,
                "okay that dream was so weird" to SpeechKind.IGNORE, "ok set screen brightness to fifty percent" to SpeechKind.REQUEST,
            ),
        )
        assertEquals(Hearing.Start("find me a plumber"), attention.hear("JetStream find me a plumber", Moment.Idle))
        assertEquals(Hearing.Ignore, attention.hear("JetStream opened the wrong app again", Moment.Idle))
        assertEquals(Hearing.Ignore, attention.hear("okay that dream was so weird", Moment.Idle))
        assertEquals(Hearing.Start("ok set screen brightness to fifty percent"), attention.hear("ok set screen brightness to fifty percent", Moment.Idle))
    }

    @Test
    fun `yes answers the question that a reply ended with, and only for a while`() = runTest {
        val attention = attention(Judge("yes" to SpeechKind.REQUEST, "go on" to SpeechKind.REQUEST))
        attention.finished("find a plumber", "Here are three. Do you want me to call the first one?")
        assertEquals(Hearing.Start("yes"), attention.hear("yes", Moment.Idle))
        assertEquals(Hearing.Start("go on"), attention.hear("go on", Moment.Idle))
        assertEquals(Hearing.Ignore, attention.hear("mm-hmm", Moment.Idle))
        delay(Attention.REPLY_WITHIN_MS)
        assertEquals(Hearing.Ignore, attention.hear("yes", Moment.Idle))
        attention.finished("turn on dark mode", "Dark mode is on.")
        assertEquals(Hearing.Ignore, attention.hear("yes", Moment.Idle))
    }

    @Test
    fun `the limits hold when the judge or the voice check cannot be interrupted`() = runBlocking {
        val stuckJudge = UtteranceJudge { _, _ -> withContext(Dispatchers.IO) { Thread.sleep(3_000) }; Verdict(SpeechKind.REQUEST) }
        val attention = Attention({ Triage(stuckJudge, timeoutMs = 200) })
        val stuckVoice: suspend () -> VoiceMatch = { withContext(Dispatchers.Default) { Thread.sleep(3_000) }; VoiceMatch.DIFFERENT }
        val took = measureTimeMillis {
            assertEquals(Hearing.Offer("find me a plumber"), attention.hear(Utterance("find me a plumber", voice = stuckVoice)) { Moment.Idle })
        }
        assertTrue(took < 2_000, "took $took ms")
    }

    @Test
    fun `a risky press is allowed only by plain words in the enrolled voice`() = runTest {
        val attention = attention()
        listOf("allow it", "Allow JetStream to do it", "yes, allow jet stream to delete it", "send it", "yes send it").forEach {
            assertEquals(Hearing.Allow, attention.hear(it, confirming, VoiceMatch.SAME), it)
        }
        assertEquals(Hearing.Ignore, attention.hear("allow the children to do it", confirming, VoiceMatch.SAME))
        assertEquals(Hearing.TapNeeded, attention.hear("allow it", confirming, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.TapNeeded, attention.hear("allow it", confirming, VoiceMatch.UNKNOWN), "with no voice profile the approval is a tap")
        listOf("yes", "okay", "sure", "go ahead", "do it").forEach {
            assertEquals(Hearing.TapNeeded, attention.hear(it, confirming, VoiceMatch.SAME), "\"$it\" is said to other people all the time")
        }
    }

    @Test
    fun `side talk cannot answer a confirmation, whatever was said or tapped just before`() = runTest {
        val attention = attention()
        attention.tapped()
        listOf("yes I'll allow it when I get home", "did you allow him to go", "hey jetstream turn on wifi", "hey jetstream").forEach {
            assertEquals(Hearing.Ignore, attention.hear(it, confirming, VoiceMatch.SAME), it)
        }
        listOf("no", "Don't!", "deny it", "no wait", "no, leave it", "please don't", "absolutely not", "nope not that one", "never mind").forEach { assertEquals(Hearing.Deny, attention.hear(it, confirming, VoiceMatch.DIFFERENT), it) }
    }

    @Test
    fun `an approval never lands on a later confirmation`() = runTest {
        var moment: Moment = confirming
        val slowVoice = Utterance("allow it", voice = { delay(100); moment = Moment.Confirming(number = 2); VoiceMatch.SAME })
        assertEquals(Hearing.Ignore, attention().hear(slowVoice) { moment })
    }

    @Test
    fun `a question takes an answer and not the talk around it`() = runTest {
        val attention = attention(
            Judge(
                "the one from work" to SpeechKind.ANSWER, "yes" to SpeechKind.ANSWER, "pass me the salt" to SpeechKind.IGNORE,
                "maybe later" to SpeechKind.UNSURE, "forget the whole thing" to SpeechKind.STOP,
            ),
        )
        assertEquals(Hearing.Answer("the one from work"), attention.hear("the one from work", asking))
        assertEquals(Hearing.Answer("yes"), attention.hear("yes", asking))
        assertEquals(Hearing.Answer("the tall one"), attention.hear("Hey JetStream, the tall one", asking))
        assertEquals(Hearing.Ignore, attention.hear("pass me the salt", asking))
        assertEquals(Hearing.Ignore, attention.hear("hmm", asking))
        assertEquals(Hearing.Offer("maybe later"), attention.hear("maybe later", asking))
        assertEquals(Hearing.Stop, attention.hear("forget the whole thing", asking))
    }

    @Test
    fun `another voice can start, change and answer nothing by itself`() = runTest {
        val attention = attention(
            Judge(
                "what's the weather" to SpeechKind.REQUEST, "turn it down" to SpeechKind.UNSURE, "not that one" to SpeechKind.CORRECTION,
                "the second one" to SpeechKind.ANSWER,
            ),
        )
        assertEquals(Hearing.Offer("turn on dark mode"), attention.hear("turn on dark mode", Moment.Idle, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.Offer("turn on dark mode"), attention.hear("hey jetstream turn on dark mode", Moment.Idle, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.Offer("what's the weather"), attention.hear("what's the weather", Moment.Idle, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.Ignore, attention.hear("turn it down", Moment.Idle, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.Offer("not that one"), attention.hear("not that one", working, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.Ignore, attention.hear("go on", working, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.Offer("the second one"), attention.hear("the second one", asking, VoiceMatch.DIFFERENT))
        assertEquals(Hearing.Ignore, attention.hear("hey jetstream", Moment.Idle, VoiceMatch.DIFFERENT))
    }

    @Test
    fun `the user's own voice does not make side talk a request`() = runTest {
        val attention = attention(Judge("I'll call mum later" to SpeechKind.IGNORE, "turn it down" to SpeechKind.UNSURE))
        assertEquals(Hearing.Ignore, attention.hear("I'll call mum later", Moment.Idle, VoiceMatch.SAME))
        assertEquals(Hearing.Offer("turn it down"), attention.hear("turn it down", Moment.Idle, VoiceMatch.SAME))
    }

    @Test
    fun `a judge that is missing, slow or broken starts and answers nothing, and loses nothing during a task`() = runTest {
        val broken = UtteranceJudge { _, _ -> throw ModelException(ModelErrorKind.NETWORK, "down") }
        val unforeseen = UtteranceJudge { _, _ -> throw IllegalArgumentException("a curly quote in the key") }
        val slow = UtteranceJudge { _, _ -> delay(60_000); Verdict(SpeechKind.REQUEST) }
        for (judge in listOf(null, broken, unforeseen, slow)) {
            val attention = attention(judge)
            assertEquals(Hearing.Offer("find me a plumber"), attention.hear("find me a plumber", Moment.Idle))
            assertEquals(Hearing.Offer("the second one"), attention.hear("the second one", asking))
            assertEquals(Hearing.Add("make it ten", sure = false), attention.hear("make it ten", working))
            assertEquals(Hearing.Start("turn on dark mode"), attention.hear("turn on dark mode", Moment.Idle), "a plain command needs no judge")
        }
        assertTrue(currentTime < 10_000)
    }

    @Test
    fun `with sorting off a task hears everything, and idle speech is only offered`() = runTest {
        val attention = Attention({ null }, clock = { currentTime })
        assertEquals(Hearing.Correct("not that one"), attention.hear("not that one", working))
        assertEquals(Hearing.Offer("find me a plumber"), attention.hear("find me a plumber", Moment.Idle))
        assertEquals(Hearing.Start("find me a plumber"), attention.hear("hey jetstream find me a plumber", Moment.Idle))
    }

    @Test
    fun `a voice check that fails or takes too long counts as no voice check`() = runTest {
        val attention = attention()
        assertEquals(Hearing.Start("turn on dark mode"), attention.hear(Utterance("turn on dark mode", voice = { throw IllegalStateException("no audio") })) { Moment.Idle })
        val stuck = Utterance("turn on dark mode", voice = { delay(60_000); VoiceMatch.DIFFERENT })
        assertEquals(Hearing.Start("turn on dark mode"), attention.hear(stuck) { Moment.Idle })
        assertEquals(Attention.VOICE_WITHIN_MS, currentTime)
        assertEquals(Hearing.TapNeeded, attention.hear(Utterance("allow it", voice = { throw IllegalStateException() })) { confirming })
    }

    @Test
    fun `what was being sorted when the task ended or moved on is not given to the wrong thing`() = runTest {
        suspend fun heardThen(text: String, label: SpeechKind, before: Moment, after: Moment): Hearing {
            var moment = before
            val judge = UtteranceJudge { _, _ -> moment = after; Verdict(label) }
            return attention(judge).hear(Utterance(text)) { moment }
        }
        assertEquals(Hearing.Start("then open maps"), heardThen("then open maps", SpeechKind.NEW_GOAL, working, Moment.Idle))
        assertEquals(Hearing.Offer("it's too bright"), heardThen("it's too bright", SpeechKind.UNSURE, working, Moment.Idle))
        assertEquals(Hearing.Add("find a plumber", sure = true), heardThen("find a plumber", SpeechKind.REQUEST, Moment.Idle, working))
        assertEquals(Hearing.Ignore, heardThen("yes", SpeechKind.ANSWER, asking, confirming))
        val next = Moment.Asking("And which Tolu?", number = 2)
        assertEquals(Hearing.Ignore, heardThen("yes", SpeechKind.ANSWER, asking, next), "offered, it would be one tap from answering the wrong question")
        assertEquals(Hearing.Ignore, heardThen("maybe", SpeechKind.UNSURE, asking, next))
        assertEquals(Hearing.Ignore, heardThen("find a plumber", SpeechKind.REQUEST, Moment.Idle, next))
        assertEquals(Hearing.Offer("the second one"), heardThen("the second one", SpeechKind.ANSWER, asking, working))
        assertEquals(Hearing.Ignore, heardThen("abandon all of it", SpeechKind.STOP, working, Moment.Idle))
    }

    @Test
    fun `speech that GPT-Live took for a request is not judged twice, and still approves nothing`() = runTest {
        val attention = attention()
        assertEquals(Hearing.Start("find me a plumber"), attention.hear(Utterance("find me a plumber", vouched = true)) { Moment.Idle })
        assertEquals(Hearing.Answer("the tall one"), attention.hear(Utterance("the tall one", vouched = true)) { asking })
        assertEquals(Hearing.TapNeeded, attention.hear(Utterance("yes", vouched = true)) { confirming })
    }
}
