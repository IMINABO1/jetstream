package dev.jetstream.core

import dev.jetstream.core.voice.PhraseEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhraseEndTest {
    @Test
    fun `a voice is told from the room by the levels heard so far`() {
        assertTrue(PhraseEnd.voiced(8f, quietest = -2f, loudest = 10f))
        assertFalse(PhraseEnd.voiced(0f, quietest = -2f, loudest = 10f))
        // Before anything loud was heard there is no telling.
        assertFalse(PhraseEnd.voiced(0.5f, quietest = -2f, loudest = 0.8f))
    }

    @Test
    fun `the pause counts from the last word or the last sound of a voice, whichever is later`() {
        assertEquals(0, PhraseEnd.waitMs(now = 2500, lastWord = 1000, lastVoiced = 900, pauseMs = 1500))
        // Still talking though the words have not changed: the recognizer is behind.
        assertEquals(1400, PhraseEnd.waitMs(now = 2500, lastWord = 1000, lastVoiced = 2400, pauseMs = 1500))
    }

    @Test
    fun `a room that is never quiet does not hold a phrase open for ever`() {
        assertTrue(PhraseEnd.waitMs(now = 7000, lastWord = 1000, lastVoiced = 6900, pauseMs = 1500) <= 0)
    }

    @Test
    fun `a phrase that stops on a word wanting another looks cut short`() {
        listOf("you can close the app now and", "send a message to", "I told you to text him that", "tell her that the").forEach { assertTrue(PhraseEnd.looksCutOff(it), it) }
        listOf("open YouTube", "and", "turn on dark mode", "what is this app for you", "yes").forEach { assertFalse(PhraseEnd.looksCutOff(it), it) }
    }
}
