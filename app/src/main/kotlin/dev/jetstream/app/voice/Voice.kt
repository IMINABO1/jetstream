package dev.jetstream.app.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dev.jetstream.app.BuildConfig
import dev.jetstream.core.voice.PhraseEnd
import dev.jetstream.core.voice.ListeningWatch
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** One finished phrase: the recognizer's best [text], every reading it offered, best first, and how sure it was of the best, 0 to 1. */
/** [draft] when the recognizer never gave its finished result and its last draft was taken. */
data class Recognized(val text: String, val alternatives: List<String>, val confidence: Float?, val draft: Boolean = false)

data class Languages(val installed: List<String>, val downloadable: List<String>)

/**
 * [settleMs] is how long the words on screen must stay unchanged before they are taken as the
 * whole sentence, without waiting for the recognizer to decide the user has stopped. 0 waits for it.
 */
class VoiceInput(
    private val context: Context,
    private val preferOnDevice: () -> Boolean = { true },
    /** A language tag such as "en-NG"; empty leaves the choice to the recognizer, which takes the device's language. */
    private val language: () -> String = { "" },
    /** Words the recognizer should expect: app names, names on screen, the wake phrase. Recognizers are free to ignore them. */
    private val hints: () -> List<String> = { emptyList() },
    private val settleMs: () -> Long = { 0 },
    /** A recognizer in the cloud the user has chosen, or null. When it fails, the device's own takes over. */
    private val cloud: () -> OpenAiEars? = { null },
    private val onCloudFailed: () -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())

    /** The last finished phrase with everything the recognizer said about it. Set just before the phrase is handed on. */
    var lastHeard: Recognized? = null
        private set

    val available: Boolean get() = SpeechRecognizer.isRecognitionAvailable(context) || onDevice || cloud()?.usable == true

    /** Whether the next phrase goes to the cloud recognizer. */
    val usingCloud: Boolean get() = cloud()?.usable == true

    private val onDevice: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && preferOnDevice() && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** The on-device recognizer exists on many devices without its language model installed. */
    private var onDeviceUnusable = false

    /** Set when the last [listen] failed because no recognizer on the device can handle the language. */
    var languageUnavailable = false
        private set

    /** True when the last [listen] ended because the recognizer was refused, failed or hung, not because nobody spoke. */
    var troubled = false
        private set

    /** True when the last session heard a voice for a while and the recognizer made no words of it. */
    var missedSpeech = false
        private set

    /** True when the last utterance came out of sound that went on without a pause, such as music. */
    var lastAmid = false
        private set

    /**
     * Listens for one utterance. Returns null on silence, an error, or when nothing was understood. [quickLooks] and
     * [onQuick] reach OpenAI's recognizer only: see [OpenAiEars.listen].
     */
    suspend fun listen(
        onBegin: () -> Unit = {},
        onReady: () -> Unit = {},
        onSentence: (String) -> Unit = {},
        quickLooks: () -> Boolean = { false },
        onQuick: (String, Boolean) -> Unit = { _, _ -> },
        onPartial: (String) -> Unit,
    ): String? = withContext(Dispatchers.Main) {
        languageUnavailable = false
        lastAmid = false
        if (!available) return@withContext null
        cloud()?.takeIf { it.usable }?.let { ears ->
            val heard = ears.listen(onBegin, onReady, onPartial, onSentence, quickLooks, onQuick)
            lastAmid = heard.amid
            missedSpeech = heard.missedSpeech
            troubled = false
            if (!heard.failed) {
                heard.text?.let { lastHeard = Recognized(it, listOf(it), null) }
                return@withContext heard.text
            }
            onCloudFailed()
            return@withContext null
        }
        val useOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && onDevice && !onDeviceUnusable
        val (heard, error) = listenOnce(useOnDevice, onBegin, onPartial, onReady = onReady)
        troubled = heard == null && error !in QUIET_ERRORS
        if (error !in LANGUAGE_ERRORS) return@withContext heard
        if (useOnDevice) {
            onDeviceUnusable = true
            if (SpeechRecognizer.isRecognitionAvailable(context)) {
                Log.i(TAG, "on-device speech recognition has no language model; using the default recognizer")
                val (retried, retryError) = listenOnce(onDevice = false, onBegin, onPartial, onReady = onReady)
                languageUnavailable = retryError in LANGUAGE_ERRORS
                return@withContext retried
            }
        }
        languageUnavailable = true
        null
    }

    /** A recognizer that rejected a segmented session once is not asked again. */
    private var segmentedUnusable = false

    /**
     * Listens for as long as the recognizer will: each finished phrase goes to [onFinal], and the
     * call returns when the session ends, so the caller starts it again. On Android 13 and later
     * the on-device recognizer is asked for one long session cut at pauses; everywhere else, and
     * when that is refused, this is a single utterance.
     */
    suspend fun listenContinuously(
        onBegin: () -> Unit,
        onPartial: (String) -> Unit,
        quickLooks: () -> Boolean = { false },
        onQuick: (String, Boolean) -> Unit = { _, _ -> },
        onSentence: (String) -> Unit = {},
        onFinal: (String) -> Unit,
    ) {
        val segmented = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && onDevice && !onDeviceUnusable && !segmentedUnusable && !usingCloud
        if (!segmented) {
            listen(onBegin, onSentence = onSentence, quickLooks = quickLooks, onQuick = onQuick, onPartial = onPartial)?.let(onFinal)
            return
        }
        val (last, error) = withContext(Dispatchers.Main) { listenOnce(onDevice = true, onBegin, onPartial, onSegment = onFinal) }
        last?.let(onFinal)
        when (error) {
            null, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Unit
            in LANGUAGE_ERRORS -> onDeviceUnusable = true
            else -> {
                Log.i(TAG, "segmented speech recognition failed (error $error); listening one phrase at a time")
                segmentedUnusable = true
            }
        }
    }

    private suspend fun listenOnce(
        onDevice: Boolean,
        onBegin: () -> Unit,
        onPartial: (String) -> Unit,
        onSegment: ((String) -> Unit)? = null,
        onReady: () -> Unit = {},
    ): Pair<String?, Int?> {
        val recognizer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && onDevice) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        val settle = settleMs().takeIf { onSegment == null } ?: 0
        var began = 0L
        var lastWord = 0L
        var latest = ""
        var early: Runnable? = null
        var watch: Runnable? = null
        val started = SystemClock.elapsedRealtime()
        var ready = 0L
        var lastSign = started
        var loudest = Float.NEGATIVE_INFINITY
        var quietest = Float.POSITIVE_INFINITY
        var lastVoiced = 0L
        var voicedMs = 0L
        var lastLevel = 0L
        missedSpeech = false
        try {
            return suspendCancellableCoroutine { continuation ->
                fun finish(text: String?, error: Int? = null, how: String = "recognizer") {
                    early?.let(main::removeCallbacks)
                    watch?.let(main::removeCallbacks)
                    if (!continuation.isActive) return
                    val now = SystemClock.elapsedRealtime()
                    // Tells a microphone that delivered silence from one nobody spoke into.
                    Log.i(TAG, "voice: session of ${now - started} ms, " + (if (ready == 0L) "never ready" else "ready after ${ready - started} ms") +
                        ", loudest ${if (loudest.isFinite()) "%.1f dB, quietest %.1f dB".format(loudest, quietest) else "not reported"}, " +
                        (if (began == 0L) "no speech detected" else "speech detected") + ", ended by $how" + (error?.let { " (error $it)" } ?: "") +
                        (if (onDevice) ", on-device" else ", default") + " recognizer")
                    if (text != null && began != 0L) {
                        // The wait after the last word is the part of voice latency that settings can change.
                        Log.i(TAG, "voice: speech ${now - began} ms, end-of-speech wait ${now - lastWord} ms, ended by $how, " +
                            (if (onDevice) "on-device" else "default") + " recognizer")
                    }
                    if (text.isNullOrBlank() && error in QUIET_ERRORS && voicedMs >= MISSED_AFTER_MS) {
                        missedSpeech = true
                        Log.i(TAG, "voice: a voice for $voicedMs ms and no words from the recognizer")
                    }
                    continuation.resume(text?.trim()?.takeIf { it.isNotEmpty() } to error)
                }
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle) {
                        val heard = recognized(results)
                        // A draft that the recognizer then changed is the part of a rough transcript that waiting for it avoids.
                        if (heard != null && latest.isNotBlank()) Log.i(TAG, "voice: finished result ${if (heard.text.trim() == latest.trim()) "same as" else "differs from"} the last draft")
                        lastHeard = heard
                        finish(heard?.text)
                    }
                    override fun onError(error: Int) {
                        Log.i(TAG, "speech recognizer error $error" + if (onDevice) " (on-device)" else "")
                        finish(null, error)
                    }
                    override fun onPartialResults(partialResults: Bundle) {
                        lastSign = SystemClock.elapsedRealtime()
                        val partial = best(partialResults)?.takeIf { it.isNotBlank() } ?: return
                        onPartial(partial)
                        if (partial == latest) return
                        latest = partial
                        lastWord = SystemClock.elapsedRealtime()
                        if (settle <= 0) return
                        early?.let(main::removeCallbacks)
                        early = object : Runnable {
                            override fun run() {
                                // Unchanged words do not mean the speaker has stopped: the recognizer runs behind the voice.
                                val wait = PhraseEnd.waitMs(SystemClock.elapsedRealtime(), lastWord, lastVoiced, settle)
                                if (wait > 0) {
                                    main.postDelayed(this, wait)
                                    return
                                }
                                // The finished result corrects the draft, so it is asked for and briefly waited on before the draft is taken.
                                recognizer.stopListening()
                                early = Runnable {
                                    lastHeard = Recognized(latest, listOf(latest), null, draft = true)
                                    finish(latest, how = "a pause of $settle ms, and no finished result in $FINAL_WAIT_MS ms")
                                }.also { main.postDelayed(it, FINAL_WAIT_MS) }
                            }
                        }.also { main.postDelayed(it, settle) }
                    }
                    override fun onSegmentResults(segmentResults: Bundle) {
                        val heard = recognized(segmentResults)?.takeIf { it.text.isNotBlank() } ?: return
                        lastHeard = heard
                        onSegment?.invoke(heard.text.trim())
                    }
                    override fun onEndOfSegmentedSession() = finish(null)
                    override fun onReadyForSpeech(params: Bundle?) {
                        ready = SystemClock.elapsedRealtime()
                        onReady()
                    }
                    override fun onBeginningOfSpeech() {
                        began = SystemClock.elapsedRealtime()
                        lastWord = began
                        lastSign = began
                        // Some recognizers skip onReadyForSpeech.
                        if (ready == 0L) {
                            ready = began
                            onReady()
                        }
                        onBegin()
                    }
                    override fun onRmsChanged(rmsdB: Float) {
                        MicLevel.recognizer(rmsdB)
                        lastSign = SystemClock.elapsedRealtime()
                        if (rmsdB > loudest) loudest = rmsdB
                        if (rmsdB < quietest) quietest = rmsdB
                        if (PhraseEnd.voiced(rmsdB, quietest, loudest)) {
                            if (lastLevel != 0L) voicedMs += (lastSign - lastLevel).coerceAtMost(LEVEL_GAP_MS)
                            lastVoiced = lastSign
                        }
                        lastLevel = lastSign
                        if (ready == 0L) {
                            ready = lastSign
                            onReady()
                        }
                    }
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() {
                        lastSign = SystemClock.elapsedRealtime()
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, ALTERNATIVES)
                language().takeIf { it.isNotBlank() }?.let { intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    hints().filter { it.isNotBlank() }.distinct().take(MAX_HINTS).takeIf { it.isNotEmpty() }
                        ?.let { intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(it)) }
                }
                if (onSegment == null) {
                    // Recognizers are free to ignore these. One that honours them must not end a phrase sooner than the pause the user chose.
                    val silence = maxOf(SILENCE_MS, settle)
                    intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
                        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
                }
                if (onSegment != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
                        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SEGMENT_SILENCE_MS)
                }
                continuation.invokeOnCancellation {
                    early?.let(main::removeCallbacks)
                    watch?.let(main::removeCallbacks)
                    recognizer.cancel()
                }
                watch = object : Runnable {
                    override fun run() {
                        val why = ListeningWatch.stalled(SystemClock.elapsedRealtime(), started, ready, began, lastSign, longSession = onSegment != null)
                        if (why == null) {
                            main.postDelayed(this, WATCH_EVERY_MS)
                            return
                        }
                        Log.w(TAG, "voice: recognizer hung ($why) ${SystemClock.elapsedRealtime() - started} ms into the session; starting another")
                        recognizer.cancel()
                        finish(latest.takeIf { it.isNotBlank() }, HUNG, "the watchdog")
                    }
                }.also { main.postDelayed(it, WATCH_EVERY_MS) }
                recognizer.startListening(intent)
            }
        } finally {
            recognizer.destroy()
        }
    }

    private fun best(bundle: Bundle): String? =
        bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

    private fun recognized(bundle: Bundle): Recognized? {
        val all = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.filter { it.isNotBlank() }.orEmpty()
        val text = all.firstOrNull() ?: return null
        // Recognizers report -1 when they have no confidence to give, and the on-device one reports 0 for every phrase.
        val confidence = bundle.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull()?.takeIf { it > 0f }
        Log.i(TAG, "voice: ${all.size} alternative${if (all.size == 1) "" else "s"}, confidence ${confidence?.let { "%.2f".format(it) } ?: "not given"}")
        if (BuildConfig.DEBUG && all.size > 1) Log.i(TAG, "voice: other readings: " + all.drop(1).joinToString(" | "))
        return Recognized(text, all.distinct(), confidence)
    }

    /** The on-device languages of the recognizer: those ready to use, and those it would first have to download. */
    suspend fun languages(): Languages? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return null
        return withContext(Dispatchers.Main) {
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            try {
                kotlinx.coroutines.withTimeoutOrNull(LANGUAGES_WITHIN_MS) {
                    suspendCancellableCoroutine { continuation ->
                        recognizer.checkRecognitionSupport(
                            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), context.mainExecutor,
                            object : android.speech.RecognitionSupportCallback {
                                override fun onSupportResult(support: android.speech.RecognitionSupport) {
                                    if (continuation.isActive) continuation.resume(
                                        Languages(support.installedOnDeviceLanguages.sorted(), (support.supportedOnDeviceLanguages - support.installedOnDeviceLanguages.toSet()).sorted()),
                                    )
                                }
                                override fun onError(error: Int) {
                                    if (continuation.isActive) continuation.resume(null)
                                }
                            },
                        )
                    }
                }
            } finally {
                recognizer.destroy()
            }
        }
    }

    /** Asks the recognizer to fetch [tag]; it shows its own download prompt where it needs one. */
    fun download(tag: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer.triggerModelDownload(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag))
        main.postDelayed(recognizer::destroy, LANGUAGES_WITHIN_MS)
    }

    private companion object {
        const val TAG = "JetStream"

        /** ERROR_LANGUAGE_NOT_SUPPORTED and ERROR_LANGUAGE_UNAVAILABLE. */
        val LANGUAGE_ERRORS = setOf(12, 13)
        val QUIET_ERRORS = setOf(null, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        const val HUNG = -1
        const val WATCH_EVERY_MS = 500L
        const val ALTERNATIVES = 5
        const val MAX_HINTS = 100
        const val FINAL_WAIT_MS = 500L
        const val MISSED_AFTER_MS = 500L
        const val LEVEL_GAP_MS = 200L
        const val LANGUAGES_WITHIN_MS = 4000L
        const val SEGMENT_SILENCE_MS = 1200L
        const val SILENCE_MS = 600L
    }
}

