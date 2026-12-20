package dev.jetstream.core.claude

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.InternalServerException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.OverloadedException
import com.anthropic.errors.PaymentRequiredException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.helpers.BetaMessageAccumulator
import com.anthropic.models.ErrorType
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaMessageParam
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.Effort
import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.ModelSession
import dev.jetstream.core.agent.ModelTurn
import dev.jetstream.core.agent.Part
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.agent.ReplyTiming
import dev.jetstream.core.agent.StopKind
import dev.jetstream.core.agent.SystemPrompt
import dev.jetstream.core.agent.Usage
import dev.jetstream.core.agent.UserTurn
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import dev.jetstream.core.tools.ToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.util.Base64

/**
 * A conversation with Claude over the Messages API: streaming, a manual tool loop driven by the
 * caller, strict custom tools, prompt caching, and server-side refusal fallbacks. OpenRouter
 * serves the same API, so it is reached with the same client at a different address; the
 * features only Anthropic offers are left out there.
 */
class ClaudeModelSession(
    private val client: AnthropicClient,
    private val config: AgentConfig,
) : ModelSession {

    private var history: List<BetaMessageParam> = emptyList()

    override fun mark(): Any = history

    @Suppress("UNCHECKED_CAST")
    override fun rewind(mark: Any) {
        history = mark as List<BetaMessageParam>
    }

    // Turns are kept whole while a task runs: this API ties the model's thinking to the turns before it, so those are not edited.
    @Suppress("UNCHECKED_CAST")
    override fun condense(mark: Any, asked: String, done: String) {
        history = MessageCreateParams.builder().model(config.model).maxTokens(1)
            .messages(mark as List<BetaMessageParam>).addUserMessage(asked).addAssistantMessage(done).build().messages()
    }

    @Volatile
    private var firstByteAt = 0L

    override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
        val params = request(turn)
        val started = System.nanoTime()
        warm = warmKey(config) to started
        firstByteAt = 0
        val (message, cost) = try {
            runInterruptible(Dispatchers.IO) { stream(params, onText) }
        } catch (e: AnthropicException) {
            currentCoroutineContext().ensureActive()
            throw ClaudeErrors.toModelException(e, config.provider)
        }
        val timing = ReplyTiming(
            firstByteMs = if (firstByteAt == 0L) 0 else (firstByteAt - started) / 1_000_000,
            totalMs = (System.nanoTime() - started) / 1_000_000,
        )
        val stop = stopKind(message)
        if (stop == StopKind.REFUSAL || stop == StopKind.MAX_TOKENS) {
            return ModelTurn(text(message), emptyList(), stop, refusalDetail(message), usage(message, cost), timing)
        }
        history = params.toBuilder().addMessage(message).build().messages()
        return ModelTurn(text(message), toolCalls(message), stop, usage = usage(message, cost), timing = timing)
    }

    private fun usage(message: BetaMessage, cost: Double?): Usage = message.usage().let {
        Usage(
            inputTokens = it.inputTokens(),
            cacheReadTokens = it.cacheReadInputTokens().orElse(0L),
            cacheWriteTokens = it.cacheCreationInputTokens().orElse(0L),
            outputTokens = it.outputTokens(),
            costUsd = cost,
        )
    }

    private fun number(value: JsonValue): Double? = try {
        value.convert(Double::class.javaObjectType)
    } catch (e: RuntimeException) {
        null
    }

    /** The message, and the cost in dollars when the provider reports one (OpenRouter does, in the usage of the last event). */
    private fun stream(params: MessageCreateParams, onText: (String) -> Unit): Pair<BetaMessage, Double?> {
        val accumulator = BetaMessageAccumulator.create()
        var cost: Double? = null
        client.beta().messages().createStreaming(params).use { response ->
            response.stream().forEach { event ->
                if (firstByteAt == 0L) firstByteAt = System.nanoTime()
                accumulator.accumulate(event)
                event.contentBlockDelta().ifPresent { delta ->
                    delta.delta().text().ifPresent { onText(it.text()) }
                }
                event.messageStart().ifPresent { start ->
                    start.message().usage()._additionalProperties()["cost"]?.let(::number)?.let { cost = it }
                }
                event.messageDelta().ifPresent { delta ->
                    delta.usage()._additionalProperties()["cost"]?.let(::number)?.let { cost = it }
                }
            }
        }
        return try {
            accumulator.message() to cost
        } catch (e: IllegalStateException) {
            // The connection closed without an error before the final event arrived.
            throw ModelException(ModelErrorKind.NETWORK, "The connection dropped before Claude finished. Try again.", e)
        }
    }

    private fun request(turn: UserTurn): MessageCreateParams {
        val builder = MessageCreateParams.builder()
            .model(config.model)
            .maxTokens(if (config.provider == Provider.OPENROUTER) OPENROUTER_MAX_TOKENS else MAX_TOKENS)
            // Its own breakpoint, so a new task reads the tools and instructions from cache instead of paying for them again.
            .systemOfBetaTextBlockParams(
                listOf(
                    BetaTextBlockParam.builder()
                        .text(SystemPrompt.text(config.strictApprovals, config.spokenReplies, config.askBeforeDeleting))
                        .cacheControl(BetaCacheControlEphemeral.builder().build())
                        .build()
                )
            )
            .cacheControl(BetaCacheControlEphemeral.builder().build())
            .outputConfig(BetaOutputConfig.builder().effort(effort(config.effort)).build())
            .messages(history)
            .addUserMessageOfContentBlockParams(ClaudeContent.blocks(turn))
        TOOLS.forEach { builder.addTool(it) }
        val direct = config.provider == Provider.ANTHROPIC
        if (direct && config.model in AgentConfig.FALLBACK_MODELS) {
            builder.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault()
        }
        if (direct && config.fastMode && config.model in AgentConfig.FAST_MODE_MODELS) {
            builder.speed(MessageCreateParams.Speed.FAST)
        }
        if (direct && config.quickThinking) {
            AgentConfig.THINKING_OFF[config.model]?.let {
                builder.putAdditionalBodyProperty("thinking", JsonValue.from(mapOf("type" to it)))
            }
        }
        return builder.build()
    }

    private fun stopKind(message: BetaMessage): StopKind = when (message.stopReason().orElse(null)) {
        BetaStopReason.END_TURN, BetaStopReason.STOP_SEQUENCE -> StopKind.END_TURN
        BetaStopReason.TOOL_USE -> StopKind.TOOL_USE
        BetaStopReason.MAX_TOKENS, BetaStopReason.MODEL_CONTEXT_WINDOW_EXCEEDED -> StopKind.MAX_TOKENS
        BetaStopReason.REFUSAL -> StopKind.REFUSAL
        else -> StopKind.OTHER
    }

    private fun refusalDetail(message: BetaMessage): String? =
        message.stopDetails().flatMap { it.category() }.map { "category: $it" }.orElse(null)

    private fun text(message: BetaMessage): String =
        message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("").trim()

    private fun toolCalls(message: BetaMessage): List<ToolCall> = message.content().mapNotNull { block ->
        block.toolUse().orElse(null)?.let { use ->
            val input = try {
                use._input().convert(Map::class.java)
            } catch (e: RuntimeException) {
                null
            }
            ToolCall(use.id(), use.name(), input.orEmpty().entries.associate { it.key.toString() to it.value })
        }
    }

    companion object {
        /** Streaming lifts the HTTP timeout concern, so the cap only has to be roomy. */
        const val MAX_TOKENS = 32_000L

        /**
         * OpenRouter refuses a request unless the account could pay for every token of this cap,
         * so a roomy cap locks out accounts with a small balance. Replies here are short.
         */
        const val OPENROUTER_MAX_TOKENS = 4_096L

        /** The SDK adds /v1/messages to this. */
        const val OPENROUTER_BASE_URL = "https://openrouter.ai/api"

        private var shared: Triple<String, Provider, AnthropicClient>? = null

        /** One client per key, so every conversation reuses the connection that is already open. */
        @Synchronized
        private fun client(apiKey: String, provider: Provider): AnthropicClient {
            shared?.let { (key, forProvider, client) -> if (key == apiKey && forProvider == provider) return client }
            val builder = when (provider) {
                Provider.ANTHROPIC -> AnthropicOkHttpClient.builder().apiKey(apiKey)
                Provider.OPENROUTER -> openRouter(AnthropicOkHttpClient.builder(), apiKey)
                Provider.OPENAI, Provider.GEMINI, Provider.SMARTSTUDY -> error("This provider has its own ModelSession")
            }
            return builder.build().also { shared = Triple(apiKey, provider, it) }
        }

        internal fun sharedClient(apiKey: String, provider: Provider): AnthropicClient = client(apiKey, provider)

        fun create(apiKey: String, config: AgentConfig): ClaudeModelSession = ClaudeModelSession(client(apiKey, config.provider), config)

        @Volatile
        private var warm: Pair<String, Long>? = null

        private fun warmKey(config: AgentConfig) = "${config.provider}/${config.model}/${config.strictApprovals}/${config.askBeforeDeleting}"

        /**
         * Sends the tools and instructions ahead of the first request, with a one-token reply. That
         * opens the connection and puts the fixed part of the prompt in the cache, so the request
         * that follows starts answering sooner. Skipped while both are still warm from recent use.
         */
        suspend fun warm(apiKey: String, config: AgentConfig) {
            if (config.provider != Provider.ANTHROPIC) return
            val key = warmKey(config)
            warm?.let { (warmed, at) -> if (warmed == key && System.nanoTime() - at < WARM_FOR_NANOS) return }
            warm = key to System.nanoTime()
            try {
                runInterruptible(Dispatchers.IO) {
                    val session = ClaudeModelSession(client(apiKey, config.provider), config)
                    val request = session.request(UserTurn(parts = listOf(Part.Text(".")))).toBuilder().maxTokens(1).build()
                    session.client.beta().messages().create(request)
                }
            } catch (e: AnthropicException) {
                // The request that follows will report whatever is wrong.
                warm = null
            }
        }

        /** The cache keeps an entry for five minutes after its last use. */
        private const val WARM_FOR_NANOS = 240_000_000_000L

        /** OpenRouter takes its key as a bearer token, and uses the title to label the app on its side. */
        fun openRouter(builder: AnthropicOkHttpClient.Builder, apiKey: String): AnthropicOkHttpClient.Builder =
            builder.baseUrl(OPENROUTER_BASE_URL).authToken(apiKey).putHeader("X-OpenRouter-Title", "JetStream")

        private val TOOLS: List<BetaTool> = ToolCatalog.all.map(ClaudeContent::tool)

        private fun effort(effort: Effort): BetaOutputConfig.Effort = when (effort) {
            Effort.LOW -> BetaOutputConfig.Effort.LOW
            Effort.MEDIUM -> BetaOutputConfig.Effort.MEDIUM
            Effort.HIGH -> BetaOutputConfig.Effort.HIGH
        }
    }
}

