package dev.jetstream.core

import dev.jetstream.core.voice.SpeechHints
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpeechHintsTest {
    @Test
    fun `the wake phrase comes first, then apps, then names on screen and in recent requests`() {
        val hints = SpeechHints.of(
            apps = listOf("WhatsApp", "Spotify"),
            onScreen = listOf("Olumide", "Family group", "You: see you at 5", "12:40", "typing a long sentence that is no name at all", "search"),
            recent = listOf("send Tunde a message saying I'm outside", "Open the clock"),
        )
        assertEquals(listOf("JetStream", "Hey JetStream", "WhatsApp", "Spotify", "Olumide", "Family group", "Tunde"), hints)
    }

    @Test
    fun `nothing is listed twice and the list is capped`() {
        val hints = SpeechHints.of(apps = List(300) { "App $it" } + "whatsapp" + "WhatsApp", onScreen = listOf("Spotify", "spotify"), recent = emptyList(), limit = 50)
        assertEquals(50, hints.size)
        assertTrue(SpeechHints.of(listOf("WhatsApp", "whatsapp"), emptyList(), emptyList()).count { it.equals("whatsapp", ignoreCase = true) } == 1)
    }
}
