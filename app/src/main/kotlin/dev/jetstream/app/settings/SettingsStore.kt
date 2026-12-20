package dev.jetstream.app.settings

import android.content.Context
import android.util.Log
import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.Effort
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.safety.RiskGate
import dev.jetstream.core.safety.SafetyPolicy
import dev.jetstream.core.screen.ScreenshotSizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** [DEMO] replaces the model with a fixed script, so the app can be tried without an API key. */
enum class Engine { CLAUDE, DEMO }

/** One-tap choices of model and reasoning. The numbers behind them are in docs/performance.md. */
enum class SpeedProfile(
    val label: String,
    val detail: String,
    val model: String,
    val effort: Effort,
    val thinking: Boolean,
    val fastMode: Boolean = false,
) {
    FASTEST("Fastest", "Fable 5.2 in fast mode. The quickest setup that finished every benchmark task; about twice the price.", "claude-fable-5-2", Effort.LOW, false, fastMode = true),
    BALANCED("Balanced", "Fable 5.2. Nearly as quick, because it needs the fewest steps, and it does not skip any. The default.", "claude-fable-5-2", Effort.LOW, false),
    ECONOMY("Economy", "Haiku 5.5. About a twentieth of the price and quick per step, but it sometimes stops before the job is done.", "claude-haiku-5-5", Effort.LOW, true),
}

/** What listens and talks. */
enum class VoiceEngine(val label: String, val hint: String) {
    ANDROID(
        "Android's own",
        "The speech recognizer and voice on this device. Words are turned into text before the model sees them.",
    ),
    GPT_LIVE(
        "GPT-Live (OpenAI)",
        "Your voice goes straight into a speech model that answers in speech and passes requests on. While it is on, " +
            "everything the microphone hears is sent to OpenAI. Needs an OpenAI key saved; billed by the minute to that key.",
    ),
}

/** How speech meant for JetStream is told apart from everything else. */
enum class SpeechSorting(val label: String, val hint: String) {
    SMALL_MODEL(
        "A small model from your provider",
        "Uses your selected provider when its key is saved, including Gemini and SmartStudy. SmartStudy uses the selected deployment.",
    ),
    JEV(
        "Jev, through OpenRouter",
        "A decision model that answers in about 0.2 seconds. Needs an OpenRouter key saved; without one the small model is used.",
    ),
    OFF("Off", "Nothing is sent to be sorted. During a task every sentence goes to it and interrupts the reply it is waiting for. Otherwise JetStream acts on \"Hey JetStream\" and plain commands, and asks you about the rest."),
}

