package dev.jetstream.core.agent

import dev.jetstream.core.screen.ScreenshotSizer

enum class Effort { LOW, MEDIUM, HIGH }

/** Who the requests are sent to. [host] is where the screenshots and the conversation go. */
enum class Provider(val label: String, val host: String, val defaultModel: String) {
    ANTHROPIC("Anthropic", "api.anthropic.com", "claude-fable-5-2"),

    /** A reseller: it forwards the request to a model host of its choosing and bills for it. */
    OPENROUTER("OpenRouter", "openrouter.ai", "anthropic/claude-fable-5.2"),

    OPENAI("OpenAI", "api.openai.com", "gpt-6.1-terra"),
    GEMINI("Gemini", "generativelanguage.googleapis.com", "gemini-helium"),
    SMARTSTUDY("SmartStudy (Azure)", "smartstudy-oai.services.ai.azure.com", "gpt-6.1-sol"),
}

data class AgentConfig(
    val model: String = DEFAULT_MODEL,
    val provider: Provider = Provider.ANTHROPIC,
    val effort: Effort = Effort.LOW,
    val fastMode: Boolean = false,
    val screenshotLongEdge: Int = ScreenshotSizer.DEFAULT_LONG_EDGE,
    val jpegQuality: Int = 80,
    val stepCap: Int = 40,
    /** The longest wait for the screen to stop changing after an action; a still screen ends it sooner. */
    val settleMs: Long = 1500,
    val quietMs: Long = 250,
    val maxElements: Int = 60,
    /** How long the loop holds off the next action while the user is in the middle of saying something. */
    val speechHoldMs: Long = 4000,
    /** True tells the model to ask before sending, posting and paying as well as before deleting. */
    val strictApprovals: Boolean = false,
    /** False tells the model to ask before nothing, deleting included. */
    val askBeforeDeleting: Boolean = true,
    /** Whether replies are read aloud; when not, the model is asked for a few words instead of a spoken sentence. */
    val spokenReplies: Boolean = true,
    /** Turns the model's thinking down as far as that model allows, for speed. */
    val quickThinking: Boolean = true,
    /** Asks OpenAI for its priority tier: faster replies at a higher price per token. */
    val priorityTier: Boolean = false,
    /** A reply that has not finished by then is given up on; long enough for a reply that draws a picture. */
    val replyTimeoutMs: Long = 45_000,
    val smartStudyEndpoint: String = SMARTSTUDY_ENDPOINT,
) {
    init {
        require(stepCap in 1..200) { "stepCap must be between 1 and 200" }
        require(jpegQuality in 30..100) { "jpegQuality must be between 30 and 100" }
    }

    companion object {
        const val SMARTSTUDY_ENDPOINT = "https://smartstudy-oai.services.ai.azure.com/openai/v1/responses"
        const val DEFAULT_MODEL = "claude-fable-5-2"

        val OPENAI_MODELS: List<String> = listOf("gpt-6.1-terra", "gpt-6-luna")

        /** Models the app offers. Each one accepts adaptive thinking and the effort parameter. */
        val MODELS: List<String> = listOf(
            "claude-fable-5-2",
            "claude-opus-5-5",
            "claude-sonnet-5-5",
            "claude-haiku-5-5",
        )

        /** The `thinking.type` that switches thinking off, for the models that can; the rest always think. */
        val THINKING_OFF: Map<String, String> = mapOf(
            "claude-haiku-5-5" to "disabled",
            "claude-sonnet-5-5" to "between_tools",
        )

        val FAST_MODE_MODELS: Set<String> = setOf("claude-fable-5-2", "claude-opus-5-5")

        /** Models whose safety refusals the API can retry on a fallback model. */
        val FALLBACK_MODELS: Set<String> = setOf("claude-fable-5-2", "claude-opus-5-5", "claude-sonnet-5-5")
    }
}
