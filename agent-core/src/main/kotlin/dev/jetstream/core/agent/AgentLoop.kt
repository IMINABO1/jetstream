package dev.jetstream.core.agent

import dev.jetstream.core.device.DeviceController
import dev.jetstream.core.safety.RiskGate
import dev.jetstream.core.safety.RiskyTarget
import dev.jetstream.core.safety.SafetyPolicy
import dev.jetstream.core.screen.CoordinateMapper
import dev.jetstream.core.screen.ScreenshotSizer
import dev.jetstream.core.screen.Size
import dev.jetstream.core.tools.AgentAction
import dev.jetstream.core.tools.ParseResult
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import dev.jetstream.core.tools.ToolInputParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

sealed interface AgentOutcome {
    data class Completed(val text: String) : AgentOutcome
    data class StepLimit(val steps: Int) : AgentOutcome
    data class Refused(val message: String) : AgentOutcome
    data class Failed(val message: String) : AgentOutcome
}

sealed interface AgentEvent {
    data class Thinking(val step: Int) : AgentEvent
    data class AssistantText(val text: String) : AgentEvent
    data class ToolStarted(val call: ToolCall) : AgentEvent
    data class ToolFinished(val call: ToolCall, val outcome: ToolOutcome) : AgentEvent
    /** An action the model asked for that was not started because the user spoke first. */
    data class ToolSkipped(val call: ToolCall) : AgentEvent
    /** Tokens one model request used. Refused and cut-off requests are billed too, so they report as well. */
    data class Used(val usage: Usage) : AgentEvent
    data class AdvisorNote(val role: AdvisorRole, val status: String, val elapsedMs: Long) : AgentEvent
    data class PlanUpdated(val items: List<PlanItem>) : AgentEvent
    /** The reply that was streaming was thrown away because the user spoke; its text must not be kept. */
    data object ReplyDiscarded : AgentEvent
    data class Paused(val paused: Boolean) : AgentEvent
    /** The next step is being held back because the user has started to say something. */
    data object HeldForSpeech : AgentEvent
    data class Observed(val image: Size, val display: Size, val elements: Int, val foreground: String?) : AgentEvent
    data class StepTimed(val timing: StepTiming) : AgentEvent
    /** Saved steps were repeated without the model. [stopped] says why the model has to carry on from here, if it does. */
    data class Repeated(val actions: Int, val tookMs: Long, val stopped: String?) : AgentEvent
    /** For the log: a shortcut was saved, not saved or dropped, and why. Never holds typed text. */
    data class ShortcutNote(val text: String) : AgentEvent
    /** The model did not answer in time, so the request is being sent once more. */
    data object SlowReply : AgentEvent
}

/** What [AgentLoop.heard] did with an utterance. */
enum class Heard { DELIVERED, STOPPED, PAUSED, RESUMED }

/**
 * The agent loop: request -> model -> tool calls in order -> one fresh screenshot and element
 * list on the tool results -> model, until the model stops calling tools or the step cap is hit.
 *
 * The user can talk while a task runs. [userSpeaking] holds the next action back, and a finished
 * utterance ([heard], [inject]) reaches the model at once: a reply that is still streaming is
 * cancelled and the turn is sent again with the utterance added, and actions of a batch that have
 * not started are skipped. The task itself is never restarted.
 *
 * With [shortcuts], a run that worked is saved, and the same request later repeats it step by step
 * without the model for as long as the screen is the one each step was chosen for. The first step
 * that does not fit hands the task to the model, from the screen as it then is.
 *
 * Cancel by cancelling the coroutine that called [run]. Tool calls the model made but never got
 * an answer to are answered at the start of the next [run], so the history stays well-formed.
 */
