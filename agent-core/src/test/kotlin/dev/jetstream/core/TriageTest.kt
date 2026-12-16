package dev.jetstream.core

import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.AgentEvent
import dev.jetstream.core.agent.AgentLoop
import dev.jetstream.core.agent.AgentOutcome
import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.ModelSession
import dev.jetstream.core.agent.ModelTurn
import dev.jetstream.core.agent.Part
import dev.jetstream.core.agent.PlanItem
import dev.jetstream.core.agent.PlanStatus
import dev.jetstream.core.agent.SpeechKind
import dev.jetstream.core.agent.StopKind
import dev.jetstream.core.agent.Triage
import dev.jetstream.core.agent.UserTurn
import dev.jetstream.core.agent.UtteranceJudge
import dev.jetstream.core.agent.UtteranceRepair
import dev.jetstream.core.agent.Verdict
import dev.jetstream.core.attention.Exchange
import dev.jetstream.core.attention.Known
import dev.jetstream.core.attention.Moment
import dev.jetstream.core.attention.Scene
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.triage.JevJudge
import dev.jetstream.core.triage.OpenAiJudge
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

@OptIn(ExperimentalCoroutinesApi::class)
class TriageTest {
    private val working = Moment.Working("turn on dark theme", listOf(PlanItem("Dark theme", PlanStatus.IN_PROGRESS)), "Opening settings")
    private val state = Scene(working)

    @Test
    fun `murmurs and the spoken commands are settled without a model`() {
        assertEquals(SpeechKind.IGNORE, Triage.local("Mm-hmm."))
        assertEquals(SpeechKind.IGNORE, Triage.local("Hmm, okay."))
        assertNull(Triage.local("Hmm, turn it down"))
        assertEquals(SpeechKind.IGNORE, Triage.local("okay, cool"))
        assertEquals(SpeechKind.IGNORE, Triage.local("  "))
        assertEquals(SpeechKind.STOP, Triage.local("Stop!"))
        assertEquals(SpeechKind.PAUSE, Triage.local("hold on"))
        assertEquals(SpeechKind.RESUME, Triage.local("okay go on"))
        assertNull(Triage.local("okay turn it off"))
        assertNull(Triage.local("don't stop the music"))
    }

    @Test
    fun `the judge's reply is read leniently, and what cannot be read is unsure`() {
        assertEquals(SpeechKind.CORRECTION, Triage.parse("CORRECTION", working).kind)
        assertEquals(SpeechKind.NEW_GOAL, Triage.parse(" new_goal.\n", working).kind)
        assertEquals(Verdict(SpeechKind.QUESTION, "Turning on dark theme.", "judge"), Triage.parse("QUESTION\nTurning on dark theme.", working))
        assertEquals(SpeechKind.NEW_GOAL, Triage.parse("QUESTION\n?", working).kind, "a question it cannot answer goes to the task's model")
        assertEquals(SpeechKind.UNSURE, Triage.parse("I think this is background talk", working).kind)
        assertEquals(SpeechKind.UNSURE, Triage.parse("", working).kind)
    }

    @Test
    fun `the judge is told the task, the plan and what was heard`() {
        val text = Triage.describe(state, "not that one")
        assertTrue("turn on dark theme" in text && "[in_progress] Dark theme" in text && "Opening settings" in text)
        assertTrue(text.endsWith("Heard: \"not that one\""))
    }

    @Test
    fun `the judge is told what came before, how long ago, and the question that is waiting`() {
        val idle = Triage.describe(Scene(Moment.Idle, listOf(Exchange("turn on dark mode", "Dark mode is on.", 6)), activeSecondsAgo = 6), "and bluetooth too")
        assertTrue("6 s ago" in idle && "turn on dark mode" in idle && "Dark mode is on." in idle, idle)
        assertTrue("Which Tunde?" in Triage.describe(Scene(Moment.Asking("Which Tunde?")), "the first one"))
    }

    @Test
    fun `a label that does not belong to the moment is unsure, so it cannot start or answer anything`() {
        assertEquals(SpeechKind.REQUEST, Triage.parse("REQUEST", Moment.Idle).kind)
        assertEquals(SpeechKind.UNSURE, Triage.parse("REQUEST", working).kind)
        assertEquals(SpeechKind.UNSURE, Triage.parse("CORRECTION", Moment.Idle).kind)
        assertEquals(SpeechKind.ANSWER, Triage.parse("answer", Moment.Asking("Which one?")).kind)
        assertEquals(SpeechKind.UNSURE, Triage.parse("ANSWER", Moment.Idle).kind)
    }

