package dev.jetstream.app.voice

import android.os.SystemClock
import kotlin.math.log10
import kotlin.math.sqrt

/** How loud the microphone is right now, 0 to 1, for the orb to swell with. Any listening path may report it. */
object MicLevel {
    @Volatile
    private var level = 0f

    @Volatile
    private var at = 0L

    /** Fades to nothing when no path has reported for a moment, so a closed microphone leaves the orb still. */
    fun current(): Float = if (SystemClock.uptimeMillis() - at > STALE_MS) 0f else level

    /** The recognizer's own figure, which runs from about -2 dB in a quiet room to about 10 for a raised voice. */
    fun recognizer(rmsdB: Float) = set((rmsdB - RECOGNIZER_FLOOR) / (RECOGNIZER_TOP - RECOGNIZER_FLOOR))

    fun pcm(samples: ShortArray, count: Int = samples.size) {
        if (count <= 0) return
        var sum = 0.0
        for (i in 0 until count) sum += samples[i].toDouble() * samples[i]
        fromRms(sqrt(sum / count))
    }

    /** 16-bit little-endian samples. */
    fun pcm(bytes: ByteArray, count: Int = bytes.size) {
        val samples = count / 2
        if (samples <= 0) return
        var sum = 0.0
        for (i in 0 until samples) {
            val s = (bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)
            sum += s.toDouble() * s
        }
        fromRms(sqrt(sum / samples))
    }

    private fun fromRms(rms: Double) {
        val dbfs = if (rms < 1.0) PCM_FLOOR else 20 * log10(rms / Short.MAX_VALUE).toFloat()
        set((dbfs - PCM_FLOOR) / (PCM_TOP - PCM_FLOOR))
    }

    private fun set(value: Float) {
        level = value.coerceIn(0f, 1f)
        at = SystemClock.uptimeMillis()
    }

    private const val STALE_MS = 400L
    private const val RECOGNIZER_FLOOR = 0f
    private const val RECOGNIZER_TOP = 10f
    private const val PCM_FLOOR = -50f
    private const val PCM_TOP = -15f
}
