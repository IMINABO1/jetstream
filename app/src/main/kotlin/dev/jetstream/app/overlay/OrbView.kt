package dev.jetstream.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.SystemClock
import android.view.View
import dev.jetstream.app.R
import dev.jetstream.app.voice.MicLevel
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** JetStream's presence on screen: a small glowing orb whose colour and motion say what it is doing. */
class OrbView(context: Context) : View(context) {
    enum class Mode { IDLE, LISTENING, THINKING, ACTING, ASKING, PAUSED, ALERT }

    var mode = Mode.IDLE
        set(value) {
            if (field == value) return
            field = value
            target = palette(value)
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val radius = 15f * density
    private val started = SystemClock.uptimeMillis()
    private val mic = context.getDrawable(R.drawable.ic_mic)!!.mutate()
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private var shown = palette(Mode.IDLE).copyOf()
    private var target = shown.copyOf()
    private var level = 0f
    private val location = IntArray(2)

    fun centerOnScreen(): PointF? {
        if (!isAttachedToWindow || width == 0) return null
        getLocationOnScreen(location)
        return PointF(location[0] + width / 2f, location[1] + height / 2f)
    }

    override fun onDraw(canvas: Canvas) {
        val t = (SystemClock.uptimeMillis() - started) / 1000f
        val cx = width / 2f
        val cy = height / 2f
        for (i in shown.indices) shown[i] = blend(shown[i], target[i], COLOUR_EASE)
        val (light, mid, dark) = shown.toList()

        val listening = mode == Mode.LISTENING
        level += ((if (listening) MicLevel.current() else 0f) - level) * LEVEL_EASE
        val breathe = 0.5f + 0.5f * sin(t * 2f * PI.toFloat() / BREATH_S)
        val swell = when (mode) {
            Mode.IDLE, Mode.PAUSED -> 0.12f * breathe
            Mode.LISTENING -> 0.1f * breathe + 0.9f * level
            Mode.ASKING, Mode.ALERT -> 0.25f * breathe
            else -> 0.18f + 0.1f * sin(t * 5f)
        }
        val glowRadius = (radius * (1.4f + swell)).coerceAtMost(minOf(cx, cy))
        glow.shader = RadialGradient(
            cx, cy, glowRadius,
            intArrayOf(withAlpha(mid, if (mode == Mode.IDLE) 90 else 150), withAlpha(mid, 0)),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, glowRadius, glow)

        val spinning = mode == Mode.THINKING || mode == Mode.ACTING
        val angle = if (spinning) t * 2f * PI.toFloat() / SPIN_S else -2.3f
        val r = radius * (1f + 0.12f * level)
        val hx = cx + r * 0.38f * cos(angle)
        val hy = cy + r * 0.38f * sin(angle)
        body.shader = RadialGradient(hx, hy, r * 1.6f, intArrayOf(light, mid, dark), floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP)
        body.alpha = when (mode) {
            Mode.IDLE -> 215
            Mode.ASKING -> (200 + 55 * breathe).toInt()
            else -> 255
        }
        canvas.drawCircle(cx, cy, r, body)

        if (spinning) {
            canvas.save()
            canvas.rotate(t * 360f / RING_S, cx, cy)
            halo.shader = SweepGradient(cx, cy, intArrayOf(withAlpha(light, 0), withAlpha(light, 230)), floatArrayOf(0f, 0.75f))
            val ring = r + 4.5f * density
            canvas.drawArc(cx - ring, cy - ring, cx + ring, cy + ring, 0f, 270f, false, halo)
            canvas.restore()
        }

        when (mode) {
            Mode.IDLE -> {
                val half = (8f * density).toInt()
                mic.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
                mic.alpha = 220
                mic.draw(canvas)
            }
            Mode.PAUSED -> {
                val w = 2.5f * density
                val h = 7f * density
                canvas.drawRoundRect(cx - 2.2f * w, cy - h, cx - 0.6f * w, cy + h, w, w, glyph)
                canvas.drawRoundRect(cx + 0.6f * w, cy - h, cx + 2.2f * w, cy + h, w, w, glyph)
            }
            else -> Unit
        }

        if (alpha > 0f) {
            if (mode == Mode.IDLE || mode == Mode.PAUSED) postInvalidateDelayed(IDLE_FRAME_MS) else postInvalidateOnAnimation()
        }
    }

    private fun palette(mode: Mode): IntArray = when (mode) {
        Mode.ASKING -> intArrayOf(0xFFFFF7D6.toInt(), 0xFFFBBF24.toInt(), 0xFFEA580C.toInt())
        Mode.ALERT -> intArrayOf(0xFFFFE4E6.toInt(), 0xFFF87171.toInt(), 0xFFB91C1C.toInt())
        Mode.PAUSED -> intArrayOf(0xFFE2E8F0.toInt(), 0xFF94A3B8.toInt(), 0xFF475569.toInt())
        else -> intArrayOf(0xFFE0F7FF.toInt(), ORB_CYAN, ORB_VIOLET)
    }

    companion object {
        const val ORB_CYAN = 0xFF38BDF8.toInt()
        const val ORB_VIOLET = 0xFF7C3AED.toInt()
        const val TRAIL_VIOLET = 0xFFA78BFA.toInt()
        private const val BREATH_S = 3.2f
        private const val SPIN_S = 1.6f
        private const val RING_S = 1.1f
        private const val COLOUR_EASE = 0.15f
        private const val LEVEL_EASE = 0.3f
        private const val IDLE_FRAME_MS = 50L

        fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

        private fun blend(from: Int, to: Int, f: Float): Int {
            if (from == to) return to
            fun ch(shift: Int): Int {
                val a = (from shr shift) and 0xFF
                val b = (to shr shift) and 0xFF
                val v = a + ((b - a) * f).toInt()
                return (if (v == a && a != b) a + if (b > a) 1 else -1 else v) shl shift
            }
            return ch(24) or ch(16) or ch(8) or ch(0)
        }
    }
}
