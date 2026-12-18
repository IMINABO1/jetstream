package dev.jetstream.core

import dev.jetstream.core.agent.ActionCaption
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActionCaptionTest {
    private fun caption(name: String, vararg input: Pair<String, Any?>) = ActionCaption.of(ToolCall("id", name, mapOf(*input)))

    @Test
    fun namesTheControlItTouches() {
        assertEquals("Tapping Wi-Fi", caption(ToolCatalog.TAP_TEXT, "text" to "Wi-Fi"))
        assertEquals("Switching Dark theme", caption(ToolCatalog.SET_TOGGLE, "label" to "Dark theme", "on" to true))
        assertEquals("Opening Chrome", caption(ToolCatalog.OPEN_APP, "name" to "Chrome"))
    }

    @Test
    fun neverShowsWhatIsTyped() {
        assertEquals("Typing", caption(ToolCatalog.TYPE_TEXT, "text" to "my secret note"))
    }

    @Test
    fun longLabelsAreCut() {
        val shown = caption(ToolCatalog.TAP_TEXT, "text" to "A very long row label that goes on and on")!!
        assertTrue(shown.endsWith("…"))
        assertTrue(shown.length <= "Tapping ".length + ActionCaption.MAX_LABEL)
    }

    @Test
    fun aMissingLabelFallsBackToTheVerb() {
        assertEquals("Tapping", caption(ToolCatalog.TAP_TEXT, "text" to "  "))
        assertEquals("Opening an app", caption(ToolCatalog.OPEN_APP))
    }

    @Test
    fun planUpdatesKeepTheCaption() {
        assertNull(caption(ToolCatalog.UPDATE_PLAN, "items" to emptyList<Any>()))
    }
}
