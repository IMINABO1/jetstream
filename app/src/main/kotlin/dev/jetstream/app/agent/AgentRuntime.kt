package dev.jetstream.app.agent

import android.os.SystemClock
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import dev.jetstream.app.BuildConfig
import dev.jetstream.app.overlay.OverlayScene
import dev.jetstream.app.overlay.motion.Signals
import dev.jetstream.app.service.JetStreamAccessibilityService
import dev.jetstream.app.settings.AppSettings
import dev.jetstream.app.settings.Engine
import dev.jetstream.app.settings.SettingsStore
import dev.jetstream.app.settings.VoiceEngine
import dev.jetstream.app.voice.LiveVoice
import dev.jetstream.app.voice.OpenAiEars
import dev.jetstream.app.voice.VoiceIdentity
import dev.jetstream.app.voice.VoiceInput
import dev.jetstream.app.voice.VoiceOutput
import dev.jetstream.core.agent.AgentEvent
import dev.jetstream.core.agent.AgentLoop
import dev.jetstream.core.agent.AgentOutcome
import dev.jetstream.core.agent.PlanItem
import dev.jetstream.core.agent.PlanStatus
import dev.jetstream.core.agent.ModelSession
import dev.jetstream.core.agent.Pricing
import dev.jetstream.core.agent.LocalCommands
import dev.jetstream.core.agent.Shortcuts
import dev.jetstream.core.agent.StepTiming
import dev.jetstream.core.agent.Usage
import dev.jetstream.core.agent.ModelSessions
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.openai.OpenAiModelSession
import dev.jetstream.core.agent.Triage
import dev.jetstream.core.attention.Attention
import dev.jetstream.core.attention.BargeIn
import dev.jetstream.core.attention.OfferReply
import dev.jetstream.core.attention.Hearing
import dev.jetstream.core.attention.Moment
import dev.jetstream.core.attention.Utterance
import dev.jetstream.core.triage.JudgeChoice
import dev.jetstream.core.triage.Judges
import dev.jetstream.app.settings.SpeechSorting
import dev.jetstream.core.claude.ClaudeModelSession
import dev.jetstream.core.demo.DemoModelSession
import dev.jetstream.core.demo.PlanDemoSession
import dev.jetstream.core.device.DeviceController
import dev.jetstream.core.safety.RiskyTarget
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import dev.jetstream.core.voice.PhraseEnd
import dev.jetstream.core.voice.SpeechHints
import dev.jetstream.core.voice.ListeningWatch
import dev.jetstream.core.voice.VoiceMatch
import dev.jetstream.app.bridge.BridgeServer
import dev.jetstream.core.bridge.PcBridge
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/** [PLAN] is three settings with a spoken correction midway; [SEARCH] is the shorter tour of Settings search. */
enum class DemoScenario { PLAN, SEARCH }

enum class Phase { IDLE, LISTENING, THINKING, ACTING, ASKING }

enum class Speaker { USER, ASSISTANT, SYSTEM }

/** [essential] lines are shown even when text is hidden: questions, confirmations and errors. */
data class Line(val speaker: Speaker, val text: String, val essential: Boolean = false)

data class RuntimeState(
    val phase: Phase = Phase.IDLE,
    val status: String = "",
    val transcript: List<Line> = emptyList(),
    /** Set while a risky action is waiting for Allow or Deny. */
    val confirming: String? = null,
    /** The checklist the model is keeping for the task in hand. */
    val plan: List<PlanItem> = emptyList(),
    /** True while the microphone is open during a task. */
    val hearing: Boolean = false,
    val paused: Boolean = false,
    /** False hides what was heard, the replies and the checklist; questions, confirmations and errors still show. */
    val showText: Boolean = false,
    /** The last error, kept on the pill until the next task starts. */
    val alert: String? = null,
    /** A reply to a request that needed no action. With speech off the pill is the only place it can go. */
    val answer: String? = null,
    /** True from the moment the recognizer hears a voice until the sentence is taken. */
    val voiced: Boolean = false,
    /** True while an agent on a PC is acting through the bridge. */
    val remote: Boolean = false,
    /** True once the recognizer has said the microphone is open, so "Listening" is never shown on its word alone. */
    val micLive: Boolean = false,
    /** Something heard that may have been meant for JetStream, shown until the user taps to accept or it goes away. */
    val offer: String? = null,
) {
    val busy: Boolean get() = phase == Phase.THINKING || phase == Phase.ACTING || phase == Phase.ASKING

    /** What the overlay shows: the state it is in, the words on it, the checklist and any offer. */
    fun scene() = OverlayScene(
        Signals(
            busy = busy,
            asking = phase == Phase.ASKING && confirming == null,
            confirming = confirming != null,
            paused = paused,
            listening = phase == Phase.LISTENING || hearing,
            voiced = voiced,
            offer = offer != null,
        ),
        label = pillText,
        steps = if (showText) plan else emptyList(),
        offer = offer,
    )

    /** What the pill says. With text hidden it names the state and nothing that was said. */
    val pillText: String
        get() = when {
            phase == Phase.ASKING || (showText && (busy || answer == null)) -> status
            alert != null -> alert
            paused -> "Paused"
            remote -> "PC in control"
            busy -> "Working"
            voiced -> "Hearing you"
            answer != null -> answer
            phase == Phase.LISTENING && !micLive -> "Starting mic"
            phase == Phase.LISTENING || hearing -> "Listening"
            else -> ""
        }

}

/**
 * Glue between the UI, voice, the accessibility service and the core agent loop. Everything here
 * runs on the main thread; the core does its own dispatching for network and device work.
 */
