package dev.jetstream.core

import dev.jetstream.core.agent.Pictures
import dev.jetstream.core.agent.ToolExecutor
import dev.jetstream.core.device.AppInfo
import dev.jetstream.core.device.DeviceController
import dev.jetstream.core.device.GlobalAction
import dev.jetstream.core.device.NodeAction
import dev.jetstream.core.device.PixelArea
import dev.jetstream.core.device.Screenshot
import dev.jetstream.core.device.SetTextResult
import dev.jetstream.core.device.UiElement
import dev.jetstream.core.gesture.Bounds
import dev.jetstream.core.gesture.Gesture
import dev.jetstream.core.gesture.Point
import dev.jetstream.core.safety.RiskGate
import dev.jetstream.core.safety.SafetyPolicy
import dev.jetstream.core.screen.CoordinateMapper
import dev.jetstream.core.screen.Size
import dev.jetstream.core.tools.AgentAction
import dev.jetstream.core.tools.ImagePoint
import dev.jetstream.core.tools.ParseResult
import dev.jetstream.core.tools.StrokeSpec
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import dev.jetstream.core.tools.ToolInputParser
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A screen whose controls may ignore touches from an assistant, as Gmail's account menu does. */
private class StubbornDevice : DeviceController {
    var elements = listOf(UiElement("button", "Other account", Bounds(100f, 100f, 500f, 200f), clickable = true))

    /** What is drawn; a change here alone is one the element list does not show. */
    var drawn = 0

    /** Which ways of pressing the control react; the rest are ignored. */
    var reactsTo = emptySet<String>()

    /** Whether something is there that takes each kind of press at all. */
    var takes = NodeAction.entries.toSet()
    var changes = 0L
    var canTell = true
    val pressed = mutableListOf<String>()
    val handOffs = mutableListOf<String?>()
    var onRead: () -> Unit = {}

    /** A canvas: a stroke leaves a light line from (290,150) to (310,400) that a quick look over the screen misses. */
    var canvas = false
    private var lines = 0

    private fun press(how: String) {
        pressed += how
        if (how in reactsTo) {
            elements = listOf(UiElement("text", "Inbox", Bounds(0f, 0f, 400f, 80f)))
            changes++
        }
    }

    override suspend fun displaySize() = Size(1000, 800)
    override suspend fun uiTree(): List<UiElement> = elements.also { onRead() }
    override suspend fun currentPackage() = "com.google.android.gm"
    override fun screenChanges() = if (canTell) changes else -1

    override suspend fun screenshot(target: Size, jpegQuality: Int) =
        Screenshot(byteArrayOf(drawn.toByte(), lines.toByte()), target, Size(1000, 800))

    override suspend fun pixels(shot: Screenshot, area: PixelArea): IntArray? =
        if (!canTell) null else IntArray(area.width * area.height) { i ->
            val x = area.left + i % area.width
            val y = area.top + i / area.width
            val ink = shot.jpeg[1] > 0 && x in 298..302 && y in 150..400
            shot.jpeg[0].toInt() * 0x404040 + if (ink) 0x141414 else 0
        }

    override suspend fun dispatch(gesture: Gesture): Boolean {
        if (canvas && gesture.strokes.any { it.points.size > 1 }) {
            lines++
            return true
        }
        val stroke = gesture.strokes.single()
        press(if (stroke.points.size > 1) "swipe" else if (stroke.durationMs > 100) "slow tap" else "tap")
        return true
    }

    override suspend fun actAt(at: Point, action: NodeAction): Boolean {
        if (action !in takes) return false
        press(action.name)
        return true
    }

    override suspend fun showHandOff(text: String?, spot: Bounds?) {
        handOffs += text
    }

    override suspend fun setText(text: String, replace: Boolean) = SetTextResult.OK
    override suspend fun imeEnter() = true
    override suspend fun globalAction(action: GlobalAction) = true
    override suspend fun launchableApps() = emptyList<AppInfo>()
    override suspend fun openApp(packageName: String) = true
    override suspend fun awaitIdle(quietMs: Long, maxMs: Long) = Unit
}

class BlockedTapTest {
    private val device = StubbornDevice()
    private val mapper = CoordinateMapper(Size(1000, 800), Size(1000, 800))
    private var look: Screenshot? = null
    private val executor = ToolExecutor(device, SafetyPolicy(), askUser = { null }, riskGate = RiskGate(), lastLook = { look }) { true }
    private val onAccount = AgentAction.Tap(ImagePoint(300.0, 150.0))

    @Test
    fun `a tap that changes the screen is reported as having done so, with no other press`() = runTest {
        device.reactsTo = setOf("tap")
        val outcome = executor.execute(onAccount, mapper)
        assertFalse(outcome.isError)
        assertTrue("the screen changed" in outcome.message, outcome.message)
        assertEquals(listOf("tap"), device.pressed)
    }