internal object ClaudeContent {
    fun tool(spec: ToolSpec): BetaTool {
        @Suppress("UNCHECKED_CAST")
        val properties = spec.inputSchema["properties"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val required = spec.inputSchema["required"] as List<String>
        val propertiesBuilder = BetaTool.InputSchema.Properties.builder()
        properties.forEach { (name, schema) -> propertiesBuilder.putAdditionalProperty(name, JsonValue.from(schema)) }
        return BetaTool.builder()
            .name(spec.name)
            .description(spec.description)
            .strict(spec.strict)
            .inputSchema(
                BetaTool.InputSchema.builder()
                    .properties(propertiesBuilder.build())
                    .required(required)
                    .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                    .build()
            )
            .build()
    }

    /**
     * Tool results first, then free content, as the API requires within one user message. A failed
     * result may only hold text, so a screenshot attached to one is sent as free content instead.
     */
    fun blocks(turn: UserTurn): List<BetaContentBlockParam> = buildList {
        val displaced = ArrayList<Part>()
        turn.toolResults.forEach { result ->
            val kept = if (result.isError) result.parts.filterIsInstance<Part.Text>() else result.parts
            if (result.isError) displaced += result.parts.filterIsInstance<Part.Image>()
            add(
                BetaContentBlockParam.ofToolResult(
                    BetaToolResultBlockParam.builder()
                        .toolUseId(result.toolUseId)
                        .isError(result.isError)
                        .contentOfBlocks(kept.map(::resultBlock))
                        .build()
                )
            )
        }
        (displaced + turn.parts).forEach { part ->
            add(
                when (part) {
                    is Part.Text -> BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(part.text).build())
                    is Part.Image -> BetaContentBlockParam.ofImage(image(part))
                }
            )
        }
    }