class AgentLoop(
    private val device: DeviceController,
    private val session: ModelSession,
    private val config: AgentConfig = AgentConfig(),
    private val policy: SafetyPolicy = SafetyPolicy(),
    askUser: suspend (String) -> String? = { null },
    riskGate: RiskGate? = null,
    confirm: suspend (RiskyTarget) -> Boolean = { false },
    private val shortcuts: Shortcuts? = null,
    private val advisors: ParallelAdvisors? = null,
    private val onEvent: (AgentEvent) -> Unit = {},
) {
    private val watched = WatchedDevice(device, policy)
    private val executor = ToolExecutor(watched, policy, askUser, riskGate, { freshShot }) { target ->
        learner?.rule("the user was asked to allow a step")
        confirm(target)
    }

    /** The last screenshot, until anything is done that may have changed the screen since. */
    @Volatile
    private var freshShot: dev.jetstream.core.device.Screenshot? = null
    private var learner: ShortcutLearner? = null

    /** True once the model has asked for an action in this run. */
    private var usedTools = false

    /** True when the run before this one did not complete, so that the next may only do what was left. */
    private var unfinished = false

    /** What was repeated without the model. Kept until a request that tells it so has been answered. */
    private val unheard = ArrayList<String>()

    /** True when the run before this one was cancelled, which is how a stop reaches the loop. */
    private var stopped = false

    private class Ahead(val turn: UserTurn, val reply: ModelTurn, val seen: Seen?, val mark: Any?)
    private class Prepared(val request: String, val first: Deferred<Ahead?>)

    private var prepared: Prepared? = null
    private var lastSeen: Seen? = null
    private var touchedByPosition = false
    private var tapsInVain = 0

    /** True once a reply was thrown away after the model had given it and could not be taken back: the conversation then holds a request nobody made. */
    var spoiled = false
        private set

    /**
     * Sends the first request of a task that may be about to start, while something else decides
     * whether it should. Nothing is done on the device: the reply waits for [run] with the same
     * request, or is thrown away by [discardPrepared].
     */
    fun prepare(request: String, scope: CoroutineScope) {
        if (running.isLocked || prepared?.request == request) return
        discardPrepared()
        prepared = Prepared(
            request,
            scope.async {
                val unrepeatable = ShortcutRules.unrepeatable(request)
                // A saved run needs no model, so there is nothing to send ahead.
                if (shortcuts != null && unrepeatable == null && shortcuts.find(request, device.currentPackage(), config.strictApprovals) != null) return@async null
                val turn = UserTurn(owed.map(::withoutImages), told(request).map { Part.Text(it) } + observe())
                val seen = lastSeen
                val mark = session.mark()
                try {
                    Ahead(turn, sendTimed(turn) {}, seen, mark)
                } catch (e: ModelException) {
                    null
                }
            },
        )
    }

    /** Null when nothing had been sent ahead, else whether it was thrown away before the model had replied. */
    fun discardPrepared(): Boolean? {
        val ahead = prepared ?: return null
        prepared = null
        val replied = if (ahead.first.isCompleted && !ahead.first.isCancelled) ahead.first.getCompleted() else null
        // The reply is taken back out of the conversation where the session can do that.
        if (replied != null) replied.mark?.let(session::rewind) ?: run { spoiled = true }
        ahead.first.cancel()
        return replied == null
    }

    private fun told(request: String) = listOfNotNull(STOPPED_NOTE.takeIf { stopped }) + unheard + request

    /** The request whose shortcut was just saved or used, for as long as the next message may be a complaint about it. */
    private var justUsed: String? = null
    private val running = Mutex()
    private class Said(val text: String, val spoken: Boolean)

    private val injected = ConcurrentLinkedQueue<Said>()
    private val arrivals = MutableStateFlow(0)
    private val speaking = MutableStateFlow(false)
    private val paused = MutableStateFlow(false)
    @Volatile
    private var runJob: Job? = null
    private var owed: List<ToolResult> = emptyList()
    private var mapper: CoordinateMapper? = null
    private var observeMs = 0L

    /** True while a message that should stop the actions in hand is waiting to be read. */
    @Volatile
    private var urgent = false

    private fun clock(): Long = System.nanoTime() / 1_000_000

    /**
     * Adds a user message to the running task. [spoken] marks it as heard through the microphone
     * mid-task. With [interrupt] a reply that is on its way is thrown away and asked for again with
     * the message; without it the message waits for the next request and nothing in flight is lost.
     */
    fun inject(text: String, spoken: Boolean = false, interrupt: Boolean = true) {
        if (text.isBlank()) return
        injected += Said(text.trim(), spoken)
        advisors?.invalidate()
        if (interrupt) {
            urgent = true
            arrivals.update { it + 1 }
        }
    }

    fun pause() = setPaused(true)

    fun resume() = setPaused(false)

    val isPaused: Boolean get() = paused.value

    /** True once a hold has run out during the sound that is still going on: music or talk that never ends must not hold every step. */
    @Volatile
    private var heldOut = false

    /** True from the moment the recognizer hears speech until the final transcript is in. */
    fun userSpeaking(active: Boolean) {
        if (!active) heldOut = false
        speaking.value = active
    }

    /**
     * Holds the next step once more, for at most a hold's length, even in sound that has already held one: a protest
     * was heard in it, and whether it was meant for JetStream is known only once the sentence is in.
     */
    fun holdForProtest() {
        heldOut = false
        speaking.value = true
    }

    /**
     * A finished utterance heard during a task. Stop, wait and go on act here and never reach the
     * model; everything else is delivered to it, and what it means is the model's call.
     */
    fun heard(utterance: String): Heard = try {
        when (SpokenCommand.of(utterance)) {
            SpokenCommand.STOP -> {
                runJob?.cancel()
                Heard.STOPPED
            }
            SpokenCommand.PAUSE -> {
                setPaused(true)
                Heard.PAUSED
            }
            SpokenCommand.RESUME -> if (paused.value) {
                setPaused(false)
                Heard.RESUMED
            } else {
                inject(utterance, spoken = true)
                Heard.DELIVERED
            }
            null -> {
                inject(utterance, spoken = true)
                Heard.DELIVERED
            }
        }
    } finally {
        // Last, because releasing the hold can run the loop on the spot, and it must find the utterance waiting.
        speaking.value = false
    }

    private fun setPaused(value: Boolean) {
        if (paused.value == value) return
        paused.value = value
        onEvent(AgentEvent.Paused(value))
    }

    suspend fun run(request: String): AgentOutcome {
        check(running.tryLock()) { "a task is already running" }
        try {
            injected.clear()
            speaking.value = false
            paused.value = false
            runJob = currentCoroutineContext()[Job]
            val afterUnfinished = unfinished
            unfinished = true
            return runOrRepeat(request, afterUnfinished).also { unfinished = it !is AgentOutcome.Completed }
        } catch (e: CancellationException) {
            stopped = true
            throw e
        } finally {
            advisors?.stop()
            discardPrepared()
            learner = null
            runJob = null
            paused.value = false
            running.unlock()
        }
    }

    private suspend fun runOrRepeat(request: String, afterUnfinished: Boolean): AgentOutcome {
        justUsed?.let { if (ShortcutRules.isComplaint(request)) drop(it, "the user said it was not right") }
        justUsed = null
        val match = ScreenMatch(device, policy, config.jpegQuality, request)
        val unrepeatable = ShortcutRules.unrepeatable(request)
        val app = if (shortcuts != null && unrepeatable == null) device.currentPackage() else null
        val saved = if (unrepeatable == null) shortcuts?.find(request, app, config.strictApprovals) else null
        val repeated = saved?.let { repeat(request, it, match) }
        if (repeated != null && repeated.stopped == null && saved.proven) {
            justUsed = request
            tellModel("Before this, the user asked: \"$request\". JetStream did it by repeating the steps that worked last time, without you.")
            onEvent(AgentEvent.AssistantText(REPEATED))
            return AgentOutcome.Completed(REPEATED)
        }
        val halfDone = repeated?.takeIf { it.done.isNotEmpty() }
        halfDone?.let { tellModel(handOver(request, it)) }
        learner = if (shortcuts != null && halfDone == null) {
            ShortcutLearner(request, app, config.strictApprovals, policy, match).also { l ->
                unrepeatable?.let(l::rule)
                if (afterUnfinished) l.rule("the run before it did not finish")
            }
        } else null
        advisors?.start(request)
        val ahead = prepared?.takeIf { it.request == request && repeated == null }?.first?.await()
        discardUnused(ahead)
        ahead?.seen?.let { seen -> following { it.looked(seen) } }
        val told = told(request)
        stopped = false
        usedTools = false
        if (since == null) since = ahead?.mark ?: session.mark()
        asked += told
        val first = ahead?.turn ?: UserTurn(owed.map(::withoutImages), told.map { Part.Text(it) } + observe())
        advisors?.review(0, lastSeen?.app, first.parts.filter { it is Part.Image || (it is Part.Text && it.passing) }, emptyList(), false)
        val outcome = loop(first, ahead?.reply)
        if (outcome is AgentOutcome.Completed) condense(outcome.text)
        if (outcome is AgentOutcome.Completed) learner?.let { learn(request, it, outcome.text) }
        if (halfDone != null && halfDone.stopped == null) {
            if (usedTools || outcome !is AgentOutcome.Completed) drop(request, "the steps were not enough") else justUsed = request
        }
        return outcome
    }

    /** Where the conversation stood before the oldest task that has not been condensed yet; a task that was stopped or failed stays open. */
    private var since: Any? = null
    private val asked = mutableListOf<String>()
    private val did = mutableListOf<String>()

    private fun condense(reply: String) {
        val mark = since ?: return
        val steps = if (did.isEmpty()) "" else "\n(Steps taken: " + did.takeLast(MAX_STEPS_KEPT).joinToString("; ") + ")"
        session.condense(mark, asked.joinToString("\n"), reply.ifBlank { "Done." } + steps)
        // The answers a finished task still owed went with its tool calls.
        owed = emptyList()
        since = null
        asked.clear()
        did.clear()
    }

    private fun brief(call: ToolCall): String {
        val what = STEP_ARGUMENTS.firstNotNullOfOrNull { call.input[it] as? String }?.replace(Regex("\\s+"), " ")?.take(MAX_STEP_TEXT)
        return if (what == null) call.name else "${call.name} \"$what\""
    }

    private suspend fun learn(request: String, learner: ShortcutLearner, reply: String) {
        val run = following { it.finish(reply) }
        if (run == null) {
            onEvent(AgentEvent.ShortcutNote("not saved: ${learner.reason}"))
            return
        }
        shortcuts?.save(run)
        justUsed = request
        onEvent(AgentEvent.ShortcutNote("saved ${run.steps.size} steps"))
    }

    /** Learning must never get in the way of the task: if it fails, only the shortcut is lost. */
    private suspend fun <T> following(block: suspend (ShortcutLearner) -> T): T? {
        val learner = learner ?: return null
        return try {
            block(learner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            learner.rule("it could not be followed (${e.javaClass.simpleName})")
            null
        }
    }

    private fun tellModel(note: String) {
        unheard += note
        if (unheard.size > MAX_UNHEARD) unheard.removeAt(0)
    }

    private fun drop(request: String, why: String) {
        if (shortcuts?.forget(request) == true) onEvent(AgentEvent.ShortcutNote("dropped: $why"))
    }

    private class Repeat(val done: List<String>, val stopped: String?)

    /**
     * Repeats [run] for as long as everything fits. A run that does not fit from its first step is
     * kept, since it may only have been asked for from another screen; one that goes wrong after it
     * has started, or that the user stops or talks over, is dropped.
     */
    private suspend fun repeat(request: String, run: SavedRun, match: ScreenMatch): Repeat {
        val started = clock()
        val done = ArrayList<String>()
        executor.checking = false
        val stopped = try {
            repeatSteps(run, match, done)
        } catch (e: CancellationException) {
            drop(request, "it was stopped")
            if (done.isNotEmpty()) tellModel(handOver(request, Repeat(done, "the user stopped it")))
            throw e
        } catch (e: Exception) {
            "the screen could not be read (${e.javaClass.simpleName})"
        } finally {
            executor.checking = true
        }
        onEvent(AgentEvent.Repeated(done.size, clock() - started, stopped))
        if (stopped != null && done.isNotEmpty()) drop(request, stopped)
        return Repeat(done, stopped)
    }

    /** Null when every step worked and the run ended where it ended before, else why it stopped. */
    private suspend fun repeatSteps(run: SavedRun, match: ScreenMatch, done: MutableList<String>): String? {
        for ((index, step) in run.steps.withIndex()) {
            if (index > 0) device.awaitIdle(BETWEEN_TOOLS_QUIET_MS, BETWEEN_TOOLS_MAX_MS)
            val patch = (step.expected as? Expected.Screen)?.patch
            mapper = patch?.let { CoordinateMapper(it.image, device.displaySize()) }
            val action = (ToolInputParser(imageSize()).parse(step.call) as? ParseResult.Ok)?.action ?: return "a saved step does not read back"
            awaitTurn(match, step.expected, action, patient = index > 0)?.let { return it }
            onEvent(AgentEvent.ToolStarted(step.call))
            // Listed before it runs, so that a step cut short by "stop" is not left out.
            done += "${step.call.name} ${step.call.input}: started"
            val outcome = executeOne(step.call)
            onEvent(AgentEvent.ToolFinished(step.call, outcome))
            done[done.lastIndex] = "${step.call.name} ${step.call.input}: ${outcome.message}"
            // A settings page that was already open reports an error as well; what comes next tells.
            val checkedNext = action is AgentAction.OpenSettings && (index < run.steps.lastIndex || run.end != null)
            if (outcome.isError && !checkedNext) return outcome.message
        }
        device.awaitIdle(config.quietMs, config.settleMs)
        return run.end?.let { awaitTurn(match, it, null, patient = true) } ?: SPOKE.takeIf { injected.isNotEmpty() }
    }

    /** Waits until nobody is talking, the task is not paused and the screen is the expected one, all at the same moment. */
    private suspend fun awaitTurn(match: ScreenMatch, expected: Expected, action: AgentAction?, patient: Boolean): String? {
        while (true) {
            hold()
            if (injected.isNotEmpty()) return SPOKE
            val difference = match.mismatch(expected, action, patient)
            if (paused.value || holdsForSpeech()) continue
            return if (injected.isNotEmpty()) SPOKE else difference
        }
    }

    /** Tells the model what has already happened, so that nothing is sent, added or switched twice. */
    private fun handOver(request: String, repeat: Repeat): String =
        "For the request \"$request\", JetStream repeated these steps without you, because they worked for it last time:\n" +
            repeat.done.joinToString("\n") { "- $it" } +
            (repeat.stopped?.let { "\nThen it stopped: $it." } ?: "\nEvery screen on the way was the same as last time. Check whether the request is now done.") +
            " These steps have already taken effect. Do not do one again that sent, " +
            "added or changed something. Look at the screen and finish the request from here, unless the user has asked for something else since."

    private fun holdsForSpeech() = speaking.value && config.speechHoldMs > 0 && !heldOut

    /** Waits out a pause, and gives a user who has started talking a moment to finish the sentence. */
    private suspend fun hold() {
        while (true) {
            paused.first { !it }
            if (!holdsForSpeech()) return
            onEvent(AgentEvent.HeldForSpeech)
            if (withTimeoutOrNull(config.speechHoldMs) { speaking.first { !it } } == null) heldOut = true
            if (!paused.value) return
        }
    }

    /** A request that hangs would otherwise hold the task with nothing on screen to say so. */
    private suspend fun sendTimed(turn: UserTurn, onText: (String) -> Unit): ModelTurn =
        withTimeoutOrNull(config.replyTimeoutMs) { session.send(turn, onText) }
            ?: throw ModelException(ModelErrorKind.TIMEOUT, "The model did not answer for ${config.replyTimeoutMs / 1000} seconds, so I stopped. Try again.")

    /** Null when the user finished saying something while the reply was on its way. */
    private suspend fun sendUnlessInterrupted(turn: UserTurn): ModelTurn? = coroutineScope {
        val before = arrivals.value
        val request = async { sendTimed(turn) { onEvent(AgentEvent.AssistantText(it)) } }
        val watcher = launch {
            arrivals.first { it != before }
            request.cancel()
        }
        try {
            request.await()
        } catch (e: CancellationException) {
            ensureActive()
            null
        } finally {
            watcher.cancel()
        }
    }

    /** Drops whatever was sent ahead for another request, or for this one when it turned out not to be needed. */
    private fun discardUnused(used: Ahead?) {
        if (used != null) prepared = null else discardPrepared()
    }

    /** [ahead] is the reply to [first] when it was already sent by [prepare]. */
    private suspend fun loop(first: UserTurn, ahead: ModelTurn? = null): AgentOutcome {
        var turn = first
        var early = ahead
        var steps = 0
        var drawingSteps = 0
        var round = 0
        var retriedSlow = false
        var retriedServer = false
        var resend = false
        while (true) {
            owed = turn.toolResults
            val reply = early ?: run {
                hold()
                val corrections = drainInjected()
                val retained = if (corrections.isEmpty()) turn.parts else turn.parts.filterNot {
                    it is Part.Text && it.text.startsWith(ParallelAdvisors.PREFIX)
                }
                turn = turn.copy(parts = retained + corrections)
                advisors?.takeReady(lastSeen?.app, steps)?.takeIf { it.isNotEmpty() }?.let {
                    turn = turn.copy(parts = turn.parts + it)
                }
                onEvent(AgentEvent.Thinking(steps + 1))
                try {
                    sendUnlessInterrupted(turn)
                } catch (e: ModelException) {
                    when {
                        e.kind == ModelErrorKind.TIMEOUT && !retriedSlow -> {
                            retriedSlow = true
                            onEvent(AgentEvent.SlowReply)
                        }
                        e.kind == ModelErrorKind.SERVER && !retriedServer -> retriedServer = true
                        else -> return AgentOutcome.Failed(e.userMessage)
                    }
                    resend = true
                    null
                }
            }
            early = null
            if (reply == null) {
                if (resend) resend = false else onEvent(AgentEvent.ReplyDiscarded)
                continue
            }
            if (!reply.usage.isEmpty) onEvent(AgentEvent.Used(reply.usage))
            round++
            val fed = observeMs
            observeMs = 0
            fun timed(actMs: Long, settleMs: Long) = onEvent(
                AgentEvent.StepTimed(
                    StepTiming(round, fed, reply.timing.firstByteMs, reply.timing.totalMs, actMs, settleMs, reply.toolCalls.map { it.name }, reply.usage)
                )
            )
            when (reply.stop) {
                StopKind.REFUSAL -> return AgentOutcome.Refused(
                    "Claude declined this request" + (reply.stopDetail?.let { " ($it)." } ?: ".")
                )
                StopKind.MAX_TOKENS -> return AgentOutcome.Failed("The reply was cut off before it finished. Try again.")
                else -> {
                    owed = emptyList()
                    unheard.clear()
                }
            }

            if (reply.toolCalls.isEmpty()) {
                timed(0, 0)
                val redirect = drainInjected()
                if (redirect.isEmpty()) return AgentOutcome.Completed(reply.text)
                turn = UserTurn(parts = redirect + observe())
                continue
            }

            steps++
            usedTools = true
            val actStart = clock()
            val results = executeAll(reply.toolCalls)
            // From here until the next request is accepted, a stop must still leave these answered.
            owed = results
            val actMs = clock() - actStart
            if (reply.toolCalls.all { it.name in STROKES || it.name == ToolCatalog.UPDATE_PLAN } && reply.toolCalls.any { it.name in STROKES }) {
                drawingSteps++
            }
            // A picture takes many strokes, so turns that only draw get up to as many steps again.
            if (steps >= config.stepCap + minOf(drawingSteps, config.stepCap)) {
                timed(actMs, 0)
                return AgentOutcome.StepLimit(steps)
            }
            // Something said meanwhile is still waiting to be dealt with, so this is not the end.
            if (injected.isEmpty()) finished(reply.toolCalls, results)?.let {
                timed(actMs, 0)
                learner?.confirmed = true
                return AgentOutcome.Completed(it)
            }
            device.awaitIdle(config.quietMs, config.settleMs)
            timed(actMs, clock() - actStart - actMs)
            val observation = observe()
            if (injected.isEmpty()) {
                advisors?.review(
                    steps, lastSeen?.app, observation,
                    did.takeLast(8) + results.filter { it.isError }.flatMap { result ->
                        result.parts.filterIsInstance<Part.Text>().map { it.text.take(300) }
                    },
                    results.any { it.isError } || tapsInVain > 0 ||
                        did.takeLast(5).count { it == ToolCatalog.WAIT } >= 2,
                )
            }
            val last = results.last()
            turn = UserTurn(
                toolResults = results.dropLast(1) + last.copy(parts = last.parts + observation),
                parts = drainInjected(),
            )
        }
    }

    /** The closing message when a turn ended with finish and everything before it confirmed its own success. */
    private fun finished(calls: List<ToolCall>, results: List<ToolResult>): String? {
        if (calls.lastOrNull()?.name != ToolCatalog.FINISH || results.size != calls.size || injected.isNotEmpty()) return null
        if (results.any { it.isError } || !confirmsItself(calls.dropLast(1))) return null
        return (calls.last().input["message"] as? String)?.takeIf { it.isNotBlank() }
    }

    private suspend fun executeAll(calls: List<ToolCall>): List<ToolResult> {
        val results = ArrayList<ToolResult>(calls.size)
        try {
            for ((index, call) in calls.withIndex()) {
                if (index > 0) device.awaitIdle(BETWEEN_TOOLS_QUIET_MS, BETWEEN_TOOLS_MAX_MS)
                hold()
                val skip = when {
                    urgent -> SKIPPED_FOR_SPEECH
                    // The later actions were chosen for a screen the failed one never produced.
                    results.any { it.isError } && call.name !in RUN_AFTER_FAILURE -> SKIPPED_AFTER_FAILURE
                    else -> null
                }
                if (skip != null) {
                    results += calls.drop(index).map {
                        onEvent(AgentEvent.ToolSkipped(it))
                        ToolResult(it.id, listOf(Part.Text(skip)), isError = true)
                    }
                    break
                }
                onEvent(AgentEvent.ToolStarted(call))
                val outcome = if (call.name == ToolCatalog.FINISH && !mayFinish(calls, results)) NOT_FINISHED else executeOne(call)
                onEvent(AgentEvent.ToolFinished(call, outcome))
                results += ToolResult(call.id, listOf(Part.Text(outcome.message)), outcome.isError)
                if (!outcome.isError && call.name != ToolCatalog.FINISH) did += brief(call)
            }
        } catch (e: CancellationException) {
            owed = results + calls.drop(results.size).map {
                ToolResult(it.id, listOf(Part.Text("Stopped by the user before this finished.")), isError = true)
            }
            throw e
        }
        return results
    }

    private fun mayFinish(calls: List<ToolCall>, soFar: List<ToolResult>): Boolean =
        calls.last().name == ToolCatalog.FINISH && soFar.size == calls.size - 1 && soFar.none { it.isError } &&
            confirmsItself(calls.dropLast(1))

    /** A turn that did nothing but tick its own checklist has confirmed nothing. */
    private fun confirmsItself(calls: List<ToolCall>): Boolean =
        calls.all { it.name in SELF_CONFIRMING } && calls.any { it.name != ToolCatalog.UPDATE_PLAN }

    private suspend fun imageSize() = mapper?.image ?: ScreenshotSizer.targetSize(device.displaySize(), config.screenshotLongEdge)

    private suspend fun executeOne(call: ToolCall): ToolOutcome =
        when (val parsed = ToolInputParser(imageSize()).parse(call)) {
            is ParseResult.Invalid -> ToolOutcome("Invalid input: ${parsed.reason}", isError = true)
            is ParseResult.Ok -> {
                val action = parsed.action
                val aimed = learner?.aimedWith
                watched.startAction(readScreen = learner?.needsScreen(action) == true)
                val outcome = try {
                    executor.execute(action, mapper).also {
                        if (action is AgentAction.UpdatePlan) onEvent(AgentEvent.PlanUpdated(action.items))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ToolOutcome("The action failed: ${e.message ?: e.javaClass.simpleName}", isError = true)
                }
                if (action !is AgentAction.UpdatePlan && action !is AgentAction.TakeScreenshot) freshShot = null
                outcome.unrepeatable?.let { learner?.rule(it) }
                following { it.acted(call, action, outcome, watched, aimed) }
                if (!outcome.isError && (action is AgentAction.Tap || action is AgentAction.DoubleTap || action is AgentAction.LongPress)) touchedByPosition = true
                outcome
            }
        }

    /** One screenshot plus the element list, or a notice when a protected app is in front. */
    private suspend fun observe(): List<Part> {
        val start = clock()
        return look().also { observeMs += clock() - start }
    }

    private suspend fun look(): List<Part> {
        val pkg = device.currentPackage()
        if (policy.isBlocked(pkg)) {
            mapper = null
            learner?.rule("a protected app was in front")
            return listOf(
                Part.Text(
                    "Screen not captured: the protected app $pkg is in the foreground. JetStream does not " +
                        "look at or act inside it. Press home to leave, or tell the user this part is theirs."
                )
            )
        }
        val display = device.displaySize()
        val shot = try {
            device.screenshot(ScreenshotSizer.targetSize(display, config.screenshotLongEdge), config.jpegQuality)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            learner?.rule("a screenshot failed")
            return listOf(Part.Text("The screenshot failed (${e.message ?: e.javaClass.simpleName}). Call screenshot to try again."))
        }
        val current = CoordinateMapper(shot.imageSize, shot.displaySize)
        mapper = current
        val header = "Screenshot ${shot.imageSize.width}x${shot.imageSize.height} px" +
            (pkg?.let { ", foreground app $it" } ?: "") + ". Element centres are in screenshot pixels."
        val elements = device.uiTree()
        onEvent(AgentEvent.Observed(shot.imageSize, shot.displaySize, elements.size, pkg))
        val seen = Seen(pkg, elements, shot)
        freshShot = shot
        val inVain = touchedByPosition && lastSeen?.let { sameScreen(it, seen) } == true
        touchedByPosition = false
        tapsInVain = if (inVain) tapsInVain + 1 else 0
        lastSeen = seen
        following { it.looked(seen) }
        return listOf(
            Part.Image(shot.jpeg),
            Part.Text(header + "\n" + ElementFormatter.format(elements, current, config.maxElements), passing = true),
        ) + listOfNotNull(tapsInVain.takeIf { it > 0 }?.let { Part.Text(inVainNote(it)) })
    }

    /** Android lets an app mark a view as sensitive, such as Google's account menu: it is hidden from JetStream and ignores its taps. */
    private fun inVainNote(times: Int) = (if (times == 1) "The last tap changed nothing on the screen." else "The last $times taps changed nothing on the screen.") +
        " Do not tap the same place again. Some screens, such as account menus and sign-in pages, refuse taps from assistants and hide their items" +
        " from the element list: if what you see in the screenshot is missing from the list, reach it another way or call ask_user_to_tap, then go on." +
        " Otherwise tap the item by its text or reach it another way."

    private fun sameScreen(before: Seen, after: Seen): Boolean =
        before.app == after.app && ScreenFinder.signature(before.elements) == ScreenFinder.signature(after.elements) &&
            abs(before.shot.jpeg.size - after.shot.jpeg.size) <= before.shot.jpeg.size / SAME_PICTURE_WITHIN

    private fun drainInjected(): List<Part> = buildList {
        urgent = false
        while (true) {
            val said = injected.poll() ?: break
            learner?.rule("the user said more while it ran")
            asked += said.text
            advisors?.revise(said.text)
            add(Part.Text((if (said.spoken) SPOKEN_PREFIX else TYPED_PREFIX) + said.text))
        }
    }

    private fun withoutImages(result: ToolResult) = result.copy(parts = result.parts.filterIsInstance<Part.Text>())

    companion object {
        private const val BETWEEN_TOOLS_QUIET_MS = 120L

        /** A screenshot whose size moved by less than this fraction shows the same screen, give or take the clock. */
        private const val SAME_PICTURE_WITHIN = 300
        private const val BETWEEN_TOOLS_MAX_MS = 400L
        private val SELF_CONFIRMING = setOf(
            ToolCatalog.OPEN_APP, ToolCatalog.OPEN_SETTINGS, ToolCatalog.SET_TOGGLE, ToolCatalog.SET_TIMER,
            ToolCatalog.SET_ALARM, ToolCatalog.PRESS_KEY, ToolCatalog.SET_SYSTEM, ToolCatalog.MEDIA_KEY, ToolCatalog.SET_CLIPBOARD,
            ToolCatalog.WAIT, ToolCatalog.UPDATE_PLAN,
        )
        private val STROKES = setOf(ToolCatalog.MULTI_TOUCH, ToolCatalog.DRAG, ToolCatalog.DRAW_LOGO_PART)
        private const val MAX_UNHEARD = 5
        private const val SPOKE = "the user spoke"
        const val REPEATED = "Done, the same way as last time."
        private val RUN_AFTER_FAILURE = setOf(ToolCatalog.UPDATE_PLAN, ToolCatalog.FINISH)
        const val SKIPPED_AFTER_FAILURE =
            "Not run: an earlier action in this turn failed, so the screen is not the one this was chosen for. Look, then decide again."
        private val NOT_FINISHED = ToolOutcome(
            "Not finished. finish only ends a turn whose other actions all succeeded and confirm their own result. " +
                "Look at the screen: if the request is fully done, say so in a sentence without calling a tool; if not, carry on."
        )
        private const val TYPED_PREFIX = "The user says: "
        const val SPOKEN_PREFIX = "The user said aloud while you were working: "

        /** Without this a model picks its unfinished plan up again when the next request comes in. */
        private const val MAX_STEPS_KEPT = 30
        private const val MAX_STEP_TEXT = 60
        private val STEP_ARGUMENTS = listOf("text", "label", "name", "page", "setting", "url", "title", "question", "key", "direction")

        const val STOPPED_NOTE = "The user stopped the task before this one. Whatever was left of it and of its plan is cancelled: " +
            "do not go on with it unless the user now asks for that. Do only what the user asks next."
        const val SKIPPED_FOR_SPEECH =
            "Not run: the user spoke before this action started. Read what they said, look at the screen, then decide again."
    }
}