    @Test
    fun `a tap the control ignores is followed by an accessibility click, and the step is not saved for repeating`() = runTest {
        device.reactsTo = setOf("CLICK")
        val outcome = executor.execute(onAccount, mapper)
        assertFalse(outcome.isError, outcome.message)
        assertTrue("accessibility click" in outcome.message, outcome.message)
        assertEquals(listOf("tap", "CLICK"), device.pressed)
        assertTrue(outcome.unrepeatable != null)
    }

    @Test
    fun `when nothing takes, the model hears every way that was tried and what to do instead`() = runTest {
        device.takes = setOf(NodeAction.CLICK, NodeAction.FOCUS_AND_CLICK)
        val outcome = executor.execute(onAccount, mapper)
        assertTrue(outcome.isError)
        assertEquals(listOf("tap", "CLICK", "FOCUS_AND_CLICK", "slow tap"), device.pressed)
        listOf("an accessibility click", "centre key (nothing there takes it)", "a slower tap", "ask_user_to_tap", "swipe", "Do not tap it again")
            .forEach { assertTrue(it in outcome.message, "missing \"$it\": ${outcome.message}") }
        assertFalse("Done" in outcome.message)
    }

    @Test
    fun `a change that only shows in the picture counts, so nothing is pressed twice`() = runTest {
        look = device.screenshot(Size(1000, 800), 80)
        device.onRead = { if (device.pressed.isNotEmpty()) device.drawn = 1 }
        val outcome = executor.execute(onAccount, mapper)
        assertFalse(outcome.isError, outcome.message)
        assertEquals(listOf("tap"), device.pressed)
    }

    @Test
    fun `with a picture that did not change, the report of a change from the app is not taken for one`() = runTest {
        look = device.screenshot(Size(1000, 800), 80)
        device.onRead = { device.changes++ }
        val outcome = executor.execute(onAccount, mapper)
        assertTrue(outcome.isError, outcome.message)
    }

    @Test
    fun `without a picture, the app reporting a change is enough`() = runTest {
        device.onRead = { if (device.pressed.isNotEmpty()) device.changes++ }
        assertFalse(executor.execute(onAccount, mapper).isError)
        assertEquals(listOf("tap"), device.pressed)
    }

    @Test
    fun `a send button whose effect does not show is never pressed again`() = runTest {
        device.elements = listOf(UiElement("button", "Send", Bounds(100f, 100f, 500f, 200f), clickable = true))
        val outcome = executor.execute(onAccount, mapper)
        assertTrue(outcome.isError)
        assertEquals(listOf("tap"), device.pressed)
        assertTrue("not pressed again" in outcome.message, outcome.message)
    }

    @Test
    fun `a device that cannot tell says so and is not pressed again`() = runTest {
        device.canTell = false
        val outcome = executor.execute(onAccount, mapper)
        assertFalse(outcome.isError)
        assertTrue("next screenshot" in outcome.message, outcome.message)
        assertEquals(listOf("tap"), device.pressed)
    }

    @Test
    fun `a long press that is ignored is tried as an accessibility long click`() = runTest {
        device.reactsTo = setOf("LONG_CLICK")
        val outcome = executor.execute(AgentAction.LongPress(ImagePoint(300.0, 150.0), 600), mapper)
        assertFalse(outcome.isError, outcome.message)
        assertEquals(listOf("slow tap", "LONG_CLICK"), device.pressed)
    }

    @Test
    fun `a swipe that changes nothing is an error, not done`() = runTest {
        val outcome = executor.execute(AgentAction.Swipe(ImagePoint(300.0, 150.0), ImagePoint(300.0, 400.0), 300), mapper)
        assertTrue(outcome.isError)
        assertTrue("changed nothing" in outcome.message)
    }

    @Test
    fun `tap_text checks its tap too`() = runTest {
        device.reactsTo = setOf("SELECT")
        val outcome = executor.execute(AgentAction.TapText("Other account", 1), mapper)
        assertFalse(outcome.isError, outcome.message)
        assertTrue("accessibility select" in outcome.message, outcome.message)
    }

    @Test
    fun `the user is shown what to tap, and the task goes on once the screen changes`() = runTest {
        var reads = 0
        device.onRead = { if (++reads == 6) device.elements = listOf(UiElement("text", "Inbox", Bounds(0f, 0f, 400f, 80f))) }
        val outcome = executor.execute(AgentAction.AskUserToTap("Other account", null), mapper)
        assertFalse(outcome.isError, outcome.message)
        assertEquals(listOf("Tap “Other account” for me", null), device.handOffs)
        assertTrue(device.pressed.isEmpty(), "JetStream itself pressed nothing")
    }