    private fun resultBlock(part: Part): BetaToolResultBlockParam.Content.Block = when (part) {
        is Part.Text -> BetaToolResultBlockParam.Content.Block.ofText(BetaTextBlockParam.builder().text(part.text).build())
        is Part.Image -> BetaToolResultBlockParam.Content.Block.ofImage(image(part))
    }

    private fun image(part: Part.Image): BetaImageBlockParam = BetaImageBlockParam.builder()
        .source(
            BetaBase64ImageSource.builder()
                .mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
                .data(Base64.getEncoder().encodeToString(part.jpeg))
                .build()
        )
        .build()
}

internal object ClaudeErrors {
    /** Most specific first, so each failure keeps the message a person can act on. */
    fun toModelException(e: AnthropicException, provider: Provider = Provider.ANTHROPIC): ModelException {
        val who = provider.label
        return when (e) {
            is UnauthorizedException ->
                ModelException(ModelErrorKind.AUTH, "$who rejected the API key. Check it in JetStream's settings.", e)
            is PermissionDeniedException ->
                ModelException(ModelErrorKind.PERMISSION, "This API key is not allowed to use the selected model.", e)
            is PaymentRequiredException ->
                ModelException(
                    ModelErrorKind.PERMISSION,
                    "The $who account needs credit or a payment method." +
                        e.apiMessage().map { " $who says: " + it.take(240) }.orElse(""),
                    e,
                )
            is NotFoundException ->
                ModelException(ModelErrorKind.BAD_REQUEST, "The selected model was not found. Pick another in settings.", e)
            is RateLimitException ->
                ModelException(ModelErrorKind.RATE_LIMIT, "Rate limit reached. Wait a moment and try again.", e)
            is OverloadedException ->
                ModelException(ModelErrorKind.OVERLOADED, "Claude is overloaded right now. Try again shortly.", e)
            is BadRequestException -> ModelException(
                ModelErrorKind.BAD_REQUEST,
                "The request was rejected: " + e.apiMessage().orElse("invalid request").take(200),
                e,
            )
            is InternalServerException ->
                ModelException(ModelErrorKind.SERVER, "$who had a server error. Try again shortly.", e)
            is AnthropicServiceException -> when (e.type().orElse(null)) {
                ErrorType.RATE_LIMIT_ERROR -> ModelException(ModelErrorKind.RATE_LIMIT, "Rate limit reached. Wait a moment and try again.", e)
                ErrorType.OVERLOADED_ERROR -> ModelException(ModelErrorKind.OVERLOADED, "Claude is overloaded right now. Try again shortly.", e)
                ErrorType.AUTHENTICATION_ERROR ->
                    ModelException(ModelErrorKind.AUTH, "$who rejected the API key. Check it in JetStream's settings.", e)
                else -> ModelException(ModelErrorKind.UNKNOWN, "$who returned an error (${e.statusCode()}).", e)
            }
            is AnthropicIoException ->
                ModelException(ModelErrorKind.NETWORK, "Could not reach $who. Check the internet connection.", e)
            else -> ModelException(ModelErrorKind.UNKNOWN, "Something went wrong talking to $who.", e)
        }
    }
}