    @Test
    fun `a repair is kept only when it is a repair of what was heard, and the repaired sentence is the one judged`() = runTest {
        val idle = Scene(Moment.Idle, known = Known())
        val judged = mutableListOf<String>()
        val judge = UtteranceJudge { said, _ -> judged += said; Verdict(if ("Olumide" in said) SpeechKind.REQUEST else SpeechKind.IGNORE, source = "judge") }
        suspend fun heard(heard: String, reply: String?) = Triage(judge, repair = { _, _ -> reply }).classify(heard, idle)
        val fixed = heard("send a message to all you me day", "send a message to Olumide")
        assertEquals("send a message to Olumide", fixed.heardAs)
        assertEquals(SpeechKind.REQUEST, fixed.kind)
        assertEquals(listOf("send a message to all you me day", "send a message to Olumide"), judged)
        assertEquals("open Chrome", heard("open crumb", "\"open Chrome\"").heardAs)
        assertEquals(null, heard("Open the clock.", "open the clock").heardAs)
        assertEquals(null, heard("did you eat already", "The user is talking to someone else about food and not to the assistant at all.").heardAs)
        assertEquals(null, heard("we talked about the weather for an hour", "open Spotify").heardAs)
        assertEquals(null, heard("open crumb", null).heardAs)
    }

    @Test
    fun `a repair brings in a listed name only where the words it replaces sound like it`() = runTest {
        val known = Known(apps = listOf("WhatsApp", "Spotify", "Chrome"), names = listOf("Olumide", "Tunde", "Adaeze", "Chidi", "Ngozi", "Family group"))
        fun fits(heard: String, repaired: String) = Triage.namesSoundAlike(repaired, heard, known)
        assertTrue(fits("send a message to all you me day", "send a message to Olumide"))
        assertTrue(fits("text and go see I'm outside", "text Ngozi I'm outside"))
        assertTrue(fits("call a days a", "call Adaeze"))
        assertTrue(fits("message today I'll be late", "message Tunde I'll be late"))
        assertTrue(fits("message cheery good morning", "message Chidi good morning"))
        assertTrue(fits("what's up to day and tell him I'm coming", "WhatsApp Tunde and tell him I'm coming"))
        assertTrue(fits("reply to the family grew", "reply to the Family group"))
        assertTrue(fits("open crumb", "open Chrome"))
        assertTrue(fits("right a message to Chidi", "write a message to Chidi"), "no name was brought in")
        assertFalse(fits("send a message to carry chi", "send a message to Chidi"))
        assertFalse(fits("send a message to Kelechi", "send a message to Chidi"))
        assertFalse(fits("send a message", "send Tunde a message"))
        assertFalse(fits("text and go see I'm outside", "text Adaeze I'm outside"), "Ngozi sounds nearer")
        val judge = UtteranceJudge { _, _ -> Verdict(SpeechKind.REQUEST, source = "judge") }
        val wrong = Triage(judge, repair = { _, _ -> "send a message to Chidi" }).classify("send a message to carry chi", Scene(Moment.Idle, known = known))
        assertEquals(null, wrong.heardAs)
    }

    @Test
    fun `a repair that is slow or broken leaves the judge's answer as it was, and none is asked for during a task`() = runTest {
        val idle = Scene(Moment.Idle, known = Known())
        val judge = UtteranceJudge { _, _ -> Verdict(SpeechKind.REQUEST, source = "judge") }
        val slow = Triage(judge, timeoutMs = 1500, repair = { _, _ -> delay(5000); "open Chrome" }).classify("open crumb", idle)
        assertEquals(SpeechKind.REQUEST to null, slow.kind to slow.heardAs)
        assertTrue(currentTime <= 400, "the judge's answer waited $currentTime ms for the repair")
        val broken = Triage(judge, repair = { _, _ -> throw ModelException(ModelErrorKind.NETWORK, "down") }).classify("open crumb", idle)
        assertEquals(SpeechKind.REQUEST to null, broken.kind to broken.heardAs)
        var asked = false
        Triage(judge, repair = { _, _ -> asked = true; "make it eleven" }).classify("make it ten", state)
        assertFalse(asked)
    }

    @Test
    fun `a judge that is missing, slow or broken never drops or interrupts`() = runTest {
        assertEquals(SpeechKind.UNSURE, Triage(null).classify("make it ten", state).kind)
        val slow = UtteranceJudge { _, _ -> delay(5000); Verdict(SpeechKind.IGNORE) }
        assertEquals("judge timed out", Triage(slow, timeoutMs = 1500).classify("make it ten", state).source)
        val broken = UtteranceJudge { _, _ -> throw ModelException(ModelErrorKind.NETWORK, "down") }
        assertEquals(SpeechKind.UNSURE, Triage(broken).classify("make it ten", state).kind)
        val fine = UtteranceJudge { _, _ -> Verdict(SpeechKind.CORRECTION, source = "judge") }
        assertEquals(SpeechKind.CORRECTION, Triage(fine).classify("make it ten", state).kind)
        var asked = false
        assertEquals(SpeechKind.IGNORE, Triage(UtteranceJudge { _, _ -> asked = true; Verdict(SpeechKind.STOP) }).classify("uh huh", state).kind)
        assertFalse(asked, "a murmur is not sent anywhere")
    }

