package dev.jetstream.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue

enum class AdvisorRole { PLANNER, REVIEWER }

data class AdviceRequest(
    val role: AdvisorRole,
    val goal: String,
    val steps: List<String> = emptyList(),
    val observation: List<Part> = emptyList(),
)

data class AdviceReply(val text: String, val usage: Usage = Usage())

fun interface AdvisoryModel {
    suspend fun advise(request: AdviceRequest): AdviceReply
}

class ParallelAdvisors(
    private val scope: CoroutineScope,
    private val model: AdvisoryModel,
    private val onEvent: (AgentEvent) -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class Ready(
        val role: AdvisorRole,
        val text: String,
        val revision: Long,
        val app: String?,
        val step: Int,
    )

    private val ready = ConcurrentLinkedQueue<Ready>()
    private var planner: Job? = null
    private var reviewer: Job? = null
    private var revision = 0L
    private var goal = ""
    private var complex = false
    private var lastReview = -1
    private var lastReviewedApp: String? = null

    fun start(request: String) {
        stop()
        goal = request
        complex = COMPLEX.containsMatchIn(request)
        if (complex) launchPlanner()
    }

    fun invalidate() {
        revision++
        planner?.cancel()
        reviewer?.cancel()
        planner = null
        reviewer = null
        ready.clear()
        lastReview = -1
        lastReviewedApp = null
    }

    fun revise(correction: String) {
        invalidate()
        goal = "$goal\nLatest user message: $correction"
        complex = complex || COMPLEX.containsMatchIn(correction)
        if (complex) launchPlanner()
    }

    fun review(step: Int, app: String?, observation: List<Part>, steps: List<String>, problem: Boolean) {
        if (goal.isBlank() || observation.none { it is Part.Image }) return
        val changedApp = app != lastReviewedApp
        val needsReview = problem || (complex && (lastReview == -1 || changedApp)) || (step >= 3 && lastReview == -1)
        if (!needsReview || step == lastReview) return
        if (reviewer?.isActive == true) {
            if (!changedApp) return
            reviewer?.cancel()
        }
        lastReview = step
        lastReviewedApp = app
        reviewer = launch(AdviceRequest(AdvisorRole.REVIEWER, goal, steps.takeLast(12), observation), app, step)
    }

    fun takeReady(app: String?, step: Int): List<Part.Text> = buildList {
        while (true) {
            val advice = ready.poll() ?: break
            if (advice.revision != revision) continue
            if (advice.role == AdvisorRole.REVIEWER && (advice.app != app || step - advice.step > 2)) continue
            onEvent(AgentEvent.AdvisorNote(advice.role, "used", 0))
            add(Part.Text("$PREFIX${advice.role.name.lowercase()}) (optional; verify against the current screen): ${advice.text}", passing = true))
        }
    }

    fun stop() {
        invalidate()
        goal = ""
        complex = false
    }

    private fun launchPlanner() {
        planner = launch(AdviceRequest(AdvisorRole.PLANNER, goal), app = null, step = 0)
    }

    private fun launch(request: AdviceRequest, app: String?, step: Int): Job {
        val version = revision
        return scope.launch {
            val started = System.nanoTime()
            onEvent(AgentEvent.AdvisorNote(request.role, "started", 0))
            val reply = try {
                withTimeoutOrNull(5_000) { withContext(dispatcher) { model.advise(request) } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (version != revision) return@launch
            val elapsed = (System.nanoTime() - started) / 1_000_000
            if (reply != null && !reply.usage.isEmpty) onEvent(AgentEvent.Used(reply.usage))
            val text = reply?.text?.trim().orEmpty()
            if (text.isNotEmpty() && !text.equals("none", true)) {
                ready.add(Ready(request.role, text.take(1200), version, app, step))
                onEvent(AgentEvent.AdvisorNote(request.role, "ready", elapsed))
            } else {
                onEvent(AgentEvent.AdvisorNote(request.role, "no advice", elapsed))
            }
        }
    }

    companion object {
        internal const val PREFIX = "Background advisor ("
        private val COMPLEX = Regex(
            "\\b(draw|sketch|paint|logo|play|game|2048|tetris|chess|navigate|earth|map|edit|create|build|presentation|compare|then|and)\\b",
            RegexOption.IGNORE_CASE,
        )
    }
}
