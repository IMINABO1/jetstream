package dev.jetstream.core

import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.AgentEvent
import dev.jetstream.core.agent.AgentLoop
import dev.jetstream.core.agent.AgentOutcome
import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.ModelSession
import dev.jetstream.core.agent.ModelTurn
import dev.jetstream.core.agent.Part
import dev.jetstream.core.agent.ScriptedModelSession
import dev.jetstream.core.agent.StopKind
import dev.jetstream.core.agent.UserTurn
import dev.jetstream.core.tools.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AgentLoopTest {
    private val device = FakeDeviceController()

    private fun tap(id: String, x: Int = 100, y: Int = 100) = ToolCall(id, "tap", mapOf("x" to x, "y" to y))
    private fun tools(vararg calls: ToolCall) = ModelTurn("", calls.toList(), StopKind.TOOL_USE)
    private fun done(text: String) = ModelTurn(text, emptyList(), StopKind.END_TURN)

    private fun UserTurn.images() = (parts + toolResults.flatMap { it.parts }).count { it is Part.Image }
    private fun UserTurn.texts() = parts.filterIsInstance<Part.Text>().map { it.text }

    @Test
    fun `a finished task is condensed to what was asked and the steps taken, and one that was cut short stays open`() = runTest {
        val cutOff = ModelTurn("", emptyList(), StopKind.MAX_TOKENS)
        val session = ScriptedModelSession(listOf(cutOff, tools(tap("a")), done("Dark mode is on.")), marks = true)
        val loop = AgentLoop(device, session)
        assertTrue(loop.run("open the settings") is AgentOutcome.Failed)
        assertTrue(session.condensed.isEmpty())
        assertEquals(AgentOutcome.Completed("Dark mode is on."), loop.run("turn on dark mode"))
        val (asked, account) = session.condensed.single()
        assertTrue("open the settings" in asked && "turn on dark mode" in asked, asked)
        assertEquals("Dark mode is on.\n(Steps taken: tap)", account)
    }

    @Test
    fun `runs tool calls in order and attaches one observation to the last result`() = runTest {
        val session = ScriptedModelSession(listOf(tools(tap("a"), tap("b", 200, 200)), done("All set.")))
        val events = mutableListOf<AgentEvent>()
        val outcome = AgentLoop(device, session, onEvent = { events += it }).run("tap twice")

        assertEquals(AgentOutcome.Completed("All set."), outcome)
        assertEquals(2, device.gestures.size)
        val (request, results) = session.received
        assertEquals("tap twice", request.texts().first())
        assertEquals(1, request.images())
        assertEquals(listOf("a", "b"), results.toolResults.map { it.toolUseId })
        assertEquals(1, results.images())
        assertTrue(results.toolResults[0].parts.none { it is Part.Image })
        assertTrue(results.toolResults[1].parts.any { it is Part.Image })
        assertEquals(2, device.screenshots)
        assertEquals(2, events.count { it is AgentEvent.ToolFinished })
    }

    @Test
    fun `invalid tool input becomes an error result and never reaches the device`() = runTest {
        val session = ScriptedModelSession(listOf(tools(tap("a", 99_999, 5)), done("ok")))
        AgentLoop(device, session).run("go")
        assertTrue(device.gestures.isEmpty())
        val result = session.received[1].toolResults.single()
        assertTrue(result.isError)
        assertTrue("outside" in (result.parts.first() as Part.Text).text)
    }

    @Test
    fun `stops at the step cap and answers the last tool calls on the next request`() = runTest {
        val session = ScriptedModelSession(listOf(tools(tap("a")), tools(tap("b")), done("continued")))
        val loop = AgentLoop(device, session, AgentConfig(stepCap = 2))
        assertEquals(AgentOutcome.StepLimit(2), loop.run("loop forever"))
        assertEquals(2, session.received.size)

        assertEquals(AgentOutcome.Completed("continued"), loop.run("keep going"))
        val resumed = session.received[2]
        assertEquals(listOf("b"), resumed.toolResults.map { it.toolUseId })
        assertEquals("keep going", resumed.texts().first())
        assertEquals(1, resumed.images())
    }

    @Test
    fun `stopping while the screen settles after an action leaves it answered for the next run`() = runTest {
        val session = ScriptedModelSession(listOf(tools(tap("a")), done("fresh start")))
        val loop = AgentLoop(device, session)
        val settling = CompletableDeferred<Unit>()
        device.onIdle = {
            settling.complete(Unit)
            awaitCancellation()
        }
        val job = async { loop.run("tap once") }
        settling.await()
        job.cancelAndJoin()

        device.onIdle = {}
        assertEquals(AgentOutcome.Completed("fresh start"), loop.run("never mind"))
        assertEquals(listOf("a"), session.received[1].toolResults.map { it.toolUseId })
    }

    @Test
    fun `cancelling mid-gesture leaves every tool call answered for the next run`() = runTest {
        val session = ScriptedModelSession(listOf(tools(tap("a"), tap("b"), tap("c")), done("fresh start")))
        val loop = AgentLoop(device, session)
        var dispatched = 0
        val secondGesture = CompletableDeferred<Unit>()
        device.onDispatch = {
            if (++dispatched == 2) {
                secondGesture.complete(Unit)
                awaitCancellation()
            }
        }
        val job = async { loop.run("tap three times") }
        secondGesture.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, device.gestures.size)

        device.onDispatch = {}
        assertEquals(AgentOutcome.Completed("fresh start"), loop.run("never mind"))
        val next = session.received[1]
        assertEquals(listOf("a", "b", "c"), next.toolResults.map { it.toolUseId })
        assertEquals(listOf(false, true, true), next.toolResults.map { it.isError })
        assertEquals(listOf(AgentLoop.STOPPED_NOTE, "never mind"), next.texts().take(2))
    }

    @Test
    fun `a request after a stop is told that the stopped task is over, and one after a finished task is not`() = runTest {
        val session = object : ModelSession {
            val received = mutableListOf<UserTurn>()
            var hang = false
            val replies = ArrayDeque(listOf(tools(tap("a")), done("clock opened"), done("done again")))
            override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
                if (hang) awaitCancellation()
                received += turn
                return replies.removeFirst().also { hang = replies.size == 2 }
            }
        }
        val loop = AgentLoop(device, session)
        val job = async { loop.run("open settings, then display, then sound, then battery") }
        runCurrent()
        testScheduler.advanceUntilIdle()
        job.cancelAndJoin()

        session.hang = false
        loop.run("open the clock")
        val afterStop = session.received.last().texts()
        assertEquals(AgentLoop.STOPPED_NOTE, afterStop.first())
        assertTrue("open the clock" in afterStop)

        loop.run("and again")
        assertTrue(session.received.last().texts().none { it == AgentLoop.STOPPED_NOTE })
    }

    @Test
    fun `a request sent ahead touches nothing until it is run, and is then not sent twice`() = runTest {
        val session = ScriptedModelSession(listOf(tools(tap("a")), done("All set.")))
        val loop = AgentLoop(device, session)
        loop.prepare("tap once", this)
        testScheduler.advanceUntilIdle()
        assertEquals(1, session.received.size)
        assertEquals(0, device.gestures.size)

        assertEquals(AgentOutcome.Completed("All set."), loop.run("tap once"))
        assertEquals(1, device.gestures.size)
        assertEquals(2, session.received.size)
        assertEquals("tap once", session.received[0].texts().first())
        assertFalse(loop.spoiled)
    }

    @Test
    fun `a request sent ahead and thrown away in time leaves the conversation as it was`() = runTest {
        val session = object : ModelSession {
            val received = mutableListOf<UserTurn>()
            var hang = true
            override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
                if (hang) awaitCancellation()
                received += turn
                return done("ok")
            }
        }
        val loop = AgentLoop(device, session)
        loop.prepare("did you feed the dog", this)
        testScheduler.advanceUntilIdle()
        loop.discardPrepared()
        testScheduler.advanceUntilIdle()
        assertFalse(loop.spoiled)
        assertEquals(0, device.gestures.size)

        session.hang = false
        assertEquals(AgentOutcome.Completed("ok"), loop.run("open the clock"))
        assertEquals(listOf("open the clock"), session.received.single().texts().take(1))
    }

    @Test
    fun `a reply thrown away after it arrived marks the conversation as spoiled, and a different request does not use it`() = runTest {
        val session = ScriptedModelSession(listOf(tools(tap("a")), done("for the second")))
        val loop = AgentLoop(device, session)
        loop.prepare("first words", this)
        testScheduler.advanceUntilIdle()
        assertEquals(AgentOutcome.Completed("for the second"), loop.run("second words"))
        assertTrue(loop.spoiled)
        assertEquals(0, device.gestures.size)
        assertEquals("second words", session.received.last().texts().first())
    }

    @Test
    fun `cancelling while the model is thinking keeps owed results and drops the request`() = runTest {
        val session = object : ModelSession {
            val received = mutableListOf<UserTurn>()
            var hang = false
            val replies = ArrayDeque(listOf(tools(tap("a")), done("later")))
            override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
                if (hang) awaitCancellation()
                received += turn
                return replies.removeFirst().also { hang = replies.size == 1 }
            }
        }
        val loop = AgentLoop(device, session)
        val job = async { loop.run("first") }
        runCurrent()
        testScheduler.advanceUntilIdle()
        job.cancelAndJoin()

        session.hang = false
        assertEquals(AgentOutcome.Completed("later"), loop.run("second"))
        val next = session.received.last()
        assertEquals(listOf("a"), next.toolResults.map { it.toolUseId })
        assertFalse(next.toolResults.single().isError)
        assertEquals(listOf(AgentLoop.STOPPED_NOTE, "second"), next.texts().take(2))
    }

    @Test
    fun `an injected message redirects the task at the next step boundary`() = runTest {
        lateinit var loop: AgentLoop
        val session = object : ModelSession {
            val received = mutableListOf<UserTurn>()
            val replies = ArrayDeque(listOf(tools(tap("a")), tools(tap("b")), done("done"), done("really done")))
            override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
                received += turn
                if (received.size == 1) loop.inject("actually open settings")
                if (received.size == 3) loop.inject("one more thing")
                return replies.removeFirst()
            }
        }
        loop = AgentLoop(device, session)
        assertEquals(AgentOutcome.Completed("really done"), loop.run("open youtube"))
        assertEquals(listOf("The user says: actually open settings"), session.received[1].texts())
        assertEquals("The user says: one more thing", session.received[3].texts().first())
        assertEquals(1, session.received[3].images())
    }

    @Test
    fun `a refusal runs no tools and is not treated as answered`() = runTest {
        val refusal = ModelTurn("", listOf(tap("x")), StopKind.REFUSAL, "category: cyber")
        val session = ScriptedModelSession(listOf(tools(tap("a")), refusal, done("ok")))
        val loop = AgentLoop(device, session)
        val outcome = loop.run("do something")
        assertIs<AgentOutcome.Refused>(outcome)
        assertTrue("cyber" in outcome.message)
        assertEquals(1, device.gestures.size)

        loop.run("something else")
        assertEquals(listOf("a"), session.received.last().toolResults.map { it.toolUseId })
    }

    @Test
    fun `a truncated reply runs no tools`() = runTest {
        val session = ScriptedModelSession(listOf(ModelTurn("", listOf(tap("x")), StopKind.MAX_TOKENS)))
        assertIs<AgentOutcome.Failed>(AgentLoop(device, session).run("go"))
        assertTrue(device.gestures.isEmpty())
    }

    @Test
    fun `model errors surface their user-facing message`() = runTest {
        val session = object : ModelSession {
            override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn =
                throw ModelException(ModelErrorKind.AUTH, "Bad key.")
        }
        assertEquals(AgentOutcome.Failed("Bad key."), AgentLoop(device, session).run("go"))
    }

    @Test
    fun `a protected app in the foreground is never screenshotted`() = runTest {
        device.foreground = "com.example.bank"
        val session = ScriptedModelSession(listOf(tools(tap("a")), done("I can't act in your banking app.")))
        AgentLoop(device, session).run("pay my bill")
        assertEquals(0, device.screenshots)
        assertEquals(0, session.received.sumOf { it.images() })
        assertTrue(session.received[0].texts().any { "protected app" in it })
        assertTrue(session.received[1].toolResults.single().isError)
        assertTrue(device.gestures.isEmpty())
    }

    @Test
    fun `ask_user routes through the callback and returns the answer to the model`() = runTest {
        val ask = ToolCall("q", "ask_user", mapOf("question" to "Send it to Sam?"))
        val session = ScriptedModelSession(listOf(tools(ask), done("Sent.")))
        val asked = mutableListOf<String>()
        AgentLoop(device, session, askUser = { asked += it; "yes please" }).run("message sam")
        assertEquals(listOf("Send it to Sam?"), asked)
        val text = (session.received[1].toolResults.single().parts.first() as Part.Text).text
        assertEquals("The user answered: yes please", text)
    }

    @Test
    fun `a second run while one is active is rejected`() = runTest {
        val session = object : ModelSession {
            override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn = awaitCancellation()
        }
        val loop = AgentLoop(device, session)
        val job = async { loop.run("first") }
        runCurrent()
        val second = runCatching { loop.run("second") }
        assertIs<IllegalStateException>(second.exceptionOrNull())
        job.cancelAndJoin()
    }
}
