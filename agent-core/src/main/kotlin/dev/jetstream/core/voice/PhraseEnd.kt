package dev.jetstream.core.voice

/**
 * When a phrase is over. The recognizer's words lag the voice and people stop to think mid-request, so unchanged words
 * alone say little: the pause counts from the last word or the last sound of a voice, whichever came later.
 */
object PhraseEnd {
    /** Whether [rms] is a voice and not the room, going by the quietest and loudest levels this session has reported. */
    fun voiced(rms: Float, quietest: Float, loudest: Float): Boolean =
        loudest - quietest >= MIN_RANGE_DB && rms >= quietest + (loudest - quietest) * VOICED_SHARE

    /**
     * How much longer to wait before the words may be acted on; zero or less means now. A room that is never quiet
     * cannot hold a phrase open for ever: past [LONGEST_HOLD_MS] after the last new word, sound no longer counts.
     */
    fun waitMs(now: Long, lastWord: Long, lastVoiced: Long, pauseMs: Long): Long {
        val sound = if (lastVoiced - lastWord > LONGEST_HOLD_MS) lastWord else lastVoiced
        return maxOf(lastWord, sound) + pauseMs - now
    }

    /** A phrase that stops on a word which wants another after it ("send a message to", "close it and") was likely cut short. */
    fun looksCutOff(said: String): Boolean {
        val words = said.lowercase().split(Regex("[^a-z']+")).filter { it.isNotEmpty() }
        return words.size >= 2 && words.last() in DANGLING
    }

    const val LONGEST_HOLD_MS = 4_000L

    /** How long a phrase that looks cut short waits for its other half. */
    const val JOIN_WITHIN_MS = 4_000L

    private const val MIN_RANGE_DB = 4f
    private const val VOICED_SHARE = 0.4f
    private val DANGLING = setOf(
        "and", "then", "but", "or", "so", "because", "to", "that", "the", "a", "an", "for", "with", "on", "in", "of", "at", "from",
        "into", "about", "my", "his", "her", "their", "our", "saying", "says", "say", "called", "named", "is", "are", "if", "when",
    )
}
