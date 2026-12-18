package dev.jetstream.app.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import dev.jetstream.app.BuildConfig
import dev.jetstream.core.openai.OpenAiTranscriber
import dev.jetstream.core.voice.PhraseEnd
import dev.jetstream.core.voice.QuickWords
import dev.jetstream.core.voice.UtteranceCollector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.coroutineContext

/**
 * Hears with OpenAI's transcription model. The microphone is read here and cut into utterances on the device, so
 * silence and the room never leave it: only a stretch with a voice in it is sent, once the speaker pauses.
 */
class OpenAiEars(
    private val apiKey: () -> String?,
    private val keywords: () -> List<String>,
    private val pauseMs: () -> Long,
) {
    /** [amid] when the words came out of sound that went on without a pause: music, or a room full of talk. */
    class Heard(val text: String?, val failed: Boolean = false, val missedSpeech: Boolean = false, val amid: Boolean = false)

    private val feed = ConcurrentLinkedQueue<ShortArray>()

    /** After a failure the recognizer on the device is used until this time, so a dead connection is not tried for every phrase. */
    @Volatile private var restUntil = 0L

    val usable: Boolean get() = !apiKey().isNullOrBlank() && SystemClock.elapsedRealtime() >= restUntil

    /** Plays recorded speech in place of the microphone. For tests on a device with no one to talk. */
    fun inject(pcm: ShortArray) {
        feed.clear()
        pcm.asList().chunked(FRAME).forEach { feed += it.toShortArray() }
        repeat(TAIL_FRAMES) { feed += ShortArray(FRAME) }
    }

    /** Listens for one utterance, however many pauses it has. Null text with nothing else set means nobody spoke. */
    @SuppressLint("MissingPermission")
    /**
     * While [quickLooks] says so, which is while a task runs, sound that goes on without a pause is looked at every
     * [QUICK_EVERY_MS], and at once when a voice rises over it: what the latest seconds hold goes to [onQuick], with
     * true when a voice rose. That is how a stop said over music acts before the music ends.
     */
    suspend fun listen(
        onBegin: () -> Unit,
        onReady: () -> Unit,
        onPartial: (String) -> Unit,
        onSentence: (String) -> Unit = {},
        quickLooks: () -> Boolean = { false },
        onQuick: (String, Boolean) -> Unit = { _, _ -> },
    ): Heard = withContext(Dispatchers.IO) {
        val key = apiKey() ?: return@withContext Heard(null, failed = true)
        val transcriber = OpenAiTranscriber(key)
        val base = pauseMs().coerceAtLeast(SHORTEST_HOLD_MS)
        val collector = UtteranceCollector(RATE, holdMs = base)
        val recorder = runCatching {
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minimum, FRAME * 2 * 8),
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()
        if (recorder == null && feed.isEmpty()) return@withContext Heard(null, failed = true)
        val words = keywords()
        var ahead: Deferred<Result<String>>? = null
        var checking: Deferred<Unit>? = null
        var wordless = false
        // Finished sentences found in sound that has not paused, with how much of the audio they cover, for the loop to hand on.
        val finished = java.util.concurrent.atomic.AtomicReference<Triple<Int, Int, String>?>(null)
        var passedOn = false
        var stretch = 0
        var resumes = 0
        // The words as they stood at an earlier pause, and at a later one when sound went on and no word was added.
        var settled: String? = null
        var unchanged: String? = null
        var looking: Deferred<Unit>? = null
        var risen: Deferred<Unit>? = null
        var lookedAt = 0L
        val quick = QuickWords()
        val started = SystemClock.elapsedRealtime()
        fun quickLook(pcm: ShortArray, rose: Boolean, scope: CoroutineScope): Deferred<Unit> {
            val at = collector.soundMs
            val asked = SystemClock.elapsedRealtime()
            val part = quick.current()
            return scope.async {
                runCatching { transcriber.transcribe(pcm, RATE, words) }.onSuccess { text ->
                    quick.add(part, text)
                    Log.i(TAG, "ears: quick look (%s) at %.1f s of sound, %d ms of audio, words in %d ms".format(
                        if (rose) "a voice rose" else "every ${QUICK_EVERY_MS / 1000.0} s", at / 1000.0, pcm.size * 1000 / RATE, SystemClock.elapsedRealtime() - asked,
                    ) + if (BuildConfig.DEBUG) ": \"${text.takeLast(QUICK_SHOWN)}\"" else "")
                    if (text.isNotBlank()) withContext(Dispatchers.Main) { onQuick(text, rose) }
                }
                Unit
            }
        }
        try {
            recorder?.startRecording()
            Log.i(TAG, "ears: listening, microphone ${if (recorder == null) "unavailable" else "open"}")
            withContext(Dispatchers.Main) { onReady() }
            val buffer = ShortArray(FRAME)
            while (true) {
                coroutineContext.ensureActive()
                // A recording stands in for the microphone at the microphone's pace.
                val frame = feed.poll()?.also { Thread.sleep(FRAME_MS) } ?: if (recorder == null) ShortArray(FRAME).also { Thread.sleep(FRAME_MS) } else {
                    val read = recorder.read(buffer, 0, FRAME)
                    if (read <= 0) return@withContext Heard(null, failed = true)
                    buffer.copyOf(read)
                }
                MicLevel.pcm(frame)
                val event = collector.add(frame)
                if (collector.isOpen && quickLooks()) {
                    if (risen?.isActive != true) collector.takeSurge()?.let { samples ->
                        risen = quickLook(collector.tail(samples * 1000L / RATE), rose = true, CoroutineScope(coroutineContext))
                    }
                    if (collector.soundMs >= QUICK_FROM_MS && collector.soundMs - lookedAt >= QUICK_EVERY_MS && looking?.isActive != true) {
                        lookedAt = collector.soundMs
                        looking = quickLook(collector.tail(QUICK_WINDOW_MS), rose = false, CoroutineScope(coroutineContext))
                    }
                } else if (!collector.isOpen) lookedAt = 0
                finished.getAndSet(null)?.takeIf { collector.isOpen && it.first == stretch }?.let { (_, samples, text) ->
                    Log.i(TAG, "ears: talk with no pause; passing on what was said so far and listening on")
                    collector.trim(samples)
                    quick.restart()
                    // Made of audio that included what was just passed on.
                    ahead = null
                    settled = null
                    unchanged = null
                    passedOn = true
                    withContext(Dispatchers.Main) { onSentence(text) }
                }
                // Music in a lobby or a café goes on without a pause and holds no words: it is no one speaking.
                if (wordless && collector.isOpen) {
                    Log.i(TAG, "ears: sound with no pause and no words in it; not a voice, listening again")
                    collector.drop()
                    quick.restart()
                    checking?.cancel()
                    wordless = false
                    settled = null
                    unchanged = null
                    continue
                }
                unchanged?.takeIf { collector.isOpen }?.let { text ->
                    Log.i(TAG, "ears: sound went on but no word was added; taken as over")
                    return@withContext Heard(text, amid = true)
                }
                when (event) {
                    null -> if (!collector.isOpen && SystemClock.elapsedRealtime() - started > QUIET_SESSION_MS) return@withContext Heard(null)
                    UtteranceCollector.Event.Began -> {
                        wordless = false
                        quick.restart()
                        stretch++
                        withContext(Dispatchers.Main) { onBegin() }
                    }
                    is UtteranceCollector.Event.Paused -> {
                        // Until the words so far are known, wait as for a sentence cut short: "send a message to" must not end on a slow reply.
                        collector.holdMs = base + CUT_SHORT_EXTRA_MS
                        ahead = CoroutineScope(coroutineContext).async {
                            runCatching { transcriber.transcribe(event.pcm, RATE, words) }.onFailure {
                                collector.holdMs = base
                                Log.i(TAG, "ears: the request at the pause failed (${it.message}); asking again at the end")
                            }.onSuccess { text ->
                                Log.i(TAG, "ears: words at the pause ${if (PhraseEnd.looksCutOff(text)) "stop mid-sentence; waiting longer" else "read as finished"}")
                                if (!PhraseEnd.looksCutOff(text)) collector.holdMs = base
                                if (text.isNotBlank() && sameWords(text, settled)) unchanged = text
                                settled = text.takeIf { !PhraseEnd.looksCutOff(it) }
                                if (text.isNotBlank()) withContext(Dispatchers.Main) { onPartial(text) }
                            }
                        }
                    }
                    is UtteranceCollector.Event.GoingOn -> if (checking?.isActive != true) {
                        val looked = stretch
                        // Not the whole utterance, so never used as its words: only to see whether any are still being added.
                        checking = CoroutineScope(coroutineContext).async {
                            runCatching { transcriber.transcribe(event.pcm, RATE, words) }.onSuccess { text ->
                                // A long stretch of a noisy room can come back empty while the looks at its latest seconds caught words.
                                val caught = if (text.isBlank()) quick.joined() else null
                                if (caught != null) {
                                    Log.i(TAG, "ears: sound for %.0f s with no pause and no words found in all of it, but the quick looks caught some; passing those on".format(event.pcm.size / RATE.toFloat()))
                                    finished.set(Triple(looked, event.pcm.size, caught))
                                    return@onSuccess
                                }
                                wordless = text.isBlank()
                                val still = text.isNotBlank() && sameWords(text, settled)
                                Log.i(TAG, "ears: sound for %.0f s with no pause; %s".format(event.pcm.size / RATE.toFloat(), when { text.isBlank() -> "no words in it"; still -> "no word added since the last look, taken as over"; else -> "words still coming" }))
                                if (still) unchanged = text
                                // People talking on without a break: a request among it is acted on now, not when the talk stops.
                                if (!still && text.isNotBlank() && SENTENCE_END.containsMatchIn(text) && !PhraseEnd.looksCutOff(text)) {
                                    finished.set(Triple(looked, event.pcm.size, text))
                                    return@onSuccess
                                }
                                settled = text.takeIf { !PhraseEnd.looksCutOff(it) }
                                if (text.isNotBlank()) withContext(Dispatchers.Main) { onPartial(text) }
                            }
                            Unit
                        }
                    }
                    UtteranceCollector.Event.Resumed -> {
                        resumes++
                        // The request at the pause is left to finish: its words are what the next pause is compared with.
                        ahead = null
                        collector.holdMs = base
                    }
                    is UtteranceCollector.Event.Ended -> {
                        val ended = SystemClock.elapsedRealtime()
                        // What was sent at the pause is the whole utterance if nothing was said since.
                        val result = ahead?.let { withTimeoutOrNull(ANSWER_WITHIN_MS) { it.await() } }?.takeIf { it.isSuccess }
                            ?: withTimeoutOrNull(ANSWER_WITHIN_MS) { runCatching { transcriber.transcribe(event.pcm, RATE, words) } }
                        val seconds = event.pcm.size / RATE.toFloat()
                        val text = result?.getOrNull()?.let { first ->
                            if (first.isNotBlank() || seconds < ASK_AGAIN_FROM_S || passedOn) return@let first
                            // Asked once more without naming the language, which the model may hold quiet speech against.
                            val again = withTimeoutOrNull(ANSWER_WITHIN_MS) { runCatching { transcriber.transcribe(event.pcm, RATE, words, language = null) } }?.getOrNull().orEmpty()
                            Log.i(TAG, "ears: no words for %.1f s of speech at voice %.0f dB; asked again, %s".format(seconds, collector.speakerDb, if (again.isBlank()) "still none" else "got words"))
                            again
                        }
                        val caught = if (text?.isBlank() != false) quick.joined() else null
                        if (caught != null) {
                            Log.i(TAG, "ears: %.1f s of speech with no words found in all of it; the quick looks caught some".format(seconds))
                            return@withContext Heard(caught, amid = true)
                        }
                        if (text == null) {
                            restUntil = SystemClock.elapsedRealtime() + REST_MS
                            Log.w(TAG, "ears: OpenAI gave no text for %.1f s of speech (%s); on-device for a while".format(seconds, result?.exceptionOrNull()?.message ?: "too slow"))
                            return@withContext Heard(null, failed = true, missedSpeech = true)
                        }
                        Log.i(
                            TAG,
                            "ears: %.1f s of speech, text %d ms after it was taken as over; went on %d times after a pause; voice %.0f dB, room %.0f dB, %d ms of quieter sound not counted"
                                .format(seconds, SystemClock.elapsedRealtime() - ended, resumes, collector.speakerDb, collector.roomDb, collector.passedOverMs),
                        )
                        return@withContext Heard(text.takeIf { it.isNotBlank() }, missedSpeech = text.isBlank() && !passedOn, amid = passedOn || seconds * 1000 >= LONGEST_MS - 200)
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Heard(null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            Log.i(TAG, "ears: listening stopped from outside after ${SystemClock.elapsedRealtime() - started} ms" + if (collector.isOpen) ", mid-utterance" else "")
            throw e
        } finally {
            ahead?.cancel()
            checking?.cancel()
            looking?.cancel()
            risen?.cancel()
            runCatching { recorder?.stop() }
            recorder?.release()
        }
    }

    private fun sameWords(text: String, earlier: String?): Boolean {
        fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }
        return earlier != null && words(text) == words(earlier)
    }

    private companion object {
        const val TAG = "JetStream"
        const val RATE = 16_000
        const val FRAME_MS = 20L
        const val FRAME = 320
        const val TAIL_FRAMES = 200
        const val SHORTEST_HOLD_MS = 1_200L
        const val CUT_SHORT_EXTRA_MS = 1_500L
        const val QUIET_SESSION_MS = 30_000L
        const val ANSWER_WITHIN_MS = 6_000L
        const val ASK_AGAIN_FROM_S = 2.0f
        val SENTENCE_END = Regex("[.?!][\"')\\]]*\\s*$")
        const val REST_MS = 60_000L
        const val LONGEST_MS = 30_000L
        const val QUICK_FROM_MS = 1_500L
        const val QUICK_EVERY_MS = 1_000L
        const val QUICK_WINDOW_MS = 2_000L
        private const val QUICK_SHOWN = 80
    }
}
