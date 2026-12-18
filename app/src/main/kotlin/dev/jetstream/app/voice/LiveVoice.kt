package dev.jetstream.app.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import dev.jetstream.core.openai.GptLive
import dev.jetstream.core.openai.LiveTasks
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The GPT-Live voice engine: the microphone is streamed to OpenAI for as long as the session is
 * open and the model's speech is played back. The model decides what is a request; each one is
 * handed to [onRequest] as text, and what JetStream has to say goes back through [say].
 */
class LiveVoice(
    private val apiKey: String,
    private val onRequest: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onClosed: () -> Unit,
) {
    private val tasks = LiveTasks()
    private val playback = LinkedBlockingQueue<ByteArray>()
    private val feed = ConcurrentLinkedQueue<ByteArray>()
    @Volatile private var open = false
    @Volatile private var delegation: String? = null
    private var live: GptLive? = null

    fun start() {
        if (open) return
        open = true
        val session = GptLive.create(apiKey, object : GptLive.Listener {
            override fun onStarted(sessionId: String) {
                Log.i(TAG, "live: session started")
                thread(name = "live-mic") { record() }
            }

            override fun onAudio(pcm: ByteArray) {
                playback += pcm
            }

            override fun onHeard(text: String) = tasks.heard(text)

            override fun onDelegation(id: String) {
                delegation = id
                thread(name = "live-request") { deliver(id) }
            }

            override fun onError(message: String) {
                Log.w(TAG, "live: $message")
                onError.invoke(message)
            }

            override fun onClosed(seconds: Double?) {
                Log.i(TAG, "live: closed" + (seconds?.let { ", $it s billed" } ?: ""))
                if (open) {
                    open = false
                    onClosed.invoke()
                }
            }
        })
        live = session
        thread(name = "live-speaker") { play() }
        session.start(GptLive.INSTRUCTIONS)
    }

    /** The delegation event comes before the last words of the transcript, so give those a moment. */
    private fun deliver(id: String) {
        var request = ""
        for (attempt in 0 until 5) {
            Thread.sleep(LiveTasks.SETTLE_MS)
            request = tasks.take()
            if (request.isNotEmpty() || !open) break
        }
        Log.i(TAG, "live: request received" + if (request.isEmpty()) ", but no words came with it" else "")
        if (request.isEmpty()) live?.say(id, "JetStream did not catch that. Ask the user to say it again.")
        else onRequest(request)
    }

    /** Has the model say this in its own words: a result, a question, a problem. */
    fun say(text: String) {
        live?.say(delegation, text)
    }

    /** Plays recorded speech into the session in place of the microphone. For tests on a device with no one to talk. */
    fun inject(pcm: ByteArray) {
        var at = 0
        while (at < pcm.size) {
            val end = minOf(at + CHUNK_BYTES, pcm.size)
            feed += pcm.copyOfRange(at, end)
            at = end
        }
    }

    fun stop() {
        if (!open) return
        open = false
        live?.close()
        live = null
        playback.clear()
        onClosed()
    }

    @SuppressLint("MissingPermission")
    private fun record() {
        val minimum = AudioRecord.getMinBufferSize(GptLive.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // The voice-call source is the one Android runs its echo canceller and noise suppressor on.
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, GptLive.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, CHUNK_BYTES * 4),
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()
        val effects = recorder?.audioSessionId?.let { id ->
            listOfNotNull(
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(id)?.apply { enabled = true } else null,
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(id)?.apply { enabled = true } else null,
            )
        }.orEmpty()
        Log.i(TAG, "live: microphone ${if (recorder == null) "unavailable" else "open"}, ${effects.size} of 2 audio clean-up effects on")
        val buffer = ByteArray(CHUNK_BYTES)
        try {
            recorder?.startRecording()
            while (open) {
                val read = recorder?.read(buffer, 0, buffer.size) ?: run {
                    Thread.sleep(CHUNK_MS)
                    buffer.fill(0)
                    buffer.size
                }
                val injected = feed.poll()
                when {
                    injected != null -> live?.audio(injected)
                    read > 0 -> {
                        MicLevel.pcm(buffer, read)
                        live?.audio(buffer, read)
                    }
                }
            }
        } finally {
            effects.forEach { it.release() }
            runCatching { recorder?.stop() }
            recorder?.release()
        }
    }

    private fun play() {
        val format = AudioFormat.Builder()
            .setSampleRate(GptLive.SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(GptLive.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), CHUNK_BYTES * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            track.play()
            while (open) {
                val pcm = playback.poll(200, TimeUnit.MILLISECONDS) ?: continue
                track.write(pcm, 0, pcm.size)
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private companion object {
        const val TAG = "JetStream"
        const val CHUNK_MS = 100L
        const val CHUNK_BYTES = GptLive.SAMPLE_RATE * 2 / 10
    }
}