    @Test
    fun `a hand-off nobody answers ends with an error and takes the hint away`() = runTest {
        val outcome = executor.execute(AgentAction.AskUserToTap("Other account", ImagePoint(300.0, 150.0)), mapper)
        assertTrue(outcome.isError)
        assertTrue("theirs to do" in outcome.message)
        assertNull(device.handOffs.last())
    }

    @Test
    fun `an app updating itself while the user is asked is not taken for their tap`() = runTest {
        device.onRead = { device.changes++ }
        val outcome = executor.execute(AgentAction.AskUserToTap("Other account", ImagePoint(300.0, 150.0)), mapper)
        assertTrue(outcome.isError, outcome.message)
        assertTrue("theirs to do" in outcome.message)
    }

    @Test
    fun `the element list is read only when the system reports a change`() = runTest {
        var reads = 0
        device.onRead = { reads++ }
        executor.execute(onAccount, mapper)
        assertTrue(reads <= 3 * device.pressed.size, "$reads reads for ${device.pressed.size} presses")
    }

    @Test
    fun `ask_user_to_tap reads -1 as no position`() {
        val parser = ToolInputParser(Size(1000, 800))
        val none = parser.parse(ToolCall("1", ToolCatalog.ASK_USER_TO_TAP, mapOf("label" to "Other account", "x" to -1, "y" to -1)))
        assertEquals(AgentAction.AskUserToTap("Other account", null), (none as ParseResult.Ok).action)
        val some = parser.parse(ToolCall("2", ToolCatalog.ASK_USER_TO_TAP, mapOf("label" to "Other account", "x" to 300, "y" to 150)))
        assertEquals(ImagePoint(300.0, 150.0), ((some as ParseResult.Ok).action as AgentAction.AskUserToTap).at)
    }

    @Test
    fun `a light line drawn on a canvas counts as a change, where it was drawn`() = runTest {
        device.canvas = true
        look = device.screenshot(Size(1000, 800), 80)
        val line = AgentAction.MultiTouch(listOf(StrokeSpec(listOf(ImagePoint(300.0, 150.0), ImagePoint(300.0, 400.0)), 0, 400)))
        val outcome = executor.execute(line, mapper)
        assertFalse(outcome.isError, outcome.message)
        assertTrue("changed" in outcome.message)
    }

    @Test
    fun `a faint change away from the stroke is not taken for its line`() = runTest {
        device.canvas = true
        look = device.screenshot(Size(1000, 800), 80)
        val outcome = executor.execute(AgentAction.Swipe(ImagePoint(700.0, 600.0), ImagePoint(900.0, 700.0), 300), mapper)
        assertTrue(outcome.isError, outcome.message)
        assertFalse("ignore strokes from an assistant" in outcome.message)
    }

    @Test
    fun `a stroke that leaves nothing says the app may ignore an assistant's strokes`() = runTest {
        device.canvas = true
        look = device.screenshot(Size(1000, 800), 80)
        val far = AgentAction.MultiTouch(listOf(StrokeSpec(listOf(ImagePoint(700.0, 600.0), ImagePoint(900.0, 700.0)), 0, 400)))
        val outcome = executor.execute(far, mapper)
        assertTrue(outcome.isError, outcome.message)
        assertTrue("ignore strokes from an assistant" in outcome.message)
    }

    @Test
    fun `slight changes count only inside a stroke's box, and a few stray pixels do not`() {
        val blank = IntArray(10_000) { 0xFCFCFC }
        assertFalse(Pictures.faint(blank, blank.copyOf()))
        val light = blank.copyOf().also { for (i in 0 until 40) it[i * 100] = 0xE6E6E6 }
        assertFalse(Pictures.differ(blank, light))
        assertTrue(Pictures.faint(blank, light))
        val speck = blank.copyOf().also { for (i in 0 until 3) it[i] = 0xE6E6E6 }
        assertFalse(Pictures.faint(blank, speck))
        assertEquals(PixelArea(76, 126, 248, 298), Pictures.around(listOf(ImagePoint(100.0, 400.0), ImagePoint(300.0, 150.0))))
    }

    @Test
    fun `map movement ignores a small visual update but accepts a global change`() {
        val map = IntArray(10000) { 0xFFAAAAAA.toInt() }
        val smallChange = map.copyOf().apply { fill(0xFFFFFFFF.toInt(), 0, 12) }
        val moved = map.copyOf().apply { fill(0xFF333333.toInt(), 0, 2000) }
        assertFalse(Pictures.globeMoved(map, smallChange))
        assertFalse(Pictures.globeMoved(map, map.copyOf()))
        assertTrue(Pictures.globeMoved(map, moved))
    }

    @Test
    fun `two captures of the same screen are the same picture, and one changed word is not`() {
        val screen = IntArray(200_000) { -1 }
        assertFalse(Pictures.differ(screen, screen.copyOf()))
        val word = screen.copyOf().also { for (i in 5000 until 5040) it[i] = 0 }
        assertTrue(Pictures.differ(screen, word))
    }
}
