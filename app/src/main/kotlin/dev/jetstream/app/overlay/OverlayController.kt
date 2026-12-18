package dev.jetstream.app.overlay

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.jetstream.app.agent.Phase
import dev.jetstream.app.agent.RuntimeState
import dev.jetstream.core.gesture.Bounds
import dev.jetstream.core.gesture.Gesture
import dev.jetstream.core.gesture.Point
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * The orb with its caption, the rows that ask the user something, the plan checklist, and the full-screen contrail
 * layer. All are accessibility overlays, so they need no extra permission and disappear with the service.
 */
class OverlayController(
    private val service: AccessibilityService,
    private val onMic: () -> Unit,
    private val onStop: () -> Unit,
    private val onConfirm: (Boolean) -> Unit,
    private val onOffer: (Boolean) -> Unit,
) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()

    private val orb = OrbView(service).apply {
        contentDescription = "Talk to JetStream"
        isClickable = true
        setOnClickListener { onMic() }
    }
    private val contrail = ContrailView(service) { orb.centerOnScreen() }

    private val captionText = TextView(service).apply {
        setTextColor(TEXT)
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = dp(260)
    }
    private val stop = ImageView(service).apply {
        contentDescription = "Stop JetStream"
        scaleType = ImageView.ScaleType.CENTER
        setImageDrawable(GradientDrawable().apply {
            cornerRadius = dp(3).toFloat()
            setColor(0xFFFFFFFF.toInt())
            setSize(dp(12), dp(12))
        })
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(STOP_RED)
        }
        visibility = View.GONE
        setOnClickListener { onStop() }
    }
    private val deny = choice("Deny", 0xFF475569.toInt()) { onConfirm(false) }
    private val allow = choice("Allow", 0xFF16A34A.toInt()) { onConfirm(true) }
    private val choices = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        visibility = View.GONE
        addView(deny, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        addView(allow, LinearLayout.LayoutParams(0, dp(48), 1f))
    }
    private val caption = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        background = card(dp(22))
        setPadding(dp(14), dp(6), dp(6), dp(6))
        elevation = dp(4).toFloat()
        visibility = View.GONE
        val line = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(32)
            addView(captionText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(stop, LinearLayout.LayoutParams(dp(36), dp(36)))
        }
        addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(choices, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    }
    private val head = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(orb, LinearLayout.LayoutParams(dp(ORB_DP), dp(ORB_DP)))
        addView(caption, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = -dp(8) })
    }

    private val plan = TextView(service).apply {
        setTextColor(TEXT)
        textSize = 15f
        setLineSpacing(dp(3).toFloat(), 1f)
        background = card(dp(18))
        setPadding(dp(16), dp(10), dp(16), dp(10))
        maxWidth = dp(360)
        visibility = View.GONE
    }
    private val offered = TextView(service).apply {
        setTextColor(TEXT)
        textSize = 15f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = dp(260)
    }

    /** A row of its own, so that it never takes the place of STOP. */
    private val offer = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = card(dp(28))
        setPadding(dp(16), dp(8), dp(8), dp(8))
        visibility = View.GONE
        val words = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(service).apply {
                text = "Was that for me?"
                setTextColor(MUTED)
                textSize = 12f
            })
            addView(offered)
        }
        addView(words, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(16) })
        val no = choice("No", 0xFF475569.toInt(), "No, ignore it") { onOffer(false) }
        addView(no, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(8) })
        val yes = choice("Yes", 0xFF2563EB.toInt(), "Yes, do it") { onOffer(true) }
        addView(yes, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)))
    }
    private val panel = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        addView(head, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val under = dp(ORB_DP - 8)
        addView(
            offer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                marginStart = under
            },
        )
        addView(
            plan,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
                marginStart = under
            },
        )
    }

    private val panelParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        PANEL_FLAGS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = dp(12)
        y = dp(88)
    }

    private val contrailParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private var attached = false
    private var handOff: String? = null
    private var last: RuntimeState? = null

    fun attach() {
        if (attached) return
        installDrag()
        windowManager.addView(contrail, contrailParams)
        windowManager.addView(panel, panelParams)
        attached = true
    }

    fun detach() {
        if (!attached) return
        windowManager.removeView(panel)
        windowManager.removeView(contrail)
        attached = false
    }

    /** While a confirmation waits, Allow and Deny take the place of STOP and the orb takes no taps, so neither is hit by mistake. */
    fun render(s: RuntimeState) {
        last = s
        val confirming = s.confirming != null
        val listening = s.phase == Phase.LISTENING || s.hearing
        orb.mode = when {
            confirming || s.phase == Phase.ASKING || s.offer != null || handOff != null -> OrbView.Mode.ASKING
            s.alert != null && !s.busy -> OrbView.Mode.ALERT
            s.paused -> OrbView.Mode.PAUSED
            s.phase == Phase.THINKING -> OrbView.Mode.THINKING
            s.busy || s.remote -> OrbView.Mode.ACTING
            listening -> OrbView.Mode.LISTENING
            else -> OrbView.Mode.IDLE
        }
        orb.isClickable = !confirming
        orb.contentDescription = if (listening && !s.busy) "Stop listening" else "Talk to JetStream"

        val text = if (confirming) s.pillText else handOff ?: s.pillText
        val asking = confirming || s.phase == Phase.ASKING || handOff != null
        captionText.maxLines = if (asking || s.answer != null || s.alert != null) 4 else 1
        captionText.text = text
        stop.visibility = if (s.busy && !confirming) View.VISIBLE else View.GONE
        choices.visibility = if (confirming) View.VISIBLE else View.GONE
        showCaption(text.isNotBlank() || confirming || stop.visibility == View.VISIBLE)

        val steps = if (s.showText) s.plan else emptyList()
        plan.text = steps.joinToString("\n")
        plan.visibility = if (steps.isEmpty()) View.GONE else View.VISIBLE
        s.offer?.let { offered.text = it }
        offer.visibility = if (s.offer == null) View.GONE else View.VISIBLE
    }

    fun showTouches(gesture: Gesture) = contrail.show(gesture)

    /** A press made through the accessibility tree rather than a gesture still deserves a mark where it landed. */
    fun showPress(at: Point) = contrail.press(at)

    /** Rings the place the user is asked to tap, until called with null. It takes no touches itself. */
    fun showSpot(text: String?, spot: Bounds?) {
        handOff = text
        contrail.spot(if (text == null) null else spot)
        last?.let(::render)
    }

    /** While the agent's finger is down the panel must not swallow the touch. */
    fun setPassThrough(enabled: Boolean) {
        if (!attached) return
        panelParams.flags = if (enabled) PANEL_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else PANEL_FLAGS
        windowManager.updateViewLayout(panel, panelParams)
    }

    /** The model must never see or tap the overlay, and a contrail in a check screenshot would look like the app reacting. */
    suspend fun <T> hiddenDuring(capture: suspend () -> T): T {
        if (!attached) return capture()
        panel.alpha = 0f
        contrail.alpha = 0f
        try {
            delay(HIDE_SETTLE_MS)
            return capture()
        } finally {
            panel.alpha = 1f
            contrail.alpha = 1f
            orb.invalidate()
            contrail.invalidate()
        }
    }

    private fun showCaption(show: Boolean) {
        if (show == (caption.visibility == View.VISIBLE)) return
        caption.animate().cancel()
        if (show) {
            caption.alpha = 0f
            caption.translationX = -dp(8).toFloat()
            caption.visibility = View.VISIBLE
            caption.animate().alpha(1f).translationX(0f).setDuration(CAPTION_IN_MS).start()
        } else {
            caption.visibility = View.GONE
        }
    }

    /** The orb is the handle: a tap talks, a drag moves the whole panel. */
    @SuppressLint("ClickableViewAccessibility")
    private fun installDrag() {
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        orb.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = panelParams.x
                    startY = panelParams.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (dragging || abs(dx) > slop || abs(dy) > slop) {
                        dragging = true
                        panelParams.x = (startX + dx).toInt().coerceAtLeast(0)
                        panelParams.y = (startY + dy).toInt().coerceAtLeast(0)
                        windowManager.updateViewLayout(panel, panelParams)
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging && view.isClickable) view.performClick()
            }
            true
        }
    }

    private fun card(radius: Int) = GradientDrawable().apply {
        cornerRadius = radius.toFloat()
        setColor(0xE60B1220.toInt())
        setStroke(dp(1), 0x40A78BFA)
    }

    private fun choice(label: String, color: Int, description: String = "$label this action", onClick: () -> Unit) =
        TextView(service).apply {
            text = label
            contentDescription = description
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(color)
            }
            setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener { onClick() }
        }

    private companion object {
        const val ORB_DP = 64
        const val TEXT = 0xFFE2E8F0.toInt()
        const val MUTED = 0xFF94A3B8.toInt()
        const val STOP_RED = 0xFFDC2626.toInt()
        const val HIDE_SETTLE_MS = 80L
        const val CAPTION_IN_MS = 160L
        const val PANEL_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    }
}