data class AppSettings(
    val engine: Engine = Engine.CLAUDE,
    val provider: Provider = Provider.ANTHROPIC,
    val model: String = AgentConfig.DEFAULT_MODEL,
    /** Any model name OpenRouter lists; it is sent as typed. */
    val openRouterModel: String = Provider.OPENROUTER.defaultModel,
    val openAiModel: String = Provider.OPENAI.defaultModel,
    val geminiModel: String = Provider.GEMINI.defaultModel,
    val smartStudyDeployment: String = Provider.SMARTSTUDY.defaultModel,
    val smartStudyEndpoint: String = AgentConfig.SMARTSTUDY_ENDPOINT,
    val effort: Effort = Effort.LOW,
    val fastMode: Boolean = false,
    /** Off where the model allows it: these tasks are short steps, and thinking adds a second to each. */
    val thinking: Boolean = false,
    /** Carries out "open Clock", "go home" and a few common switches on the device, with no model request. */
    val instantCommands: Boolean = true,
    /** Saves the actions of a request that worked and repeats them when the same request is made again. */
    val learnedShortcuts: Boolean = true,
    val screenshotLongEdge: Int = ScreenshotSizer.DEFAULT_LONG_EDGE,
    val stepCap: Int = 40,
    val blockedApps: String = SafetyPolicy.DEFAULT_BLOCKED_PATTERNS.joinToString("\n"),
    /** Off by default: JetStream deletes, sends and pays as asked, with no Allow or Deny. */
    val askBeforePermanent: Boolean = false,
    /** Stop before deleting, sending, paying or calling when the request may have been misheard or meant for someone else. */
    val checkUnsure: Boolean = true,
    val riskyTerms: String = RiskGate.DEFAULT_TERMS.joinToString("\n"),
    /** Off by default: only deleting stops for a yes. On adds sending, posting and paying. */
    val strictApprovals: Boolean = false,
    /** One tap on the mic keeps it listening, across requests, tasks, questions and silences, until it is tapped again. */
    val handsFree: Boolean = true,
    /** Milliseconds the heard words must stay unchanged before JetStream acts on them; 0 waits for the recognizer. */
    val speechSettleMs: Int = 1500,
    val keepListening: Boolean = true,
    /** Off by default: speech keeps the microphone shut while it plays and tells the user nothing the pill does not. */
    val speakReplies: Boolean = false,
    /** Off by default: the pill and the app show what JetStream is doing, not what was said or answered. */
    val showText: Boolean = false,
    /** Off sends speech to the device's default recognizer, for a device whose on-device one hears nothing. */
    val onDeviceSpeech: Boolean = true,
    /** Speech is turned into text by OpenAI and not on the device. Needs an OpenAI key. */
    val openAiSpeech: Boolean = false,
    /** A language tag for the recognizer, such as "en-NG". Empty means the device's own language. */
    val speechLanguage: String = "",
    /** Have the small model work out misheard names and words. It is told the installed apps and the names on screen. */
    val repairSpeech: Boolean = false,
    /** Lets an agent on a PC, connected by USB, use the device through JetStream's tools. */
    /** OpenAI only: faster replies at a higher price. */
    val priorityTier: Boolean = false,
    /** Asks the model about an idle sentence while the judge is still deciding whether it was a request. */
    val startWhileJudging: Boolean = true,
    val pcBridge: Boolean = false,
    val pcBridgeToken: String = "",
    val speechSorting: SpeechSorting = SpeechSorting.SMALL_MODEL,
    /** Says "On it" as soon as a spoken request is understood, while the model is still working out the first step. */
    val acknowledge: Boolean = true,
    val voiceEngine: VoiceEngine = VoiceEngine.ANDROID,
) {
    /** The profile these settings amount to, or null when they were set by hand to something else. */
    val speedProfile: SpeedProfile?
        get() = SpeedProfile.entries.firstOrNull { it.model == model && it.effort == effort && it.thinking == thinking && it.fastMode == fastMode }

    fun with(profile: SpeedProfile) = copy(model = profile.model, effort = profile.effort, thinking = profile.thinking, fastMode = profile.fastMode)

    val activeModel: String
        get() = when (provider) {
            Provider.OPENROUTER -> openRouterModel.trim().ifEmpty { Provider.OPENROUTER.defaultModel }
            Provider.OPENAI -> openAiModel.trim().ifEmpty { Provider.OPENAI.defaultModel }
            Provider.GEMINI -> geminiModel.trim().ifEmpty { Provider.GEMINI.defaultModel }
            Provider.SMARTSTUDY -> smartStudyDeployment.trim().ifEmpty { Provider.SMARTSTUDY.defaultModel }
            Provider.ANTHROPIC -> model
        }

    fun agentConfig() = AgentConfig(
        model = activeModel,
        smartStudyEndpoint = smartStudyEndpoint.trim().ifEmpty { AgentConfig.SMARTSTUDY_ENDPOINT },
        provider = provider,
        effort = effort,
        fastMode = fastMode,
        screenshotLongEdge = screenshotLongEdge,
        stepCap = stepCap,
        strictApprovals = askBeforePermanent && strictApprovals,
        askBeforeDeleting = askBeforePermanent,
        spokenReplies = speakReplies,
        quickThinking = !thinking,
        priorityTier = priorityTier,
        // With speech sorted, a real correction interrupts by itself, so nothing is held back while someone talks.
        speechHoldMs = if (speechSorting == SpeechSorting.OFF) 4000 else 0,
    )

    fun safetyPolicy() = SafetyPolicy(SafetyPolicy.parse(blockedApps))

    fun riskGate(unsure: () -> Boolean = { false }): RiskGate? {
        val sending = if (!checkUnsure) emptyList()
        else (RiskGate.parse(riskyTerms) + RiskGate.STRICT_EXTRA_TERMS + RiskGate.SENDING_TERMS).distinct()
        return when {
            !askBeforePermanent -> if (sending.isEmpty()) null else RiskGate(emptyList(), sending, unsure)
            strictApprovals -> RiskGate(RiskGate.parse(riskyTerms) + RiskGate.STRICT_EXTRA_TERMS)
            else -> RiskGate(RiskGate.parse(riskyTerms), sending, unsure)
        }
    }
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("jetstream_settings", Context.MODE_PRIVATE)
    private val secrets = context.getSharedPreferences("jetstream_secrets", Context.MODE_PRIVATE)
    private val box = KeystoreBox("jetstream_api_key")

    private val state = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> get() = state

    private val keyPresent = MutableStateFlow(secrets.contains(slot(state.value.provider)))

    /** Whether a key is saved for the provider that is selected now. */
    val hasApiKey: StateFlow<Boolean> get() = keyPresent

    fun update(transform: (AppSettings) -> AppSettings) {
        val before = state.value
        state.update(transform)
        val s = state.value
        // Which switch moved and when, so a session's log can say why it started or stopped talking or listening.
        listOf(
            "Speak replies" to (before.speakReplies to s.speakReplies), "Hands-free" to (before.handsFree to s.handsFree),
            "Keep listening" to (before.keepListening to s.keepListening), "Voice engine" to (before.voiceEngine to s.voiceEngine),
            "On-device speech" to (before.onDeviceSpeech to s.onDeviceSpeech),
            "Speech recognition by OpenAI" to (before.openAiSpeech to s.openAiSpeech),
        ).filter { it.second.first != it.second.second }.forEach { (name, change) -> Log.i("JetStream", "settings: $name ${change.first} -> ${change.second}") }
        keyPresent.value = secrets.contains(slot(s.provider))
        prefs.edit()
            .putString("engine", s.engine.name)
            .putString("provider", s.provider.name)
            .putString("openRouterModel", s.openRouterModel)
            .putString("openAiModel", s.openAiModel)
            .putString("geminiModel", s.geminiModel)
            .putString("smartStudyDeployment", s.smartStudyDeployment)
            .putString("smartStudyEndpoint", s.smartStudyEndpoint)
            .putString("model", s.model)
            .putString("effort", s.effort.name)
            .putBoolean("fastMode", s.fastMode)
            .putInt("screenshotLongEdge", s.screenshotLongEdge)
            .putInt("stepCap", s.stepCap)
            .putString("blockedApps", s.blockedApps)
            .putBoolean("askBeforePermanent", s.askBeforePermanent)
            .putBoolean("checkUnsure", s.checkUnsure)
            .putBoolean("repairSpeech", s.repairSpeech)
            .putBoolean("thinking", s.thinking)
            .putBoolean("instantCommands", s.instantCommands)
            .putBoolean("learnedShortcuts", s.learnedShortcuts)
            .putBoolean("strictApprovals", s.strictApprovals)
            .putString("riskyTerms", s.riskyTerms)
            .putBoolean(HANDS_FREE, s.handsFree)
            .putInt(PAUSE_KEY, s.speechSettleMs)
            .putBoolean("keepListening", s.keepListening)
            .putBoolean(SPEAK_REPLIES, s.speakReplies)
            .putBoolean("showText", s.showText)
            .putBoolean("onDeviceSpeech", s.onDeviceSpeech)
            .putBoolean("openAiSpeech", s.openAiSpeech)
            .putString("speechLanguage", s.speechLanguage)
            .putBoolean("pcBridge", s.pcBridge)
            .putBoolean("startWhileJudging", s.startWhileJudging)
            .putBoolean("priorityTier", s.priorityTier)
            .putString("pcBridgeToken", s.pcBridgeToken)
            .putString("speechSorting", s.speechSorting.name)
            .putBoolean("acknowledge", s.acknowledge)
            .putString("voiceEngine", s.voiceEngine.name)
            .apply()
    }

    private fun load(): AppSettings {
        val d = AppSettings()
        return AppSettings(
            engine = runCatching { Engine.valueOf(prefs.getString("engine", d.engine.name)!!) }.getOrDefault(d.engine),
            provider = runCatching { Provider.valueOf(prefs.getString("provider", d.provider.name)!!) }.getOrDefault(d.provider),
            model = prefs.getString("model", d.model)!!.takeIf { it in AgentConfig.MODELS } ?: d.model,
            openRouterModel = prefs.getString("openRouterModel", d.openRouterModel)!!,
            openAiModel = prefs.getString("openAiModel", d.openAiModel)!!,
            geminiModel = prefs.getString("geminiModel", d.geminiModel)!!,
            smartStudyDeployment = prefs.getString("smartStudyDeployment", d.smartStudyDeployment)!!,
            smartStudyEndpoint = prefs.getString("smartStudyEndpoint", d.smartStudyEndpoint)!!,
            effort = runCatching { Effort.valueOf(prefs.getString("effort", d.effort.name)!!) }.getOrDefault(d.effort),
            fastMode = prefs.getBoolean("fastMode", d.fastMode),
            thinking = prefs.getBoolean("thinking", d.thinking),
            instantCommands = prefs.getBoolean("instantCommands", d.instantCommands),
            learnedShortcuts = prefs.getBoolean("learnedShortcuts", d.learnedShortcuts),
            screenshotLongEdge = prefs.getInt("screenshotLongEdge", d.screenshotLongEdge).coerceIn(640, 2576),
            stepCap = prefs.getInt("stepCap", d.stepCap).coerceIn(5, 100),
            blockedApps = prefs.getString("blockedApps", d.blockedApps)!!,
            askBeforePermanent = prefs.getBoolean("askBeforePermanent", d.askBeforePermanent),
            checkUnsure = prefs.getBoolean("checkUnsure", d.checkUnsure),
            repairSpeech = prefs.getBoolean("repairSpeech", d.repairSpeech),
            riskyTerms = prefs.getString("riskyTerms", d.riskyTerms)!!.takeUnless { it == LEGACY_RISKY_TERMS } ?: d.riskyTerms,
            strictApprovals = prefs.getBoolean("strictApprovals", d.strictApprovals),
            handsFree = prefs.getBoolean(HANDS_FREE, d.handsFree),
            speechSettleMs = prefs.getInt(PAUSE_KEY, d.speechSettleMs).coerceIn(0, 3000),
            keepListening = prefs.getBoolean("keepListening", d.keepListening),
            speakReplies = prefs.getBoolean(SPEAK_REPLIES, d.speakReplies),
            showText = prefs.getBoolean("showText", d.showText),
            onDeviceSpeech = prefs.getBoolean("onDeviceSpeech", d.onDeviceSpeech),
            openAiSpeech = prefs.getBoolean("openAiSpeech", d.openAiSpeech),
            speechLanguage = prefs.getString("speechLanguage", d.speechLanguage) ?: d.speechLanguage,
            pcBridge = prefs.getBoolean("pcBridge", d.pcBridge),
            startWhileJudging = prefs.getBoolean("startWhileJudging", d.startWhileJudging),
            priorityTier = prefs.getBoolean("priorityTier", d.priorityTier),
            pcBridgeToken = prefs.getString("pcBridgeToken", d.pcBridgeToken)!!,
            speechSorting = runCatching { SpeechSorting.valueOf(prefs.getString("speechSorting", d.speechSorting.name)!!) }.getOrDefault(d.speechSorting),
            acknowledge = prefs.getBoolean("acknowledge", d.acknowledge),
            voiceEngine = runCatching { VoiceEngine.valueOf(prefs.getString("voiceEngine", d.voiceEngine.name)!!) }.getOrDefault(d.voiceEngine),
        )
    }

    /**
     * Each provider has its own key, so one is never sent to the other. The key is stored encrypted; see [KeystoreBox].
     */
    fun setApiKey(key: String?, provider: Provider = state.value.provider) {
        val trimmed = key?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            secrets.edit().remove(slot(provider)).apply()
        } else {
            secrets.edit().putString(slot(provider), box.seal(trimmed)).apply()
        }
        keyPresent.value = secrets.contains(slot(state.value.provider))
    }

    fun apiKey(provider: Provider = state.value.provider): String? {
        val sealed = secrets.getString(slot(provider), null) ?: return null
        return box.open(sealed) ?: null.also { Log.w("JetStream", "stored API key could not be decrypted; it must be entered again") }
    }

    private companion object {
        // Renamed when their defaults flipped, so that installs holding the old defaults pick up the new ones.
        const val SPEAK_REPLIES = "speakAloud"
        // Not "speechSettleMs": that key holds the 700 ms that was once the default and cut people off mid-sentence.
        const val PAUSE_KEY = "speechPauseMs"
        const val HANDS_FREE = "listenUntilPaused"

        /** The word list earlier versions saved as their default, which stopped before every send. */
        private val LEGACY_RISKY_TERMS = (
            listOf("send", "post", "publish", "reply all", "share", "pay", "buy", "order", "purchase", "checkout", "check out",
                "subscribe", "donate", "book now", "confirm payment", "transfer", "withdraw",
                "delete", "remove", "erase", "uninstall", "factory reset", "clear data", "submit")
            ).joinToString("\n")

        fun slot(provider: Provider) = when (provider) {
            Provider.ANTHROPIC -> "anthropic_api_key"
            Provider.OPENROUTER -> "openrouter_api_key"
            Provider.OPENAI -> "openai_api_key"
            Provider.GEMINI -> "gemini_api_key"
            Provider.SMARTSTUDY -> "smartstudy_api_key"
        }
    }
}
