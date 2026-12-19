package dev.jetstream.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import dev.jetstream.app.JetStreamApp
import dev.jetstream.app.agent.DemoScenario
import dev.jetstream.app.agent.SelfTest
import dev.jetstream.app.settings.Engine
import dev.jetstream.app.voice.Ear
import dev.jetstream.app.voice.VoiceIdentity
import dev.jetstream.core.voice.Loudness
import dev.jetstream.core.voice.VoiceMatch
import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.Effort
import dev.jetstream.core.agent.Provider
import dev.jetstream.app.service.JetStreamAccessibilityService
import dev.jetstream.app.overlay.OverlayScene
import dev.jetstream.app.overlay.motion.Signals
import dev.jetstream.core.agent.ElementFormatter
import dev.jetstream.core.screen.CoordinateMapper
import dev.jetstream.core.screen.ScreenshotSizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.jetstream.core.agent.ModelTurn
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Starts the device self-test. With `--ez custom true` it runs the tool calls in
 * `selftest-script.json` from the app's external files directory instead of the built-in script:
 * a JSON array of `{"name": "tap", "input": {"x": 10, "y": 20}}` objects, one model turn each.
 * With `--es say "some request"` it sends that request to the selected engine instead, as if typed;
 * `--ez fresh true` starts a new conversation first, and `--es model`, `--es effort`, `--ez fast`, `--ez think`, `--ez instant`,
 * `--ez shortcuts` and `--ei long_edge` change those settings first, which is how the benchmark compares them.
 * With `--es forget "some request"` it drops the learned shortcut for that request, if there is one.
 * With `--ez demo true` it runs the plan demo; `--es scenario search` picks the search demo, and
 * `--ez voice false` leaves out the plan demo's own simulated interruption so one can be sent by hand.
 * With `--es speak "don't change that one"` it plays that sentence through the speech path, as if the
 * microphone had heard it; `--ei speak_ms 1500` sets how long the speaking lasts, and `--es speaker same` or
 * `different` says whose voice it is taken to be.
 * With `--ez ear true` it records for ten seconds beside the recognizer and logs how loud each two seconds were, which
 * shows whether this device lets both of them hear. Nothing is saved.
 * With `--ez warm true` it does what opening the microphone does to get ready for a request.
 * With `--ez dump true` it logs the element list the agent would be given for the current screen.
 * With `--es live_wav request.wav` it opens a GPT-Live session and plays that file (24 kHz, 16-bit, mono, in
 * the app's external files directory) into it in place of the microphone; `--ez live_stop true` ends it.
 * With `--ez mic true` it presses the mic button, and with `--ez on_device_speech false` it switches to the default recognizer.
 * With `--ez offer true` or `false` it answers "Was that for me?" as a tap on Yes or No would.
 * With `--ez pc_bridge true` it turns the PC bridge on,
 * and with `--ez priority_tier true` OpenAI's priority tier.
 * `--ez repair_speech true` turns on the small model's repair of misheard words.
 * `--ez check_unsure true` turns on the stop before a permanent action when it is unsure what it heard.
 * With `--ez speech_languages true` it logs the languages of the on-device recognizer, and `--es speech_language en-GB` picks one.
 * With `--ez import_key true` it saves the API key found in `api-key.txt` in that directory, deletes
 * the file and selects the Claude engine; add `--es provider openrouter` for an OpenRouter key.
 * The key is never logged.
 * With `--es overlay working` (or idle, listening, resting, confirming, offer) it shows that overlay state with
 * nothing behind it, `--ef level 6` feeds the waveform a loudness in dB, and `--ez canvas true` draws the glass
 * the way Android 11 and 12 do. The next change in the real state replaces what it shows.
 */
class SelfTestReceiver : BroadcastReceiver() {
    private fun configure(context: Context, intent: Intent) {
        val store = (context.applicationContext as JetStreamApp).settings
        store.update { s ->
            s.copy(
                provider = provider(intent) ?: s.provider,
                model = intent.getStringExtra("model")?.takeIf { it in AgentConfig.MODELS } ?: s.model,
                openAiModel = intent.getStringExtra("model")?.takeIf { it in AgentConfig.OPENAI_MODELS } ?: s.openAiModel,
                effort = intent.getStringExtra("effort")?.let { name -> Effort.entries.firstOrNull { it.name.equals(name, true) } } ?: s.effort,
                fastMode = if (intent.hasExtra("fast")) intent.getBooleanExtra("fast", false) else s.fastMode,
                screenshotLongEdge = intent.getIntExtra("long_edge", s.screenshotLongEdge),
                instantCommands = if (intent.hasExtra("instant")) intent.getBooleanExtra("instant", true) else s.instantCommands,
                learnedShortcuts = if (intent.hasExtra("shortcuts")) intent.getBooleanExtra("shortcuts", true) else s.learnedShortcuts,
                speechSorting = intent.getStringExtra("sorting")?.let { n -> dev.jetstream.app.settings.SpeechSorting.entries.firstOrNull { it.name.equals(n, true) } } ?: s.speechSorting,
                voiceEngine = intent.getStringExtra("voice")?.let { n -> dev.jetstream.app.settings.VoiceEngine.entries.firstOrNull { it.name.equals(n, true) } } ?: s.voiceEngine,
                showText = if (intent.hasExtra("show_text")) intent.getBooleanExtra("show_text", false) else s.showText,
                thinking = if (intent.hasExtra("think")) intent.getBooleanExtra("think", false) else s.thinking,
                parallelAgents = if (intent.hasExtra("parallel_agents")) intent.getBooleanExtra("parallel_agents", false) else s.parallelAgents,
            )
        }
    }

    private fun previewOverlay(intent: Intent) {
        val overlay = JetStreamAccessibilityService.connected.value?.overlay ?: return
        if (intent.hasExtra("canvas")) overlay.useShader(!intent.getBooleanExtra("canvas", false))
        intent.getStringExtra("overlay")?.let { name ->
            val scene = when (name) {
                "listening" -> OverlayScene(Signals(listening = true, voiced = true), "Listening")
                "working" -> OverlayScene(Signals(busy = true, listening = true), "Working")
                "resting" -> OverlayScene(Signals(busy = true, paused = true), "Paused")
                "confirming" -> OverlayScene(Signals(busy = true, confirming = true), "Remove the saved network Home?")
                "offer" -> OverlayScene(Signals(offer = true), "", offer = "turn the lights off")
                else -> OverlayScene(Signals(), "")
            }
            overlay.render(scene)
        }
        if (intent.hasExtra("level")) overlay.level(intent.getFloatExtra("level", 0f))
    }

    private fun provider(intent: Intent): Provider? =
        intent.getStringExtra("provider")?.let { name -> Provider.entries.firstOrNull { it.name.equals(name, true) } }

    override fun onReceive(context: Context, intent: Intent) {
        val runtime = (context.applicationContext as JetStreamApp).runtime
        if (intent.getBooleanExtra("import_key", false)) {
            importKey(context, provider(intent) ?: Provider.ANTHROPIC)
            return
        }
        intent.getStringExtra("live_wav")?.let { name ->
            val wav = java.io.File(context.getExternalFilesDir(null), name).readBytes()
            runtime.startLive()?.inject(wav.copyOfRange(44, wav.size))
            return
        }
        if (intent.getBooleanExtra("live_stop", false)) {
            runtime.stop()
            return
        }
        if (intent.hasExtra("overlay") || intent.hasExtra("level") || intent.hasExtra("canvas")) {
            previewOverlay(intent)
            return
        }
        if (intent.hasExtra("offer")) {
            (context.applicationContext as JetStreamApp).runtime.answerOffer(intent.getBooleanExtra("offer", false))
            return
        }
        if (intent.hasExtra("start_while_judging")) {
            val on = intent.getBooleanExtra("start_while_judging", true)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(startWhileJudging = on) }
            return
        }
        if (intent.getBooleanExtra("speech_languages", false)) {
            val runtime = (context.applicationContext as JetStreamApp).runtime
            kotlinx.coroutines.MainScope().launch {
                val languages = runtime.speechLanguages()
                Log.i("JetStream", "speech languages on the device: ${languages?.installed ?: "not reported"}; downloadable: ${languages?.downloadable?.size ?: 0}, English among them: ${languages?.downloadable?.filter { it.startsWith("en") }}")
            }
            return
        }
        if (intent.hasExtra("speech_language")) {
            val tag = intent.getStringExtra("speech_language").orEmpty()
            (context.applicationContext as JetStreamApp).settings.update { it.copy(speechLanguage = tag) }
            return
        }
        if (intent.hasExtra("repair_speech")) {
            val on = intent.getBooleanExtra("repair_speech", false)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(repairSpeech = on) }
            return
        }
        if (intent.hasExtra("check_unsure")) {
            val on = intent.getBooleanExtra("check_unsure", false)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(checkUnsure = on) }
            return
        }
        if (intent.hasExtra("parallel_agents") && !intent.hasExtra("say") && !intent.hasExtra("warm")) {
            val on = intent.getBooleanExtra("parallel_agents", false)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(parallelAgents = on) }
            Log.i(TAG, "parallel agents: ${if (on) "enabled" else "disabled"}")
            return
        }
        if (intent.hasExtra("priority_tier")) {
            val on = intent.getBooleanExtra("priority_tier", false)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(priorityTier = on) }
            return
        }
        if (intent.hasExtra("pc_bridge")) {
            val on = intent.getBooleanExtra("pc_bridge", false)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(pcBridge = on) }
            return
        }
        if (intent.hasExtra("speak_replies")) {
            val on = intent.getBooleanExtra("speak_replies", false)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(speakReplies = on) }
            return
        }
        if (intent.hasExtra("hands_free")) {
            val on = intent.getBooleanExtra("hands_free", true)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(handsFree = on) }
            return
        }
        if (intent.hasExtra("keep_listening")) {
            val on = intent.getBooleanExtra("keep_listening", true)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(keepListening = on) }
            return
        }
        if (intent.hasExtra("openai_speech")) {
            val on = intent.getBooleanExtra("openai_speech", false)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(openAiSpeech = on) }
            return
        }
        intent.getStringExtra("hear_wav")?.let { name ->
            val wav = java.io.File(context.getExternalFilesDir(null), name).readBytes()
            val pcm = ShortArray((wav.size - 44) / 2)
            java.nio.ByteBuffer.wrap(wav, 44, pcm.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
            runtime.hearRecording(pcm)
            return
        }
        if (intent.hasExtra("on_device_speech")) {
            val on = intent.getBooleanExtra("on_device_speech", true)
            (context.applicationContext as JetStreamApp).settings.update { it.copy(onDeviceSpeech = on) }
            return
        }
        if (intent.getBooleanExtra("mic", false)) {
            runtime.micPressed()
            return
        }
        intent.getStringExtra("speak")?.let { utterance ->
            val speaker = VoiceMatch.entries.firstOrNull { it.name.equals(intent.getStringExtra("speaker"), true) } ?: VoiceMatch.UNKNOWN
            runtime.simulateSpeech(utterance, intent.getIntExtra("speak_ms", 600).toLong(), speaker)
            return
        }
        if (intent.getBooleanExtra("ear", false)) {
            testEar()
            return
        }
        if (intent.getBooleanExtra("warm", false)) {
            configure(context, intent)
            runtime.warmUp()
            return
        }
        if (intent.getBooleanExtra("dump", false)) {
            dump()
            return
        }
        intent.getStringExtra("forget")?.let { request ->
            Log.i(TAG, "shortcut forgotten: ${(context.applicationContext as JetStreamApp).shortcuts.forget(request)}")
            return
        }
        intent.getStringExtra("say")?.let { request ->
            if (intent.getBooleanExtra("fresh", false)) runtime.newConversation()
            configure(context, intent)
            Log.i(TAG, "debug request: $request")
            runtime.submit(request)
            return
        }
        if (intent.getBooleanExtra("demo", false)) {
            val scenario = if (intent.getStringExtra("scenario") == "search") DemoScenario.SEARCH else DemoScenario.PLAN
            Log.i(TAG, "debug demo $scenario started=${runtime.runDemo(scenario, intent.getBooleanExtra("voice", true))}")
            return
        }
        if (!intent.getBooleanExtra("custom", false)) {
            SelfTest.run(runtime)
            return
        }
        val script = try {
            parse(File(context.getExternalFilesDir(null), SCRIPT_FILE).readText())
        } catch (e: IOException) {
            Log.e(TAG, "SELFTEST could not read $SCRIPT_FILE", e)
            return
        } catch (e: JSONException) {
            Log.e(TAG, "SELFTEST $SCRIPT_FILE is not valid", e)
            return
        }
        SelfTest.run(runtime, script)
    }

    private fun testEar() {
        CoroutineScope(Dispatchers.Main).launch {
            val ear = Ear()
            ear.open()
            repeat(5) {
                val from = SystemClock.elapsedRealtime()
                delay(2_000)
                val heard = ear.between(from, SystemClock.elapsedRealtime())
                val what = if (heard.all { it == 0.toShort() }) "nothing but zeros: this device did not share the microphone" else VoiceIdentity.describe(Loudness.of(heard))
                Log.i(TAG, "EAR $what (${heard.size} samples)")
            }
            ear.close()
        }
    }

    private fun dump() {
        val device = JetStreamAccessibilityService.connected.value ?: return
        CoroutineScope(Dispatchers.Main).launch {
            val display = device.displaySize()
            val mapper = CoordinateMapper(ScreenshotSizer.targetSize(display, ScreenshotSizer.DEFAULT_LONG_EDGE), display)
            Log.i(TAG, "DUMP foreground ${device.currentPackage()}")
            ElementFormatter.format(device.uiTree(), mapper, 120).lineSequence().forEach { Log.i(TAG, "DUMP $it") }
        }
    }

    private fun parse(text: String): List<ModelTurn> {
        val calls = JSONArray(text)
        return (0 until calls.length()).map { i ->
            val call = calls.getJSONObject(i)
            SelfTest.step(call.getString("name"), toMap(call.optJSONObject("input") ?: JSONObject()))
        } + SelfTest.finished
    }

    private fun toMap(json: JSONObject): Map<String, Any?> =
        json.keys().asSequence().associateWith { key -> plain(json.get(key)) }

    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> toMap(value)
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        JSONObject.NULL -> null
        else -> value
    }

    private fun importKey(context: Context, provider: Provider) {
        val file = File(context.getExternalFilesDir(null), KEY_FILE)
        val key = try {
            file.readText().trim()
        } catch (e: IOException) {
            Log.w(TAG, "no key file to import")
            return
        } finally {
            file.delete()
        }
        if (key.isEmpty()) {
            Log.w(TAG, "the key file was empty")
            return
        }
        val settings = (context.applicationContext as JetStreamApp).settings
        settings.update { it.copy(engine = Engine.CLAUDE, provider = provider) }
        settings.setApiKey(key, provider)
        Log.i(TAG, "${provider.label} API key imported, Claude engine selected")
    }

    private companion object {
        const val TAG = "JetStream"
        const val SCRIPT_FILE = "selftest-script.json"
        const val KEY_FILE = "api-key.txt"
    }
}
