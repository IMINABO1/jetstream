package dev.jetstream.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.AlarmClock
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.jetstream.app.BuildConfig
import dev.jetstream.app.JetStreamApp
import dev.jetstream.app.overlay.OverlayController
import dev.jetstream.core.device.AppInfo
import dev.jetstream.core.device.DeviceController
import dev.jetstream.core.device.DirectResult
import dev.jetstream.core.device.GlobalAction
import dev.jetstream.core.device.IntentRequest
import dev.jetstream.core.device.MediaKey
import dev.jetstream.core.device.PixelArea
import dev.jetstream.core.device.SystemSetting
import dev.jetstream.core.device.Screenshot
import dev.jetstream.core.device.SetTextResult
import dev.jetstream.core.device.UiElement
import dev.jetstream.core.device.NodeAction
import dev.jetstream.core.gesture.Bounds
import dev.jetstream.core.gesture.Gesture
import dev.jetstream.core.gesture.Point
import dev.jetstream.core.screen.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class JetStreamAccessibilityService : AccessibilityService(), DeviceController {
    private val gestures = GestureDispatcher(this)
    private val tree = UiTreeReader(this)
    private val capture = ScreenCapture(this)
    private var lastVolumeDown = 0L

    @Volatile
    private var lastScreenChange = 0L
    private var apps: List<AppInfo> = emptyList()
    private var appsLoadedAt = 0L

    lateinit var overlay: OverlayController
        private set

    override fun onServiceConnected() {
        val runtime = (application as JetStreamApp).runtime
        // The system can reconnect a live service (uiautomator does), which must not leave two pills.
        if (::overlay.isInitialized) overlay.detach()
        overlay = OverlayController(
            this, onMic = runtime::micPressed, onStop = runtime::stop, onConfirm = runtime::answerConfirmation, onOffer = runtime::answerOffer,
        )
        overlay.attach()
        instance.value = this
        // The first request of a process is slow for reasons a later one is not, so get it over with now.
        runtime.warmUp()
        Log.i(TAG, "accessibility service connected")
    }

    override fun onDestroy() {
        instance.value = null
        (application as JetStreamApp).runtime.stop()
        if (::overlay.isInitialized) overlay.detach()
        super.onDestroy()
    }

    @Volatile
    private var changes = 0L

    /** The time matters to [awaitIdle], which treats a pause in these as the screen having come to rest; the count to [screenChanges]. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName != packageName) lastScreenChange = SystemClock.uptimeMillis()
        val from = event?.packageName?.toString() ?: return
        // The status bar's clock and icons change on their own; JetStream's own pill and ripples are not the app reacting.
        if (from != packageName && from != SYSTEM_UI && event.eventType and COUNTED_EVENTS != 0) changes++
    }

    override fun screenChanges(): Long = changes

    override suspend fun actAt(at: Point, action: NodeAction): Boolean = withContext(Dispatchers.Default) {
        withContext(Dispatchers.Main) { overlay.showPress(at) }
        val done = tree.act(at.x.toInt(), at.y.toInt(), action) {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && performGlobalAction(GLOBAL_ACTION_DPAD_CENTER)
        }
        Log.i(TAG, "press: ${action.name} at ${at.x.toInt()},${at.y.toInt()} -> ${done ?: "nothing there takes it"}")
        done == true
    }

    override suspend fun showHandOff(text: String?, spot: Bounds?) = withContext(Dispatchers.Main) {
        Log.i(TAG, if (text == null) "hand-off: over" else "hand-off: asking the user to tap${spot?.let { " at ${it.centerX.toInt()},${it.centerY.toInt()}" } ?: ""}")
        overlay.showSpot(text, spot)
    }

    override suspend fun awaitIdle(quietMs: Long, maxMs: Long) {
        val started = SystemClock.uptimeMillis()
        while (true) {
            val now = SystemClock.uptimeMillis()
            val quietFor = now - maxOf(lastScreenChange, started)
            if (quietFor >= quietMs || now - started >= maxMs) return
            delay(minOf(quietMs - quietFor, maxMs - (now - started)).coerceAtLeast(10))
        }
    }

    override suspend fun openSettings(action: String): Boolean =
        start(Intent(action).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK))

    override suspend fun setTimer(seconds: Int, label: String): Boolean = start(
        Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    )

    override suspend fun setAlarm(hour: Int, minute: Int, label: String): Boolean = start(
        Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    )

    override suspend fun openUrl(url: String): Boolean = start(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    private val direct by lazy { DirectControls(this) }

    override suspend fun setSystem(setting: SystemSetting, value: Int): DirectResult = direct.set(setting, value)

    override suspend fun mediaKey(key: MediaKey): Boolean = direct.mediaKey(key)

    override suspend fun startIntent(request: IntentRequest): Boolean = start(direct.intent(request))

    override suspend fun setClipboard(text: String): Boolean = direct.setClipboard(text)

    private fun start(intent: Intent): Boolean = try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "nothing on this device handles ${intent.action}", e)
        false
    }

    override fun onInterrupt() = Unit

    /** Volume-down twice in quick succession is the hardware stop. The key still changes the volume. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val now = SystemClock.uptimeMillis()
            if (now - lastVolumeDown < DOUBLE_PRESS_MS) {
                Log.i(TAG, "volume-down pressed twice: stopping")
                (application as JetStreamApp).runtime.stop()
            }
            lastVolumeDown = now
        }
        return false
    }

    override suspend fun displaySize(): Size {
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return Size(bounds.width(), bounds.height())
    }

    override suspend fun screenshot(target: Size, jpegQuality: Int): Screenshot = withContext(Dispatchers.Main) {
        val started = SystemClock.uptimeMillis()
        val shot = overlay.hiddenDuring { capture.capture(target, jpegQuality) }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "screenshot took ${SystemClock.uptimeMillis() - started} ms, ${shot.jpeg.size} bytes")
            dumpForDebugging(shot)
        }
        shot
    }

    /** Debug builds keep the latest screenshot where `adb pull` can reach it, to check what the model sees. */
    private suspend fun dumpForDebugging(shot: Screenshot) = withContext(Dispatchers.IO) {
        try {
            getExternalFilesDir(null)?.let { File(it, "last-screenshot.jpg").writeBytes(shot.jpeg) }
        } catch (e: IOException) {
            Log.w(TAG, "could not save the debug screenshot", e)
        }
    }

    override suspend fun pixels(shot: Screenshot, area: PixelArea): IntArray? = withContext(Dispatchers.Default) {
        val bitmap = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size) ?: return@withContext null
        try {
            IntArray(area.width * area.height).also {
                bitmap.getPixels(it, 0, area.width, area.left, area.top, area.width, area.height)
            }
        } finally {
            bitmap.recycle()
        }
    }

    override suspend fun uiTree(): List<UiElement> = withContext(Dispatchers.Default) {
        val started = SystemClock.uptimeMillis()
        tree.read().also {
            if (BuildConfig.DEBUG) Log.d(TAG, "ui tree took ${SystemClock.uptimeMillis() - started} ms, ${it.size} elements")
        }
    }

    override suspend fun dispatch(gesture: Gesture): Boolean = withContext(Dispatchers.Main) {
        overlay.showTouches(gesture)
        overlay.setPassThrough(true)
        try {
            gestures.dispatch(gesture)
        } finally {
            overlay.setPassThrough(false)
        }
    }

    override suspend fun setText(text: String, replace: Boolean): SetTextResult = withContext(Dispatchers.Default) {
        val node = tree.focusedInput() ?: return@withContext SetTextResult.NO_FOCUSED_FIELD
        if (node.isPassword) return@withContext SetTextResult.PASSWORD_FIELD
        if (!node.isEditable) return@withContext SetTextResult.NO_FOCUSED_FIELD
        val existing = if (replace || node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) SetTextResult.OK else SetTextResult.FAILED
    }

    override suspend fun imeEnter(): Boolean = withContext(Dispatchers.Default) {
        tree.focusedInput()?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false
    }

    override suspend fun globalAction(action: GlobalAction): Boolean {
        val keys = action in setOf(GlobalAction.DPAD_UP, GlobalAction.DPAD_DOWN, GlobalAction.DPAD_LEFT, GlobalAction.DPAD_RIGHT, GlobalAction.DPAD_CENTER)
        // The arrow and centre keys came in Android 13.
        if (keys && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return performGlobalAction(globalActionId(action))
    }

    @android.annotation.SuppressLint("InlinedApi")
    private fun globalActionId(action: GlobalAction): Int = when (action) {
        GlobalAction.BACK -> GLOBAL_ACTION_BACK
        GlobalAction.HOME -> GLOBAL_ACTION_HOME
        GlobalAction.RECENTS -> GLOBAL_ACTION_RECENTS
        GlobalAction.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
        GlobalAction.QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
        GlobalAction.DPAD_UP -> GLOBAL_ACTION_DPAD_UP
        GlobalAction.DPAD_DOWN -> GLOBAL_ACTION_DPAD_DOWN
        GlobalAction.DPAD_LEFT -> GLOBAL_ACTION_DPAD_LEFT
        GlobalAction.DPAD_RIGHT -> GLOBAL_ACTION_DPAD_RIGHT
        GlobalAction.DPAD_CENTER -> GLOBAL_ACTION_DPAD_CENTER
    }

    override suspend fun launchableApps(): List<AppInfo> = withContext(Dispatchers.Default) {
        val now = SystemClock.uptimeMillis()
        if (apps.isEmpty() || now - appsLoadedAt > APP_CACHE_MS) {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            apps = packageManager.queryIntentActivities(launcher, 0)
                .map { AppInfo(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
                .distinct()
            appsLoadedAt = now
        }
        apps
    }

    override suspend fun openApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not launch $packageName", e)
            false
        }
    }

    override suspend fun currentPackage(): String? = withContext(Dispatchers.Default) { tree.foregroundPackage() }

    companion object {
        const val TAG = "JetStream"
        private const val DOUBLE_PRESS_MS = 500L
        private const val APP_CACHE_MS = 60_000L
        private const val SYSTEM_UI = "com.android.systemui"
        private const val COUNTED_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED

        private val instance = MutableStateFlow<JetStreamAccessibilityService?>(null)
        val connected: StateFlow<JetStreamAccessibilityService?> get() = instance
    }
}