class VoiceOutput(context: Context) {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val ready = CompletableDeferred<Boolean>()
    private var counter = 0

    private val tts = TextToSpeech(context.applicationContext) { status ->
        Log.i(TAG, "text-to-speech " + if (status == TextToSpeech.SUCCESS) "ready" else "failed to start (status $status)")
        ready.complete(status == TextToSpeech.SUCCESS)
    }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {
                Log.i(TAG, "speech started ($utteranceId)")
            }
            override fun onDone(utteranceId: String) {
                Log.i(TAG, "speech finished ($utteranceId)")
                done(utteranceId)
            }
            override fun onStop(utteranceId: String, interrupted: Boolean) = done(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) = done(utteranceId)
            override fun onError(utteranceId: String, errorCode: Int) {
                Log.w(TAG, "speech failed ($utteranceId, error $errorCode)")
                done(utteranceId)
            }
        })
    }

    private fun done(id: String) {
        pending.remove(id)?.complete(Unit)
    }

    /** Speaks [text] and returns once it has been said, stopped, or could not be spoken. */
    suspend fun speak(text: String) {
        if (text.isBlank() || !ready.await()) return
        val id = "jetstream-${counter++}"
        val finished = CompletableDeferred<Unit>()
        pending[id] = finished
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
            pending.remove(id)
            return
        }
        try {
            finished.await()
        } finally {
            pending.remove(id)
        }
    }

    private companion object {
        const val TAG = "JetStream"
    }

    fun stop() {
        tts.stop()
        pending.values.forEach { it.complete(Unit) }
        pending.clear()
    }
}