    private val server = MockWebServer()

    @Test
    fun `Jev's answer needs to be confident before it drops or interrupts`() = runBlocking {
        fun answer(choice: String, sure: Double) =
            MockResponse().setBody("""{"answers":{"kind":{"type":"choice","choice":"$choice","probabilities":{"$choice":$sure},"confidence":$sure}}}""")
        listOf(answer("IGNORE", 0.97), answer("IGNORE", 0.6), answer("CORRECTION", 0.5), answer("NEW_GOAL", 0.55), answer("QUESTION", 0.9))
            .forEach(server::enqueue)
        val judge = JevJudge("k", "typesafe/jev-1.13", server.url("/api/v1/decisions").toString(), OkHttpClient())
        val kinds = (1..5).map { judge.judge("x", state).kind }
        assertEquals(listOf(SpeechKind.IGNORE, SpeechKind.UNSURE, SpeechKind.UNSURE, SpeechKind.NEW_GOAL, SpeechKind.NEW_GOAL), kinds)
        val sent = ObjectMapper().readTree(server.takeRequest().body.readUtf8())
        assertEquals(8, sent["questions"]["kind"]["criteria"].size())
        assertEquals("choice", sent["questions"]["kind"]["type"].asText())
        server.shutdown()
    }

    @Test
    fun `while idle Jev needs to be confident to start something, and not to ignore it`() = runBlocking {
        fun answer(choice: String, sure: Double) =
            MockResponse().setBody("""{"answers":{"kind":{"type":"choice","choice":"$choice","probabilities":{"$choice":$sure}}}}""")
        listOf(answer("REQUEST", 0.95), answer("REQUEST", 0.7), answer("IGNORE", 0.6)).forEach(server::enqueue)
        val judge = JevJudge("k", "typesafe/jev-1.13", server.url("/api/v1/decisions").toString(), OkHttpClient())
        assertEquals(listOf(SpeechKind.REQUEST, SpeechKind.UNSURE, SpeechKind.IGNORE), (1..3).map { judge.judge("x", Scene(Moment.Idle)).kind })
        val offered = ObjectMapper().readTree(server.takeRequest().body.readUtf8())["questions"]["kind"]["criteria"].fieldNames().asSequence().toSet()
        assertEquals(setOf("REQUEST", "IGNORE", "UNSURE"), offered)
        server.shutdown()
    }

    @Test
    fun `the OpenAI judge reads the label and the answer from the reply, and a refusal to serve is an error`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"output":[{"type":"message","content":[{"type":"output_text","text":"QUESTION\nTwo left."}]}]}"""))
        server.enqueue(MockResponse().setResponseCode(429))
        val judge = OpenAiJudge("k", "gpt-6-luna", server.url("/v1/responses").toString(), OkHttpClient())
        assertEquals(Verdict(SpeechKind.QUESTION, "Two left.", "judge"), judge.judge("how many left", state))
        assertEquals(SpeechKind.UNSURE, Triage(judge).classify("how many left", state).kind)
        server.shutdown()
    }

    private val device = FakeDeviceController()
    private fun tap(id: String) = ToolCall(id, "tap", mapOf("x" to 100, "y" to 100))
    private fun tools(vararg calls: ToolCall) = ModelTurn("", calls.toList(), StopKind.TOOL_USE)
    private fun done(text: String) = ModelTurn(text, emptyList(), StopKind.END_TURN)
    private fun UserTurn.said() = (toolResults.flatMap { it.parts } + parts).filterIsInstance<Part.Text>()
        .filter { it.text.startsWith(AgentLoop.SPOKEN_PREFIX) }.map { it.text.removePrefix(AgentLoop.SPOKEN_PREFIX) }

    @Test
    fun `something more to do waits for the next request and throws no work away`() = runTest {
        val release = CompletableDeferred<Unit>()
        val started = mutableListOf<UserTurn>()
        val replies = ArrayDeque(listOf(tools(tap("a"), tap("b")), done("Both.")))
        val session = object : ModelSession {
            override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
                started += turn
                if (started.size == 1) release.await()
                return replies.removeFirst()
            }
        }
        val events = mutableListOf<AgentEvent>()
        val loop = AgentLoop(device, session, onEvent = { events += it })
        val task = async { loop.run("tap two things") }
        runCurrent()

        loop.inject("and then open the clock", spoken = true, interrupt = false)
        runCurrent()
        assertEquals(1, started.size, "the request in flight is left alone")

        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(AgentOutcome.Completed("Both."), task.await())
        assertFalse(AgentEvent.ReplyDiscarded in events)
        assertEquals(2, device.gestures.size, "the whole batch ran")
        assertEquals(listOf("and then open the clock"), started[1].said())
        assertEquals(2, started.size)
    }
}
