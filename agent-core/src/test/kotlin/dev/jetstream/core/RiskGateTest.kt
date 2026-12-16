package dev.jetstream.core

import dev.jetstream.core.agent.ToolExecutor
import dev.jetstream.core.device.UiElement
import dev.jetstream.core.gesture.Bounds
import dev.jetstream.core.gesture.Point
import dev.jetstream.core.safety.RiskGate
import dev.jetstream.core.safety.RiskyTarget
import dev.jetstream.core.safety.SafetyPolicy
import dev.jetstream.core.screen.CoordinateMapper
import dev.jetstream.core.screen.Size
import dev.jetstream.core.tools.AgentAction
import dev.jetstream.core.tools.ImagePoint
import dev.jetstream.core.tools.Key
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RiskGateTest {
    private val gate = RiskGate(RiskGate.DEFAULT_TERMS + RiskGate.STRICT_EXTRA_TERMS)

    private fun button(text: String, left: Float, top: Float, right: Float, bottom: Float, clickable: Boolean = true) =
        UiElement("button", text, Bounds(left, top, right, bottom), clickable = clickable)

    @Test
    fun `labels match on whole words, whatever the case`() {
        assertEquals("send", gate.match("Send"))
        assertEquals("send", gate.match("SEND MESSAGE"))
        assertEquals("pay", gate.match("Pay $12.99"))
        assertEquals("delete", gate.match("Delete 3 items?"))
        assertEquals("confirm payment", gate.match("Confirm  payment"))
        assertEquals("check out", gate.match("Check out"))
        assertEquals("buy", gate.match("Buy now"))
        assertNull(gate.match("Sender"))
        assertNull(gate.match("Postpone"))
        assertNull(gate.match("Display"))
        assertNull(gate.match("Border"))
        assertNull(gate.match("Dark theme"))
        assertNull(gate.match(""))
    }

    @Test
    fun `a send button stops for a yes only while it is unsure what was heard`() {
        var unsure = false
        val gate = RiskGate(RiskGate.DEFAULT_TERMS, RiskGate.SENDING_TERMS) { unsure }
        val send = button("Send", 0f, 0f, 10f, 10f)
        assertNull(gate.target(send))
        assertNull(gate.submitTarget(listOf(send)))
        unsure = true
        assertEquals(RiskyTarget("Send", "send", unsure = true), gate.target(send))
        assertEquals(RiskyTarget("Send", "send", unsure = true), gate.submitTarget(listOf(send)))
        // Deleting stops for a yes either way, and is not put down to hearing.
        assertEquals(RiskyTarget("Delete", "delete"), gate.target(button("Delete", 0f, 0f, 10f, 10f)))
        assertNull(RiskGate(RiskGate.DEFAULT_TERMS).target(send))
    }

    @Test
    fun `long prose that mentions a term is not a button`() {
        assertNull(gate.match("When you send a message, it is delivered to everyone in the conversation."))
    }

    @Test
    fun `the term list is configurable`() {
        val custom = RiskGate(RiskGate.parse("Archive\n  launch rocket , "))
        assertEquals(listOf("archive", "launch rocket"), custom.terms)
        assertEquals("launch rocket", custom.match("Launch rocket now"))
        assertNull(custom.match("Send"))
        assertNull(RiskGate(emptyList()).match("Delete"))
    }

    @Test
    fun `the target is the innermost labelled element under the tap, or its clickable parent`() {
        val elements = listOf(
            button("", 0f, 0f, 1000f, 1000f),
            button("Send", 800f, 800f, 1000f, 900f),
            button("Message", 0f, 800f, 780f, 900f, clickable = false).copy(editable = true),
            button("Cancel", 600f, 800f, 780f, 900f),
            UiElement("text", "now", Bounds(300f, 300f, 400f, 340f)),
            button("Pay now", 200f, 280f, 500f, 360f),
        )
        assertEquals(RiskyTarget("Send", "send"), gate.targetAt(Point(900f, 850f), elements))
        assertNull(gate.targetAt(Point(700f, 850f), elements))
        assertNull(gate.targetAt(Point(100f, 100f), elements))
        assertEquals(RiskyTarget("Pay now", "pay"), gate.targetAt(Point(350f, 320f), elements), "plain text inside a risky button")
        assertNull(gate.targetAt(Point(100f, 850f), elements), "text typed into a field is not a label")
    }

    private val device = FakeDeviceController(
        elements = listOf(
            button("Send", 2000f, 1400f, 2400f, 1500f),
            button("Attach", 100f, 1400f, 300f, 1500f),
        )
    )
    private val mapper = CoordinateMapper(Size(1344, 840), Size(2560, 1600))
    private val asked = mutableListOf<RiskyTarget>()
    private var allow = false
    private val executor = ToolExecutor(device, SafetyPolicy(), askUser = { null }, riskGate = gate) { asked += it; allow }
    private val onSend = ImagePoint(1155.0, 761.0)

    @Test
    fun `a denied tap is not performed and the model is told why`() = runTest {
        val outcome = executor.execute(AgentAction.Tap(onSend), mapper)
        assertTrue(outcome.isError)
        assertTrue("did not allow" in outcome.message && "Send" in outcome.message)
        assertEquals(listOf(RiskyTarget("Send", "send")), asked)
        assertTrue(device.gestures.isEmpty())
    }

    @Test
    fun `an allowed tap goes through, and harmless taps are never questioned`() = runTest {
        allow = true
        assertFalse(executor.execute(AgentAction.DoubleTap(onSend), mapper).isError)
        assertEquals(1, asked.size)
        assertFalse(executor.execute(AgentAction.Tap(ImagePoint(105.0, 761.0)), mapper).isError)
        assertFalse(executor.execute(AgentAction.Swipe(onSend, ImagePoint(100.0, 100.0), 300), mapper).isError)
        assertEquals(1, asked.size)
        assertEquals(3, device.gestures.size)
    }

    @Test
    fun `submitting text or pressing enter is gated when a risky button is on screen`() = runTest {
        assertTrue(executor.execute(AgentAction.TypeText("hi", replace = true, submit = true), mapper).isError)
        assertTrue(executor.execute(AgentAction.PressKey(Key.ENTER), mapper).isError)
        assertTrue(device.log.isEmpty())
        assertFalse(executor.execute(AgentAction.TypeText("hi", replace = true, submit = false), mapper).isError)
        assertEquals(2, asked.size)

        device.elements = device.elements.drop(1)
        assertFalse(executor.execute(AgentAction.TypeText("hi", replace = true, submit = true), mapper).isError)
        assertEquals(2, asked.size)
    }

    @Test
    fun `with no gate nothing is asked, and with no way to ask the answer is no`() = runTest {
        val ungated = ToolExecutor(device, SafetyPolicy(), askUser = { null })
        assertFalse(ungated.execute(AgentAction.Tap(onSend), mapper).isError)
        val mute = ToolExecutor(device, SafetyPolicy(), askUser = { null }, riskGate = gate)
        assertTrue(mute.execute(AgentAction.Tap(onSend), mapper).isError)
    }

    @Test
    fun `a risky button is caught when the screen behind it has smaller labels at the same point`() {
        val gate = RiskGate()
        val behind = UiElement("text", "12:04", Bounds(480f, 590f, 540f, 610f), clickable = true)
        val row = UiElement("row", "Message from Sam", Bounds(0f, 560f, 1000f, 640f), clickable = true)
        val button = UiElement("button", "Delete for everyone", Bounds(300f, 560f, 700f, 640f), clickable = true)
        assertEquals("delete", gate.targetAt(Point(510f, 600f), listOf(behind, row, button))?.term)
        assertNull(gate.targetAt(Point(510f, 600f), listOf(behind, row)))
    }
}