class AgentRuntime(
    private val context: Context,
    private val settings: SettingsStore,
    private val shortcuts: Shortcuts,
    private val voice: VoiceIdentity,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ears = OpenAiEars({ settings.apiKey(Provider.OPENAI) }, { speechHints }) { settings.settings.value.speechSettleMs.toLong() }
    private val voiceIn = VoiceInput(
        context, { settings.settings.value.onDeviceSpeech }, { settings.settings.value.speechLanguage }, { speechHints },
        { settings.settings.value.speechSettleMs.toLong() },
        cloud = { ears.takeIf { settings.settings.value.openAiSpeech } },
        onCloudFailed = { showAnswer(CLOUD_SPEECH_FAILED, STATUS_SHOWN_MS) },
    )

    /** Plays recorded speech to the OpenAI recognizer in place of the microphone. For tests. */
    fun hearRecording(pcm: ShortArray) = ears.inject(pcm)

    /** Read when a listening session starts, so it is refreshed before each one and never on the main thread's time. */
    @Volatile
    private var speechHints: List<String> = emptyList()

    private suspend fun refreshSpeechHints() {
        val device = JetStreamAccessibilityService.connected.value ?: return
        speechHints = runCatching {
            appLabels = device.launchableApps().mapTo(mutableSetOf()) { it.label }
            SpeechHints.of(
                appLabels.toList(),
                device.uiTree().filterNot { it.password || it.editable }.map { it.text },
                state.value.transcript.filter { it.speaker == Speaker.USER }.takeLast(RECENT_FOR_HINTS).map { it.text },
            )
        }.getOrDefault(speechHints)
    }

    suspend fun speechLanguages() = voiceIn.languages()

    fun downloadSpeechLanguage(tag: String) = voiceIn.download(tag)
    private val speaker = lazy { VoiceOutput(context) }
    private val voiceOut by speaker

    private val mutableState = MutableStateFlow(RuntimeState())
    val state: StateFlow<RuntimeState> get() = mutableState

    private var loop: AgentLoop? = null
    private var loopSettings: AppSettings? = null
    private var task: Job? = null
    private var listening: Job? = null
    private var question: CompletableDeferred<String?>? = null
    private var confirmation: CompletableDeferred<Boolean>? = null
    private var taskUsage = Usage()
    private val taskSteps = ArrayList<StepTiming>()

    /** Listening sessions in a row that were refused or hung. */
    private var troubles = 0
    private var taskRepeated: AgentEvent.Repeated? = null
    private var taskStartedAt = 0L
    private var toolStartedAt = 0L
    private var heardAt = 0L
    private var voiceArmed = false
    @Volatile
    private var streamingLine = false
    private var loopDevice: DeviceController? = null
    private var running: AgentLoop? = null
    private var duplex: Job? = null
    private val speakingAloud = MutableStateFlow(false)
    private var demoVoicePending = false
    private var request = ""

    /** True while a scripted demo or the self-test runs: those send nothing to any model. */
    private var scripted = false
    private val attention = Attention(
        ::sorter, { JetStreamAccessibilityService.connected.value?.launchableApps().orEmpty().map { it.label } }, judging = ::sendAhead,
        // Apps are told to the judge separately, and the wake phrase is no name of a person.
        names = { speechHints.filter { hint -> hint !in appLabels && !hint.contains("JetStream") } },
    )

    @Volatile
    private var appLabels: Set<String> = emptySet()

    /** Counts questions and confirmations, so that an answer can be told to belong to this one. */
    private var asks = 0
    private var asked = ""

    /** The status that the words being spoken replaced, and what replaced it. */
    private var speechStatus: Pair<String, String>? = null

    /** When the sentence being spoken began, as far as the recognizer tells. */
    private var speakingSince: Long? = null
    private var offerShown: Job? = null

    /** How many replies are being spoken: one can cut off another, and the microphone must wait for the last. */
    private var speeches = 0
    private var live: LiveVoice? = null

    init {
        voiceIn.onLevel = { db -> JetStreamAccessibilityService.connected.value?.overlay?.level(db) }
        scope.launch {
            state.collect { s ->
                JetStreamAccessibilityService.connected.value?.overlay?.render(s.scene())
            }
        }
        scope.launch {
            state.map { it.phase == Phase.LISTENING || it.hearing || it.micLive }.distinctUntilChanged().collectLatest { listening ->
                // Between two sessions the recognizer is shut for a moment; that is not the end of listening.
                if (!listening) {
                    delay(EAR_SHUTS_AFTER_MS)
                    voice.close()
                }
            }
        }
        scope.launch { settings.settings.collect { current -> mutableState.update { it.copy(showText = current.showText) } } }
    }

    /** A typed message: an answer to a pending question, a redirect, or a new task. What is heard goes through [hear]. */
    fun submit(text: String) {
        val message = text.trim()
        if (message.isEmpty()) return
        dismissOffer()
        if (task?.isActive != true) unsureHearing = false
        append(Speaker.USER, message)
        confirmation?.let {
            it.complete(message.lowercase().trim(' ', '.', '!') in YES_WORDS)
            return
        }
        question?.let {
            it.complete(message)
            return
        }
        if (task?.isActive == true) {
            running?.let {
                it.inject(message)
                // Typed or tapped, it is meant for the task, which cannot act on it while paused.
                if (it.isPaused) it.resume()
            }
            setStatus("Got it")
            return
        }
        begin(message)
    }

    private fun begin(message: String, spoken: Boolean = false) {
        // The task opens the microphone its own way, and the end of it opens this again.
        listening?.cancel()
        val device = JetStreamAccessibilityService.connected.value
        if (device == null) {
            fail("Turn on the JetStream accessibility service first.")
            return
        }
        val current = settings.settings.value
        if (current.engine == Engine.DEMO) {
            demoVoicePending = true
            start(demoLoop(device, current, PlanDemoSession()), message, scripted = true)
            return
        }
        if (current.instantCommands && LocalCommands.parse(message) != null) startLocal(device, current, message)
        else {
            // GPT-Live says its own "on it" as it hands the request over.
            if (spoken && current.acknowledge && live == null) scope.launch { say(ACKNOWLEDGEMENT) }
            startModel(device, current, message)
        }
    }

    /** Sorts what is heard, with a judge from the keys that are saved; null when sorting is off or nothing may be sent. */
    private fun sorter(): Triage? {
        val current = settings.settings.value
        if (current.speechSorting == SpeechSorting.OFF || current.engine == Engine.DEMO || (scripted && task?.isActive == true)) return null
        val choices = listOfNotNull(
            JudgeChoice.JEV.takeIf { current.speechSorting == SpeechSorting.JEV },
            JudgeChoice.LUNA.takeIf { current.provider == Provider.OPENAI },
            JudgeChoice.HAIKU,
            JudgeChoice.LUNA,
        )
        val selectedJudge = if (current.speechSorting == SpeechSorting.JEV && settings.apiKey(Provider.OPENROUTER) != null) null else settings.apiKey(current.provider)?.let { key ->
            when (current.provider) {
                Provider.GEMINI -> dev.jetstream.core.gemini.GeminiJudge.create(key, current.activeModel)
                Provider.SMARTSTUDY -> dev.jetstream.core.triage.SmartStudyJudge.create(key, current.activeModel, current.agentConfig().smartStudyEndpoint)
                else -> null
            }
        }
        val judge = selectedJudge ?: choices.firstNotNullOfOrNull { choice -> settings.apiKey(choice.provider)?.let { Judges.create(choice, it) } }
        val repair = settings.apiKey(Provider.OPENAI)?.takeIf { current.repairSpeech }?.let { Judges.repair(JudgeChoice.LUNA, it) }
        return Triage(judge, repair = repair)
    }

    private fun startModel(device: DeviceController, current: AppSettings, message: String) {
        val key = settings.apiKey()
        if (key == null) {
            fail("Add your ${current.provider.label} API key in JetStream first.")
            return
        }
        start(loopFor(device, current, key), message)
    }

    private fun loopFor(device: DeviceController, current: AppSettings, key: String): AgentLoop =
        loop?.takeIf { loopSettings == current && loopDevice === device && !it.spoiled }
            ?: newLoop(device, ModelSessions.create(key, current.agentConfig()), current)

    /**
     * While the judge decides whether an idle sentence was a request, the model is already asked what to do about it,
     * so a real request loses no time to the judge. Nothing is done on the screen until the judge says yes; a no
     * throws the reply away.
     */
    private fun sendAhead(said: String) {
        val current = settings.settings.value
        val device = JetStreamAccessibilityService.connected.value ?: return
        if (!current.startWhileJudging || current.engine != Engine.CLAUDE || live != null || task?.isActive == true) return
        // "Open" something that is no installed app comes here too, and ends up with the model.
        val command = LocalCommands.parse(said)
        if (current.instantCommands && command != null && command !is LocalCommands.Command.Open) return
        val key = settings.apiKey() ?: return
        loopFor(device, current, key).prepare(said, scope)
    }

    /** Tries the request on the device alone, and hands it to the model if that does not work out. */
    private fun startLocal(device: DeviceController, current: AppSettings, message: String) {
        request = message
        scripted = false
        task = scope.launch {
            val started = SystemClock.elapsedRealtime()
            mutableState.update { it.copy(phase = Phase.ACTING, status = "On it", plan = emptyList(), paused = false) }
            val done = try {
                LocalCommands(device, current.safetyPolicy(), current.riskGate { unsureHearing }, ::confirm).run(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "local command failed", e)
                null
            }
            if (done == null) {
                Log.i(TAG, "local command did not apply; asking the model")
                startModel(device, current, message)
                return@launch
            }
            val took = SystemClock.elapsedRealtime() - started
            Log.i(TAG, "task ended: Completed")
            Log.i(TAG, "timing: task total=$took requests=0 actions=1 model=0 screen=0 act=$took settle=0 other=0")
            attention.finished(message, done)
            append(Speaker.ASSISTANT, done)
            append(Speaker.SYSTEM, String.format(Locale.US, "Took %.1f s on the device, with no model request.", took / 1000.0))
            mutableState.update { it.copy(phase = Phase.IDLE, status = done) }
            scope.launch { say(done) }
        }.also { it.invokeOnCompletion { resumeListening() } }
    }

    /**
     * Runs a scripted demo whatever engine is selected. Returns false when it could not start.
     * With [simulateVoice] the plan demo interrupts itself once through the speech path, since a
     * demo cannot count on someone talking at the right moment.
     */
    fun runDemo(scenario: DemoScenario = DemoScenario.PLAN, simulateVoice: Boolean = true): Boolean {
        val device = JetStreamAccessibilityService.connected.value
        if (device == null) {
            fail("Turn on the JetStream accessibility service first.")
            return false
        }
        if (task?.isActive == true) return false
        val (session, request) = when (scenario) {
            DemoScenario.PLAN -> PlanDemoSession() to PlanDemoSession.REQUEST
            DemoScenario.SEARCH -> DemoModelSession() to DemoModelSession.REQUEST
        }
        demoVoicePending = scenario == DemoScenario.PLAN && simulateVoice
        append(Speaker.USER, request)
        start(demoLoop(device, settings.settings.value, session), request, scripted = true)
        return true
    }

    private fun demoLoop(device: DeviceController, current: AppSettings, session: ModelSession) =
        AgentLoop(device, session, current.agentConfig(), current.safetyPolicy(), ::askUser, current.riskGate { unsureHearing }, ::confirm, onEvent = ::handle)

    /** Runs fixed model turns through the real loop and device. Used by the debug self-test. */
    fun runScripted(session: ModelSession, request: String, onEvent: (AgentEvent) -> Unit, onDone: (AgentOutcome?) -> Unit) {
        val device = JetStreamAccessibilityService.connected.value
        if (device == null || task?.isActive == true) {
            onDone(null)
            return
        }
        val current = settings.settings.value
        val agent = AgentLoop(device, session, current.agentConfig(), current.safetyPolicy(), ::askUser, current.riskGate { unsureHearing }, ::confirm) {
            onEvent(it)
            handle(it)
        }
        append(Speaker.USER, request)
        start(agent, request, scripted = true, onDone)
    }

    /** The recognizer heard the start of speech. Real recognition and the debug hook both come through here. */
    fun speechBegan() {
        speakingSince = SystemClock.elapsedRealtime()
        attention.speechBegan()
        if (task?.isActive != true) return
        running?.userSpeaking(true)
        showSpeech("Listening…")
    }

    fun speechPartial(text: String) {
        // Not every recognizer reports the start of every sentence.
        if (speakingSince == null) speakingSince = SystemClock.elapsedRealtime()
        if (task?.isActive == true) running?.userSpeaking(true)
        // Most of what an open microphone hears is nobody's business, so the words are shown only to someone who asked for text.
        if (text.isNotBlank() && settings.settings.value.showText) showSpeech(text)
        // Words so far, at a pause: a stop among the newest of them need not wait for the sentence to be over.
        if (text.isNotBlank()) quickHeard(text, rose = false)
    }

    /** Remembers what music and talk around a task have been saying, and catches a stop or a correction said over them. */
    private val bargeIn = BargeIn()

    /** The latest seconds of unbroken sound during a task, [rose] when a voice came in over it. The task never waits for this. */
    fun quickHeard(text: String, rose: Boolean) {
        if (task?.isActive != true) return
        val heardAt = SystemClock.elapsedRealtime()
        val words = if (BuildConfig.DEBUG) "\"${text.takeLast(HEARD_SHOWN)}\"" else "${text.split(' ').size} words"
        when (val call = bargeIn.judge(text, rose, waiting = question != null)) {
            BargeIn.Call.Stop -> {
                Log.i(TAG, "barge-in: stop heard in the latest seconds${if (rose) " (a voice rose)" else ""}: $words")
                attention.stopped()
                stop(endVoice = false)
                resumeListening()
            }
            BargeIn.Call.Pause -> {
                // Side talk says "no" too, so this only holds the next step until the sentence is in and sorted.
                Log.i(TAG, "barge-in: protest heard in the latest seconds, holding the next step: $words")
                running?.holdForProtest()
            }
            is BargeIn.Call.Check -> {
                Log.i(TAG, "barge-in: a voice rose over the sound; sorting its words: ${if (BuildConfig.DEBUG) "\"${call.words}\"" else "${call.words.split(' ').size} words"}")
                scope.launch {
                    hear(Utterance(call.words, voice = voice.since(heardAt - QUICK_LOOKBACK_MS), amidSound = true), unsure = true)
                }
            }
            BargeIn.Call.Nothing -> Unit
        }
    }

    /**
     * A finished utterance, or null when the recognizer gave up without one. [vouched] when GPT-Live took it for a request.
     * [match] stands in for the voice check when the words did not come through the microphone.
     */
    fun speechFinal(text: String?, vouched: Boolean = false, match: VoiceMatch? = null, amid: Boolean = false) {
        val said = text?.trim().orEmpty()
        val agent = running
        if (said.isEmpty()) {
            agent?.userSpeaking(false)
            clearSpeech()
            return
        }
        val since = speakingSince ?: SystemClock.elapsedRealtime()
        speakingSince = null
        if (agent == null && match == null && voice.readAloudSince(since)) return
        val first = synchronized(halfLock) { half.also { half = null } }
        first?.wait?.cancel()
        val whole = if (first != null) "${first.said} $said" else said
        val began = first?.since ?: since
        if (!vouched && PhraseEnd.looksCutOff(whole)) {
            // People stop to think mid-request; the rest is given a moment to arrive before the half is taken alone.
            Log.i(TAG, "voice: phrase of ${whole.split(' ').size} words looks cut short; waiting for the rest")
            val wait = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                delay(PhraseEnd.JOIN_WITHIN_MS)
                val mine = synchronized(halfLock) { half?.takeIf { it.said == whole }?.also { half = null } } ?: return@launch
                deliver(mine.said, vouched, match, mine.since, doubtful = true, amid = amid)
            }
            synchronized(halfLock) { half = Half(whole, began, wait) }
            wait.start()
            return
        }
        if (first != null) Log.i(TAG, "voice: joined with the phrase before it")
        deliver(whole, vouched, match, began, doubtful = first != null, amid = amid)
    }

    private class Half(val said: String, val since: Long, val wait: Job)

    private val halfLock = Any()
    private var half: Half? = null

    /** [doubtful] when the words were pieced together or cut short, on top of what the recognizer says about them. */
    private fun deliver(heardText: String, vouched: Boolean, match: VoiceMatch?, since: Long, doubtful: Boolean = false, amid: Boolean = false) {
        val agent = running
        // Words already acted on while the sound went on are not acted on again; a line the song has sung before is not an order.
        val said = bargeIn.unacted(heardText)
        // Checked before lyrics, since a stop said over a song lands in a sentence that is mostly the song's.
        val command = if (task?.isActive == true && amid && said.isNotBlank()) bargeIn.commandIn(said) else null
        if (command == BargeIn.Call.Stop) {
            Log.i(TAG, "barge-in: stop heard in a sentence passed on from the sound")
            attention.stopped()
            stop(endVoice = false)
            resumeListening()
            agent?.userSpeaking(false)
            return
        }
        val lyric = task?.isActive == true && amid && said.isNotBlank() && bargeIn.lyric(said)
        if (said.isBlank() || lyric) {
            Log.i(TAG, "heard: ignored (${if (lyric) "a line heard earlier in the same sound: lyrics" else "already acted on while it was said"})")
            agent?.userSpeaking(false)
            return
        }
        val heard = voiceIn.lastHeard?.takeIf { said.endsWith(it.text.trim()) }
        val unsure = doubtful || heard?.draft == true || (heard?.confidence ?: 1f) < UNSURE_BELOW
        val whose = if (match != null) suspend { match } else voice.since(since)
        scope.launch {
            try {
                val readings = voiceIn.lastHeard?.takeIf { said.endsWith(it.text.trim()) }?.alternatives.orEmpty()
                hear(Utterance(said, vouched, readings, whose, amidSound = amid), unsure)
            } finally {
                // Last, because releasing the hold can run the loop on the spot, and it must find what was said waiting.
                agent?.userSpeaking(false)
            }
        }
    }

    private fun moment(): Moment = when {
        confirmation != null -> Moment.Confirming(asks)
        question != null -> Moment.Asking(asked, asks)
        task?.isActive == true -> Moment.Working(if (mutableState.value.remote) "" else request, mutableState.value.plan, speechStatus?.first ?: mutableState.value.status)
        else -> Moment.Idle
    }

    /** Every sentence heard comes through here: [Attention] decides whether it was meant for JetStream, and this does what it says. */
    private suspend fun hear(utterance: Utterance, unsure: Boolean = false) {
        val said = utterance.text
        if (answeredOffer(said)) return
        val heardAt0 = SystemClock.elapsedRealtime()
        val hearing = attention.hear(utterance, ::moment)
        val decidedMs = SystemClock.elapsedRealtime() - heardAt0
        val repaired = utterance.verdict?.heardAs
        when (hearing) {
            is Hearing.Start -> unsureHearing = unsure || repaired != null || hearing.doubted || utterance.amidSound
            is Hearing.Add, is Hearing.Correct, is Hearing.Answer -> unsureHearing = unsureHearing || unsure || repaired != null || utterance.amidSound
            is Hearing.Offer -> offeredUnsure = unsure || repaired != null
            else -> Unit
        }
        if (unsure) Log.i(TAG, "voice: not sure of these words (cut short, joined, a draft or low confidence)")
        // The whole decision next to the sorter's share of it: the difference is the voice check and whatever else waited.
        val sorted = utterance.verdict?.let { " (${it.kind.name.lowercase()} in ${it.ms} ms of $decidedMs, ${it.source}${if (repaired != null) ", repaired" else ""})" }.orEmpty()
        if (repaired != null && BuildConfig.DEBUG) Log.i(TAG, "heard as: \"$repaired\"")
        routed(hearing.label, utterance, said)
        // What people say near an open microphone does not belong in the log of a build that someone uses.
        val words = if (BuildConfig.DEBUG) "\"$said\"" else "${said.split(' ').size} words"
        Log.i(TAG, "heard: ${hearing.label}$sorted, voice ${utterance.match?.name?.lowercase() ?: "not checked"}: $words")
        if (hearing != Hearing.Status) heardBefore = said
        clearSpeech()
        // Offered words may still be accepted with a tap, and then the reply that is waiting is theirs.
        if (hearing !is Hearing.Start && hearing !is Hearing.Offer) discardAhead()
        val agent = running
        when (hearing) {
            Hearing.Ignore -> Unit
            Hearing.Attend -> {
                showAnswer("Yes?", Attention.AFTER_NAME_MS)
                if (voiceArmed && live == null && listening?.isActive != true && duplex?.isActive != true) listen()
            }
            Hearing.Stop -> {
                stop(endVoice = false)
                resumeListening()
            }
            Hearing.Pause -> agent?.pause()
            Hearing.Resume -> if (agent?.isPaused == true) agent.resume()
            is Hearing.Start -> {
                dismissOffer()
                append(Speaker.USER, hearing.request)
                mutableState.update { it.copy(phase = Phase.THINKING, status = "On it") }
                begin(hearing.request, spoken = true)
            }
            is Hearing.Offer -> {
                // A stop in words that may not have been meant holds the next step while the user can say whether it was.
                if (agent != null && OfferReply.hasStop(hearing.text)) agent.holdForProtest()
                offer(hearing.text)
            }
            is Hearing.Answer -> {
                append(Speaker.USER, hearing.text)
                question?.complete(if (hearing.sure) hearing.text else MAYBE_NO_ANSWER + hearing.text)
            }
            Hearing.Quiet -> {
                muted = true
                quiet()
                setStatus("Quiet until you turn Speak replies on again.")
            }
            Hearing.Status -> showAnswer(statusLine(), STATUS_SHOWN_MS)
            Hearing.Allow -> confirmation?.complete(true)
            Hearing.Deny -> confirmation?.complete(false)
            Hearing.TapNeeded -> mutableState.update { it.copy(status = "Tap Allow or Deny. ${it.confirming.orEmpty()}") }
            is Hearing.Correct -> pass(agent, hearing.text, interrupt = true)
            is Hearing.Add -> pass(agent, hearing.text, interrupt = false)
            is Hearing.Reply -> {
                append(Speaker.USER, hearing.text)
                append(Speaker.ASSISTANT, hearing.answer)
                attention.spoke()
                say(hearing.answer)
            }
        }
    }

    /** Told to be quiet: nothing is spoken again until the app is restarted or Speak replies is switched on anew. */
    @Volatile
    private var muted = false
    private var heardBefore: String? = null

    private fun statusLine(): String {
        val heard = heardBefore?.let { "Last heard: \"${it.take(HEARD_SHOWN)}\". " }.orEmpty()
        val waiting = when (val now = moment()) {
            is Moment.Asking -> "Waiting for your answer to: ${now.question}"
            is Moment.Working -> "Working on: ${now.request.take(HEARD_SHOWN)}"
            is Moment.Confirming -> "Waiting for Allow or Deny."
            Moment.Idle -> mutableState.value.offer?.let { "Say yes or tap Yes if that was for me." } ?: "Listening. Waiting for a request."
        }
        return heard + waiting
    }

    private fun pass(agent: AgentLoop?, text: String, interrupt: Boolean) {
        // An instant command has no loop to pass it to, and is over in a moment.
        if (agent == null) return offer(text)
        append(Speaker.USER, text)
        agent.inject(text, spoken = true, interrupt = interrupt)
        if (interrupt) setStatus("Heard: \"$text\"")
    }

    private fun offer(text: String) {
        offerShown?.cancel()
        mutableState.update { it.copy(offer = text) }
        offerShown = scope.launch {
            delay(OFFER_SHOWN_MS)
            dismissOffer()
            discardAhead()
        }
    }

    /**
     * Yes, No or the request said again, spoken while "Was that for me?" is up. Never while a risky press or a
     * question waits: those have answers of their own.
     */
    private fun answeredOffer(said: String): Boolean {
        val offered = mutableState.value.offer ?: return false
        if (confirmation != null || question != null) return false
        val reply = OfferReply.read(said)
        val (how, accept, text) = when {
            reply?.kind == OfferReply.Kind.YES -> Triple("yes", true, listOf(offered, reply.before).filter { it.isNotBlank() }.joinToString(" "))
            reply?.kind == OfferReply.Kind.NO -> Triple("no", false, offered)
            OfferReply.repeats(offered, said) -> Triple("said again", true, said)
            else -> return false
        }
        val words = if (BuildConfig.DEBUG) "\"$said\"" else "${said.split(' ').size} words"
        Log.i(TAG, "heard: offer answered by voice ($how): $words")
        clearSpeech()
        answerOffer(accept, text, byVoice = true)
        return true
    }

    /** Yes or No to the words that were offered. Accepted, they count as typed. */
    fun answerOffer(accept: Boolean, text: String? = null, byVoice: Boolean = false) {
        val offered = mutableState.value.offer ?: return
        dismissOffer()
        // A tap on old words must never be read as the answer to a risky press.
        if (accept && confirmation == null) {
            submit(text ?: offered)
            // A spoken yes to words it doubted is doubt twice over: anyone in the room can say it.
            unsureHearing = unsureHearing || offeredUnsure || byVoice
        } else discardAhead()
        offeredUnsure = false
    }

    /** Whether the task in hand rests on words that may have been misheard; typed words never are. */
    @Volatile
    private var unsureHearing = false
    private var offeredUnsure = false

    private fun discardAhead() {
        loop?.discardPrepared()?.let { inTime ->
            Log.i(TAG, "sent ahead: thrown away ${if (inTime) "before" else "after"} the model replied")
        }
    }

    /** Says so when a voice was heard and the recognizer made no words of it, which otherwise looks like being ignored. */
    private fun notCaught() {
        if (!voiceIn.missedSpeech) return
        showSpeech(NOT_CAUGHT)
        scope.launch {
            delay(NOT_CAUGHT_MS)
            if (speechStatus?.second == NOT_CAUGHT) clearSpeech()
        }
    }

    private fun dismissOffer() = mutableState.update { it.copy(offer = null) }

    private fun showSpeech(text: String) {
        speechStatus = (speechStatus?.first ?: mutableState.value.status) to text
        setStatus(text)
    }

    /** Puts back what the status said before the words being spoken took its place, unless the task has changed it since. */
    private fun clearSpeech() {
        speechStatus?.let { (before, shown) -> mutableState.update { if (it.status == shown) it.copy(status = before) else it } }
        speechStatus = null
    }

    /** Plays an utterance through the same path as the recognizer: speech starts, a partial, then the final text. */
    fun simulateSpeech(text: String, speakingMs: Long = 600, match: VoiceMatch = VoiceMatch.UNKNOWN) {
        scope.launch {
            Log.i(TAG, "simulated speech: \"$text\" over $speakingMs ms")
            speechBegan()
            delay(speakingMs / 2)
            speechPartial(text.substringBeforeLast(' '))
            delay(speakingMs / 2)
            speechFinal(text, match = match)
        }
    }

    fun stop(endVoice: Boolean = true) {
        if (endVoice) live?.stop()
        // Saying "stop" ends the task, not the listening: only the mic button and STOP do that.
        if (endVoice) {
            voiceArmed = false
            voice.close()
        }
        attention.stopped()
        duplex?.cancel()
        listening?.cancel()
        question?.complete(null)
        confirmation?.complete(false)
        quiet()
        if (task?.isActive == true) {
            task?.cancel()
            append(Speaker.SYSTEM, "Stopped.")
        }
        mutableState.update { it.copy(phase = Phase.IDLE, status = "Stopped", confirming = null, hearing = false, paused = false, offer = null) }
    }

    /** Allow or Deny from the pill or the app, for the risky action that is waiting. */
    fun answerConfirmation(allow: Boolean) {
        confirmation?.complete(allow)
    }

    /** Gets the connection and the prompt cache ready while the user is still talking. */
    fun warmUp() {
        val current = settings.settings.value
        if (current.engine != Engine.CLAUDE) return
        val key = settings.apiKey() ?: return
        scope.launch {
            when (current.provider) {
                Provider.OPENAI -> OpenAiModelSession.warm(key, current.agentConfig())
                Provider.ANTHROPIC, Provider.OPENROUTER -> ClaudeModelSession.warm(key, current.agentConfig())
                Provider.GEMINI, Provider.SMARTSTUDY -> Unit
            }
        }
    }

    fun newConversation() {
        stop()
        attention.forget()
        loop = null
        mutableState.value = RuntimeState()
    }

    fun micPressed() {
        if (live != null) {
            live?.stop()
            return
        }
        if (settings.settings.value.voiceEngine == VoiceEngine.GPT_LIVE) {
            startLive()
            return
        }
        // While its own question waits the button cannot switch listening off: that left the question with no way to be answered.
        val waiting = question != null || confirmation != null
        if (duplex?.isActive == true && !waiting) {
            voiceArmed = false
            voice.close()
            duplex?.cancel()
            listeningOff()
            return
        }
        if (listening?.isActive == true && !waiting) {
            voiceArmed = false
            voice.close()
            listening?.cancel()
            mutableState.update { it.copy(phase = if (it.phase == Phase.LISTENING) Phase.IDLE else it.phase, status = "") }
            listeningOff()
            return
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Allow the microphone in the JetStream app to talk to it.")
            return
        }
        if (!voiceIn.available) {
            fail("No speech recognizer is installed on this device.")
            return
        }
        voiceArmed = true
        Log.i(TAG, "mic: pressed, listening on" + if (waiting) " (a question is waiting)" else "")
        settings.settings.value.let {
            Log.i(TAG, "settings now: speak replies ${it.speakReplies}, hands-free ${it.handsFree}, keep listening ${it.keepListening}, OpenAI speech ${it.openAiSpeech}, pause ${it.speechSettleMs} ms")
        }
        attention.tapped()
        quiet()
        warmUp()
        if (task?.isActive == true && settings.settings.value.keepListening) keepListening() else listen()
    }

    private fun listeningOff() {
        Log.i(TAG, "mic: pressed, listening off")
        showAnswer(LISTENING_OFF, STATUS_SHOWN_MS)
    }

    /**
     * Keeps the microphone open for the length of the task. Recognition is shut while JetStream
     * itself is talking, so it never hears its own voice as the user.
     */
    private fun keepListening() {
        if (duplex?.isActive == true || !voiceIn.available) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        listening?.cancel()
        duplex = scope.launch {
            mutableState.update { it.copy(hearing = true) }
            try {
                // A recognizer that was listening a moment ago refuses a new session as busy, and one refusal rules long sessions out.
                delay(ListeningWatch.RELISTEN_MS)
                while (task?.isActive == true) {
                    speakingAloud.first { !it }
                    voice.open()
                    refreshSpeechHints()
                    coroutineScope {
                        val session = launch {
                            voiceIn.listenContinuously(
                                ::speechBegan, ::speechPartial,
                                quickLooks = { task?.isActive == true }, onQuick = ::quickHeard, onSentence = { speechFinal(it, amid = true) },
                            ) { speechFinal(it, amid = voiceIn.lastAmid) }
                        }
                        val guard = launch {
                            speakingAloud.first { it }
                            session.cancel()
                        }
                        session.join()
                        guard.cancel()
                    }
                    running?.userSpeaking(false)
                    clearSpeech()
                    notCaught()
                    if (voiceIn.languageUnavailable) break
                    delay(RELISTEN_DELAY_MS)
                }
            } finally {
                running?.userSpeaking(false)
                mutableState.update { it.copy(hearing = false) }
            }
        }
    }

    /** Opens a GPT-Live session, which then listens until the mic is pressed again or STOP is. */
    fun startLive(): LiveVoice? {
        live?.let { return it }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Allow the microphone in the JetStream app to talk to it.")
            return null
        }
        val key = settings.apiKey(Provider.OPENAI)
        if (key == null) {
            fail("GPT-Live needs an OpenAI key. Add one in Settings, or switch the voice engine back to Android's own.")
            return null
        }
        quiet()
        warmUp()
        val session = LiveVoice(
            key,
            onRequest = { said ->
                scope.launch {
                    heardAt = SystemClock.elapsedRealtime()
                    speechFinal(said, vouched = true)
                }
            },
            onError = { message -> scope.launch { fail(message) } },
            onClosed = {
                scope.launch {
                    live = null
                    mutableState.update { it.copy(hearing = false, status = if (it.busy) it.status else "") }
                }
            },
        )
        live = session
        mutableState.update { it.copy(hearing = true, status = if (it.busy) it.status else "Listening…") }
        session.start()
        return session
    }

    private val timings = File(context.filesDir, "timings.log")

    /**
     * Timing lines go to a small file as well as the log, because a device's log keeps only the
     * last minute or so. They hold numbers and tool names, never what was said or seen.
     */
    /**
     * One line for each sentence heard, in the same file as the timings: what was made of it, how, and how long the
     * words were. Never the words, so the file can be read to see why something started without holding what was said.
     */
    private fun routed(label: String, utterance: Utterance, said: String) {
        val verdict = utterance.verdict
        val how = verdict?.let { "${it.kind.name.lowercase()} by ${it.source} in ${it.ms} ms" } ?: "no judge asked"
        val repair = verdict?.heardAs?.let { " repaired=${it.split(' ').size}w" }.orEmpty()
        val recognizer = voiceIn.lastHeard?.takeIf { it.text.trim() == said }
            ?.let { " readings=${it.alternatives.size} confidence=${it.confidence?.let { c -> "%.2f".format(c) } ?: "none"}" }.orEmpty()
        journal("heard: $label ($how) words=${said.split(' ').size}$repair$recognizer", log = false)
    }

    private fun journal(line: String, log: Boolean = true) {
        if (log) Log.i(TAG, line)
        runCatching {
            if (timings.length() > JOURNAL_BYTES) timings.writeText(timings.readLines().takeLast(JOURNAL_LINES).joinToString("\n", postfix = "\n"))
            timings.appendText("${java.time.Instant.now()} ${settings.settings.value.provider.name.lowercase()} $line\n")
        }
    }

    private var bridge: PcBridge? = null
    private var bridgeFor: Pair<DeviceController, AppSettings>? = null
    private var bridgeHeldUntil = 0L

    fun bridgeTools() = PcBridge.TOOLS

    /**
     * Runs one request from the PC as the task in hand, so that STOP ends it like any other. After
     * a stop the PC is turned away for a while, with words that tell its agent to ask the user.
     */
    suspend fun bridged(what: String, block: suspend (PcBridge) -> JSONObject): JSONObject {
        val device = JetStreamAccessibilityService.connected.value ?: return BridgeServer.error("JetStream's accessibility service is off on the device.")
        if (SystemClock.elapsedRealtime() < bridgeHeldUntil) return BridgeServer.error(STOPPED_ON_DEVICE)
        if (task?.isActive == true) return BridgeServer.error("JetStream is busy with a task started on the device. Wait for it to end.")
        val current = settings.settings.value
        val active = bridge?.takeIf { bridgeFor == device to current }
            ?: PcBridge(device, current.safetyPolicy(), current.riskGate { unsureHearing }, ::confirm, current.agentConfig()).also {
                bridge = it
                bridgeFor = device to current
            }
        val job = scope.async {
            mutableState.update { it.copy(phase = Phase.ACTING, status = "PC: $what", remote = true, alert = null) }
            try {
                block(active)
            } finally {
                mutableState.update { it.copy(phase = Phase.IDLE, status = "", remote = false) }
            }
        }.also { it.invokeOnCompletion { resumeListening() } }
        task = job
        return try {
            job.await()
        } catch (e: CancellationException) {
            bridgeHeldUntil = SystemClock.elapsedRealtime() + BRIDGE_HOLD_MS
            BridgeServer.error(STOPPED_ON_DEVICE)
        }
    }

    /** Cuts speech short, without starting the speech engine just to tell it to be quiet. */
    private fun quiet() {
        if (speaker.isInitialized()) voiceOut.stop()
    }

    private suspend fun say(text: String) {
        live?.let {
            it.say(text)
            return
        }
        if (!settings.settings.value.speakReplies || muted) return
        speeches++
        speakingAloud.value = true
        try {
            voiceOut.speak(text)
        } finally {
            speakingAloud.value = --speeches > 0
        }
    }

    private fun newLoop(device: DeviceController, session: ModelSession, current: AppSettings): AgentLoop =
        AgentLoop(
            device, session, current.agentConfig(), current.safetyPolicy(), ::askUser, current.riskGate { unsureHearing }, ::confirm,
            shortcuts.takeIf { current.learnedShortcuts }, ::handle,
        ).also {
            loop = it
            loopSettings = current
            loopDevice = device
        }

    private fun start(agent: AgentLoop, request: String, scripted: Boolean = false, onDone: (AgentOutcome?) -> Unit = {}) {
        this.request = request
        this.scripted = scripted
        task = scope.launch {
            var outcome: AgentOutcome? = null
            taskUsage = Usage()
            taskSteps.clear()
            taskRepeated = null
            taskStartedAt = SystemClock.elapsedRealtime()
            running = agent
            mutableState.update { it.copy(plan = emptyList(), paused = false, alert = null, answer = null, voiced = false) }
            try {
                outcome = agent.run(request)
                running = null
                duplex?.cancel()
                Log.i(TAG, "task ended: " + describe(outcome))
                if (outcome is AgentOutcome.Failed) {
                    // Logcat limits each entry by bytes; small chunks also fit non-ASCII error messages.
                    outcome.message.chunked(800).forEachIndexed { index, part ->
                        Log.e(TAG, "task error [${index + 1}]: $part")
                    }
                }
                // A conversation the provider has rejected would fail the same way on every later request.
                if (outcome is AgentOutcome.Failed && loop === agent) loop = null
                val acted = taskSteps.any { it.tools.isNotEmpty() } || taskRepeated != null
                val spoken = report(outcome, acted)
                if (!scripted) attention.finished(request, spoken)
                reportTiming()
                reportUsage()
                val problem = spoken.take(120).takeIf { outcome !is AgentOutcome.Completed }
                val answer = spoken.take(ANSWER_CHARS).takeIf { outcome is AgentOutcome.Completed && !acted }
                mutableState.update { it.copy(phase = Phase.IDLE, status = spoken.take(120), alert = problem) }
                if (answer != null) showAnswer(answer, ANSWER_SHOWN_MS)
                // Outside the task, so that the task is over, and the next request is a new one, before the sentence is.
                scope.launch { say(spoken) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "task failed", e)
                fail("Something went wrong: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (running === agent) running = null
                duplex?.cancel()
                onDone(outcome)
            }
        }.also { it.invokeOnCompletion { resumeListening() } }
        if (voiceArmed && settings.settings.value.keepListening) keepListening()
    }

    private fun showAnswer(text: String, forMs: Long) {
        mutableState.update { it.copy(answer = text) }
        scope.launch {
            delay(forMs)
            mutableState.update { if (it.answer == text) it.copy(answer = null) else it }
        }
    }

    /** Spelled out because class names do not survive minification. */
    private fun describe(outcome: AgentOutcome): String = when (outcome) {
        is AgentOutcome.Completed -> "Completed"
        is AgentOutcome.StepLimit -> "StepLimit after ${outcome.steps} steps"
        is AgentOutcome.Refused -> "Refused"
        is AgentOutcome.Failed -> "Failed, ${outcome.message}"
    }

    private fun report(outcome: AgentOutcome, acted: Boolean): String = when (outcome) {
        // "Done" after doing nothing tells the user a request was carried out when none was found in what they said.
        is AgentOutcome.Completed -> outcome.text.ifBlank { if (acted) "Done." else NOTHING_TO_DO }.also { if (outcome.text.isBlank()) append(Speaker.ASSISTANT, it) }
        is AgentOutcome.StepLimit ->
            "I stopped after ${outcome.steps} steps. Do you want me to continue?".also { append(Speaker.SYSTEM, it) }
        is AgentOutcome.Refused -> outcome.message.also { append(Speaker.SYSTEM, it, essential = true) }
        is AgentOutcome.Failed -> outcome.message.also { append(Speaker.SYSTEM, it, essential = true) }
    }

    private fun handle(event: AgentEvent) {
        when (event) {
            is AgentEvent.Thinking -> {
                streamingLine = false
                mutableState.update { it.copy(phase = Phase.THINKING, status = "Thinking…") }
            }
            is AgentEvent.AssistantText -> appendStreaming(event.text)
            is AgentEvent.ToolStarted -> {
                toolStartedAt = SystemClock.elapsedRealtime()
                heardAt.takeIf { it != 0L }?.let { Log.i(TAG, "voice: final transcript to first action ${toolStartedAt - it} ms") }
                heardAt = 0
                mutableState.update { it.copy(phase = Phase.ACTING, status = describe(event.call)) }
                if (event.call.name == ToolCatalog.ASK_USER_TO_TAP) {
                    val ask = "Please tap ${event.call.input["label"] ?: "it"} for me. It doesn't take taps from assistants."
                    append(Speaker.ASSISTANT, ask, essential = true)
                    scope.launch { say(ask) }
                }
            }
            is AgentEvent.ToolFinished -> Log.i(
                TAG,
                "${event.call.name} (${SystemClock.elapsedRealtime() - toolStartedAt} ms) -> " +
                    "${if (event.outcome.isError) "error: " else ""}${event.outcome.message}",
            )
            is AgentEvent.ToolSkipped -> Log.i(TAG, "${event.call.name} -> not run")
            is AgentEvent.Used -> taskUsage += event.usage
            is AgentEvent.PlanUpdated -> showPlan(event.items)
            AgentEvent.ReplyDiscarded -> {
                Log.i(TAG, "the user spoke while the reply was on its way: reply discarded, turn sent again with what they said")
                dropStreamingLine()
            }
            AgentEvent.HeldForSpeech -> Log.i(TAG, "holding the next step while the user is speaking")
            is AgentEvent.Paused -> {
                mutableState.update {
                    it.copy(paused = event.paused, status = if (event.paused) "Paused. Say go on to continue." else "Going on")
                }
                Log.i(TAG, if (event.paused) "paused by voice" else "resumed by voice")
            }
            is AgentEvent.Repeated -> {
                taskRepeated = event
                Log.i(
                    TAG,
                    "shortcut: repeated ${event.actions} actions in ${event.tookMs} ms, " +
                        (event.stopped?.let { "then stopped: $it; asking the model" } ?: "finished"),
                )
            }
            is AgentEvent.ShortcutNote -> Log.i(TAG, "shortcut: ${event.text}")
            AgentEvent.SlowReply -> {
                Log.i(TAG, "model: no answer in time, asking once more")
                mutableState.update { it.copy(phase = Phase.THINKING, status = "No answer yet. Asking again…") }
            }
            is AgentEvent.Observed -> Unit
            is AgentEvent.StepTimed -> {
                val t = event.timing
                taskSteps += t
                journal(
                    "timing: step ${t.step} observe=${t.observeMs} first_byte=${t.firstByteMs} reply=${t.replyMs} act=${t.actMs} " +
                        "settle=${t.settleMs} in=${t.usage.totalInputTokens} cached=${t.usage.cacheReadTokens} " +
                        "out=${t.usage.outputTokens} tools=${t.tools.joinToString("+").ifEmpty { "none" }}",
                )
            }
        }
    }

    /** Updates the checklist, and notes in the transcript each item that has just been settled. */
    private fun showPlan(items: List<PlanItem>) {
        val before = state.value.plan.associate { it.title to it.status }
        mutableState.update { it.copy(plan = items) }
        Log.i(TAG, "plan: " + items.joinToString(" | "))
        if (demoVoicePending && items.getOrNull(1)?.status == PlanStatus.IN_PROGRESS) {
            demoVoicePending = false
            scope.launch {
                delay(DEMO_VOICE_DELAY_MS)
                append(Speaker.SYSTEM, "Simulated voice, part of the demo:")
                simulateSpeech(PlanDemoSession.INTERRUPTION, DEMO_VOICE_MS)
            }
        }
        items.filter { it.status != before[it.title] }.forEach { item ->
            when (item.status) {
                PlanStatus.DONE -> append(Speaker.SYSTEM, "✓ ${item.title}")
                PlanStatus.SKIPPED -> append(Speaker.SYSTEM, "Skipped: ${item.title}")
                PlanStatus.FAILED -> append(Speaker.SYSTEM, "Could not do: ${item.title}")
                PlanStatus.PENDING, PlanStatus.IN_PROGRESS -> Unit
            }
        }
    }

    /** Where the task's time went, so a slow task can be told apart from a slow model or a slow screen. */
    private fun reportTiming() {
        val repeated = taskRepeated
        if (taskSteps.isEmpty() && repeated == null) return
        val total = SystemClock.elapsedRealtime() - taskStartedAt
        val model = taskSteps.sumOf { it.replyMs }
        val screen = taskSteps.sumOf { it.observeMs }
        val acting = taskSteps.sumOf { it.actMs }
        val settling = taskSteps.sumOf { it.settleMs }
        val actions = taskSteps.sumOf { it.tools.size } + (repeated?.actions ?: 0)
        val repeating = repeated?.tookMs ?: 0
        journal(
            "timing: task total=$total requests=${taskSteps.size} actions=$actions model=$model screen=$screen " +
                "act=$acting settle=$settling repeat=$repeating other=${total - model - screen - acting - settling - repeating}",
        )
        fun s(ms: Long) = String.format(Locale.US, "%.1f s", ms / 1000.0)
        if (taskSteps.isEmpty()) {
            append(Speaker.SYSTEM, "Took ${s(total)} on the device, repeating $actions steps from last time, with no model request.")
            return
        }
        append(
            Speaker.SYSTEM,
            "Took ${s(total)} over ${taskSteps.size} requests: model ${s(model)}, reading the screen ${s(screen)}, " +
                "acting ${s(acting)}, waiting for the screen ${s(settling)}" +
                (if (repeated != null) ", trying the steps from last time ${s(repeating)}" else "") + ".",
        )
    }

    /** One quiet line per task: what it used and roughly what that costs at list prices. */
    private fun reportUsage() {
        val usage = taskUsage
        if (usage.isEmpty) return
        val current = settings.settings.value
        val reported = usage.costUsd
        val cost = (reported ?: Pricing.estimateUsd(current.activeModel, current.fastMode, usage))
            ?.let { if (it < 0.01) ", under 1 cent" else String.format(Locale.US, ", about $%.2f", it) }.orEmpty()
        val basis = when {
            reported != null -> " Cost as reported by ${current.provider.label}."
            cost.isNotEmpty() -> " Estimate only."
            else -> ""
        }
        val cached = if (usage.cacheReadTokens > 0) " (${count(usage.cacheReadTokens)} from cache)" else ""
        val line = "Used ${count(usage.totalInputTokens)} input tokens$cached and ${count(usage.outputTokens)} output$cost.$basis"
        Log.i(TAG, "usage: $line")
        append(Speaker.SYSTEM, line)
    }

    private fun count(tokens: Long): String =
        if (tokens < 1000) tokens.toString() else String.format(Locale.US, "%.1fk", tokens / 1000.0)

    private suspend fun askUser(questionText: String): String? {
        val answer = CompletableDeferred<String?>()
        question = answer
        asked = questionText
        asks++
        dismissOffer()
        append(Speaker.ASSISTANT, questionText, essential = true)
        mutableState.update { it.copy(phase = Phase.ASKING, status = questionText) }
        try {
            say(questionText)
            attention.spoke()
            if (voiceArmed && listening?.isActive != true && duplex?.isActive != true) listen()
            return withTimeoutOrNull(ANSWER_TIMEOUT_MS) { answer.await() }
        } finally {
            question = null
            closeAfterAsking()
        }
    }

    /** Pauses the task until the user allows or denies a risky tap. No answer in time counts as no. */
    private suspend fun confirm(target: RiskyTarget): Boolean {
        val answer = CompletableDeferred<Boolean>()
        confirmation = answer
        asks++
        dismissOffer()
        val prompt = if (target.unsure) "I may have misheard you. Press \"${target.label}\"? I heard: \"${request.take(HEARD_SHOWN)}\""
        else "Allow JetStream to press \"${target.label}\"?"
        append(Speaker.ASSISTANT, prompt, essential = true)
        mutableState.update { it.copy(phase = Phase.ASKING, status = prompt, confirming = prompt) }
        Log.i(TAG, "confirm: waiting for Allow or Deny on \"${target.label}\" (matched \"${target.term}\")")
        try {
            say(prompt)
            if (voiceArmed && listening?.isActive != true && duplex?.isActive != true) listen()
            val allowed = withTimeoutOrNull(ANSWER_TIMEOUT_MS) { answer.await() } ?: false
            Log.i(TAG, "confirm: ${if (allowed) "allowed" else "denied"}")
            append(Speaker.SYSTEM, if (allowed) "Allowed." else "Denied.")
            return allowed
        } finally {
            confirmation = null
            closeAfterAsking()
            mutableState.update { it.copy(confirming = null) }
        }
    }

    /** The microphone stays open while a question waits, because side talk does not answer it; a task that is not to be listened to closes it again. */
    private fun closeAfterAsking() {
        // What was offered as an answer is no answer to whatever comes next.
        dismissOffer()
        if (!settings.settings.value.keepListening) listening?.cancel()
    }

    private fun listen() {
        listening?.cancel()
        voice.open()
        listening = scope.launch {
            mutableState.update { it.copy(phase = if (it.busy) it.phase else Phase.LISTENING, status = "Listening…") }
            val began = SystemClock.elapsedRealtime()
            val heard = try {
                voiceIn.listen(
                    onBegin = {
                        speakingSince = SystemClock.elapsedRealtime()
                        attention.speechBegan()
                        mutableState.update { it.copy(voiced = true, answer = null) }
                        // Listening can go on for a long time; the cache from the mic press may have gone cold.
                        if (task?.isActive != true) warmUp()
                    },
                    onReady = { mutableState.update { it.copy(micLive = true) } },
                    onSentence = { speechFinal(it, amid = true) },
                    quickLooks = { task?.isActive == true },
                    onQuick = ::quickHeard,
                    onPartial = ::speechPartial,
                )
            } finally {
                mutableState.update { it.copy(voiced = false, micLive = false) }
            }
            val ended = SystemClock.elapsedRealtime()
            if (heard != null) {
                troubles = 0
                heardAt = SystemClock.elapsedRealtime()
                mutableState.update { if (it.phase == Phase.LISTENING) it.copy(phase = Phase.IDLE, status = "") else it }
                speechFinal(heard, amid = voiceIn.lastAmid)
                // Whatever it was, go on listening while it is being worked out. A task that it starts takes the microphone over.
                scope.launch { resumeListening() }
                return@launch
            }
            clearSpeech()
            notCaught()
            val again = voiceArmed && !voiceIn.languageUnavailable && wantsListening()
            if (!again) mutableState.update { it.copy(phase = if (it.phase == Phase.LISTENING) Phase.IDLE else it.phase, status = "") }
            if (voiceIn.languageUnavailable) {
                voiceArmed = false
                fail("Speech recognition is not set up for this device's language. Install a speech language pack, or type instead.")
                return@launch
            }
            if (again) {
                // A session that ended at once was refused, usually because the recognizer was still busy.
                val refused = ended - began < REFUSED_WITHIN_MS
                troubles = if (refused || voiceIn.troubled) troubles + 1 else 0
                delay(ListeningWatch.retryDelay(troubles))
                Log.i(TAG, "voice: listening again ${SystemClock.elapsedRealtime() - ended} ms after the last session ended")
                listen()
            }
        }
    }

    /** Opens the microphone again after anything that closed it, for as long as the user has not paused it. */
    private fun resumeListening() {
        scope.launch {
            // While JetStream itself is talking the recognizer would hear it.
            speakingAloud.first { !it }
            val closed = listening?.isActive != true && duplex?.isActive != true
            if (voiceArmed && live == null && closed && wantsListening()) listen()
        }
    }

    /** Whether [listen] should go on. JetStream's own task listens through [keepListening] instead, and one from a PC does not. */
    private fun wantsListening(): Boolean {
        val noOwnTask = task?.isActive != true || mutableState.value.remote
        return question != null || confirmation != null || (noOwnTask && settings.settings.value.handsFree)
    }

    private fun describe(call: ToolCall): String = when (call.name) {
        ToolCatalog.TAP -> "Tapping"
        ToolCatalog.DOUBLE_TAP -> "Double-tapping"
        ToolCatalog.LONG_PRESS -> "Pressing and holding"
        ToolCatalog.SWIPE -> "Swiping"
        ToolCatalog.SCROLL -> "Scrolling"
        ToolCatalog.DRAG -> "Dragging"
        ToolCatalog.PINCH -> "Pinching"
        ToolCatalog.MULTI_TOUCH -> "Multi-touch gesture"
        ToolCatalog.TYPE_TEXT -> "Typing"
        ToolCatalog.PRESS_KEY -> "Pressing ${call.input["key"] ?: "a key"}"
        ToolCatalog.OPEN_APP -> "Opening ${call.input["name"] ?: "an app"}"
        ToolCatalog.WAIT -> "Waiting"
        ToolCatalog.SCREENSHOT -> "Looking at the screen"
        ToolCatalog.ASK_USER -> "Asking you"
        ToolCatalog.ASK_USER_TO_TAP -> "Tap \u201c${call.input["label"] ?: "it"}\u201d for me"
        ToolCatalog.UPDATE_PLAN -> "Updating the plan"
        else -> call.name
    }

    private fun appendStreaming(delta: String) {
        if (delta.isEmpty()) return
        mutableState.update { s ->
            val last = s.transcript.lastOrNull()
            val transcript = if (streamingLine && last?.speaker == Speaker.ASSISTANT) {
                s.transcript.dropLast(1) + last.copy(text = last.text + delta)
            } else {
                s.transcript + Line(Speaker.ASSISTANT, delta)
            }
            s.copy(transcript = transcript.takeLast(MAX_LINES), status = transcript.last().text.takeLast(120))
        }
        streamingLine = true
    }

    private fun dropStreamingLine() {
        if (!streamingLine) return
        streamingLine = false
        mutableState.update { s ->
            if (s.transcript.lastOrNull()?.speaker == Speaker.ASSISTANT) s.copy(transcript = s.transcript.dropLast(1)) else s
        }
    }

    private fun append(speaker: Speaker, text: String, essential: Boolean = false) {
        streamingLine = false
        mutableState.update { it.copy(transcript = (it.transcript + Line(speaker, text, essential)).takeLast(MAX_LINES)) }
    }

    private fun setStatus(text: String) = mutableState.update { it.copy(status = text) }

    private fun fail(message: String) {
        append(Speaker.SYSTEM, message, essential = true)
        mutableState.update { it.copy(phase = Phase.IDLE, status = message, alert = message) }
        scope.launch { say(message) }
        resumeListening()
    }

    private companion object {
        const val TAG = "JetStream"
        const val MAX_LINES = 200
        private const val RECENT_FOR_HINTS = 10
        private const val NOT_CAUGHT = "Didn't catch that. Say it again."
        private const val NOT_CAUGHT_MS = 2500L
        private const val UNSURE_BELOW = 0.6f
        private const val HEARD_SHOWN = 120

        /** How far back a quick look reaches, for the voice check of what it found. */
        private const val QUICK_LOOKBACK_MS = 3_000L
        const val STATUS_SHOWN_MS = 8_000L
        const val LISTENING_OFF = "Listening is off. Press the microphone to talk."
        const val NOTHING_TO_DO = "I did nothing: I did not find a request in that."
        const val CLOUD_SPEECH_FAILED = "OpenAI speech did not answer. Using this device's recognizer for a minute."
        const val MAYBE_NO_ANSWER = "(Heard while your question waited, and it may not be an answer to it.) "
        const val ANSWER_TIMEOUT_MS = 90_000L
        const val RELISTEN_DELAY_MS = 500L
        const val ANSWER_CHARS = 160
        const val BRIDGE_HOLD_MS = 15_000L
        const val JOURNAL_BYTES = 64 * 1024L
        const val JOURNAL_LINES = 200
        const val STOPPED_ON_DEVICE = "The user pressed STOP on the device. Do not send more actions; ask them what they want."
        const val ANSWER_SHOWN_MS = 12_000L
        const val OFFER_SHOWN_MS = 10_000L
        const val EAR_SHUTS_AFTER_MS = 4_000L
        const val REFUSED_WITHIN_MS = 300L
        const val ACKNOWLEDGEMENT = "On it."
        const val DEMO_VOICE_DELAY_MS = 400L
        const val DEMO_VOICE_MS = 1200L
        val YES_WORDS = setOf("yes", "yeah", "yep", "allow", "allow it", "ok", "okay", "go ahead", "do it", "sure", "confirm")
    }
}
