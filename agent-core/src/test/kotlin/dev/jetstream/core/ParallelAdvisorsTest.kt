package dev.jetstream.core

import dev.jetstream.core.agent.AdviceReply
import dev.jetstream.core.agent.AdviceRequest
import dev.jetstream.core.agent.AdvisorRole
import dev.jetstream.core.agent.AdvisoryModel
import dev.jetstream.core.agent.AgentLoop
import dev.jetstream.core.agent.AgentOutcome
import dev.jetstream.core.agent.ModelTurn
import dev.jetstream.core.agent.ParallelAdvisors
import dev.jetstream.core.agent.Part
import dev.jetstream.core.agent.ScriptedModelSession
import dev.jetstream.core.agent.StopKind
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ParallelAdvisorsTest {
    @Test
    fun `complex requests launch both advisors and consume only ready advice`() = runTest {
        val requests = mutableListOf<AdviceRequest>()
        val advisors = ParallelAdvisors(backgroundScope, AdvisoryModel {
            requests += it
            delay(if (it.role == AdvisorRole.PLANNER) 100 else 200)
            AdviceReply("Use the visible control.")
        }, dispatcher = StandardTestDispatcher(testScheduler))
        advisors.start("Draw Batman")
        advisors.review(0, "sketchbook", listOf(Part.Image(byteArrayOf(1))), emptyList(), false)
        runCurrent()
        assertEquals(setOf(AdvisorRole.PLANNER, AdvisorRole.REVIEWER), requests.map { it.role }.toSet())
        assertTrue(advisors.takeReady("sketchbook", 0).isEmpty())
        advanceTimeBy(100)
        runCurrent()
        assertTrue(advisors.takeReady("sketchbook", 1).single().text.contains("planner"))
        advanceTimeBy(100)
        runCurrent()
        assertTrue(advisors.takeReady("sketchbook", 1).single().text.contains("reviewer"))
        advisors.stop()
    }

    @Test
    fun `simple requests have no advisors and correction cancels old advice`() = runTest {
        val requests = mutableListOf<AdviceRequest>()
        val advisors = ParallelAdvisors(backgroundScope, AdvisoryModel {
            requests += it
            delay(100)
            AdviceReply(it.goal)
        }, dispatcher = StandardTestDispatcher(testScheduler))
        advisors.start("Turn on dark mode")
        advisors.review(0, "settings", listOf(Part.Image(byteArrayOf(1))), emptyList(), false)
        runCurrent()
        assertTrue(requests.isEmpty())
        advisors.start("Draw Batman")
        runCurrent()
        advisors.invalidate()
        advisors.revise("Draw Superman instead")
        runCurrent()
        advanceTimeBy(100)
        runCurrent()
        val advice = advisors.takeReady("sketchbook", 1).single().text
        assertTrue(advice.contains("Draw Superman instead"))
        assertEquals(2, requests.size)
        advisors.stop()
        assertTrue(advisors.takeReady("sketchbook", 2).isEmpty())
    }

    @Test
    fun `reviewer refreshes on app changes and discards outdated advice`() {
        runTest {
            val seen = mutableListOf<Byte>()
            val advisors = ParallelAdvisors(backgroundScope, AdvisoryModel {
                if (it.role == AdvisorRole.PLANNER) AdviceReply("Plan")
                else {
                    val image = it.observation.filterIsInstance<Part.Image>().single()
                    seen += image.jpeg.first()
                    delay(100)
                    AdviceReply("Review " + image.jpeg.first())
                }
            }, dispatcher = StandardTestDispatcher(testScheduler))
            advisors.start("Draw Batman")
            advisors.review(0, "home", listOf(Part.Image(byteArrayOf(1))), emptyList(), false)
            runCurrent()
            advisors.review(1, "sketchbook", listOf(Part.Image(byteArrayOf(2))), emptyList(), false)
            runCurrent()
            advanceTimeBy(100)
            runCurrent()
            val advice = advisors.takeReady("sketchbook", 1).joinToString { it.text }
            assertEquals(listOf<Byte>(1, 2), seen)
            assertTrue(advice.contains("Review 2"))
            assertTrue(!advice.contains("Review 1"))
            advisors.stop()
        }
    }

    @Test
    fun `executor finishes even while both advisors are waiting`() = runTest {
        val requests = mutableListOf<AdvisorRole>()
        val advisors = ParallelAdvisors(backgroundScope, AdvisoryModel {
            requests += it.role
            awaitCancellation()
        }, dispatcher = StandardTestDispatcher(testScheduler))
        val device = FakeDeviceController()
        val session = ScriptedModelSession(listOf(ModelTurn("Done.", emptyList(), StopKind.END_TURN)))
        val result = AgentLoop(device, session, advisors = advisors).run("Draw Batman")
        assertIs<AgentOutcome.Completed>(result)
        assertEquals(0L, testScheduler.currentTime)
        runCurrent()
        assertTrue(advisors.takeReady("sketchbook", 1).isEmpty())
    }
}
