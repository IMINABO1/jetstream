package dev.jetstream.core.gemini

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.*
import dev.jetstream.core.attention.Scene
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Native Gemini wire format. Model parts, including opaque thought signatures, stay intact. */
class GeminiModelSession(
    private val http: OkHttpClient,
    private val apiKey: String,
    private val config: AgentConfig,
    private val url: String = endpoint(config.model, true),
) : ModelSession {
    private var history: List<Map<String, Any>> = emptyList()
    private data class PendingCall(val name: String, val wireId: String?)
    private var pending: Map<String, PendingCall> = emptyMap()

    private data class Mark(val history: List<Map<String, Any>>, val pending: Map<String, PendingCall>)
    override fun mark(): Any = Mark(history, pending)
    override fun rewind(mark: Any) { (mark as Mark).let { history = it.history; pending = it.pending } }
    override fun condense(mark: Any, asked: String, done: String) {
        rewind(mark)
        history = history + message("user", listOf(mapOf("text" to asked))) + message("model", listOf(mapOf("text" to done)))
        pending = emptyMap()
    }

    private fun parts(turn: UserTurn): List<Map<String, Any>> = buildList {
        turn.toolResults.forEach { result ->
            val call = pending[result.toolUseId]
                ?: throw ModelException(ModelErrorKind.BAD_REQUEST, "No matching Gemini tool call for ${result.toolUseId}.")
            val response = mapOf<String, Any>(
                "name" to call.name,
                "response" to mapOf(
                    (if (result.isError) "error" else "result") to result.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }.ifEmpty { "Done." },
                ),
            ) + (call.wireId?.let { mapOf("id" to it) } ?: emptyMap())
            add(mapOf("functionResponse" to response))
        }
        turn.toolResults.flatMap { it.parts.filterIsInstance<Part.Image>() }.forEach { add(content(it)) }
        turn.parts.forEach { add(content(it)) }
    }

    override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
        val input = history + message("user", parts(turn))
        val body = mapOf(
            "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to SystemPrompt.text(config.strictApprovals, config.spokenReplies, config.askBeforeDeleting)))),
            "contents" to input,
            "tools" to listOf(mapOf("functionDeclarations" to ToolCatalog.all.map {
                mapOf("name" to it.name, "description" to it.description, "parametersJsonSchema" to it.inputSchema)
            })),
            "generationConfig" to (mapOf<String, Any>("maxOutputTokens" to 16_000) + thinking(config.model, config.quickThinking, config.effort)),
        )
        val started = System.nanoTime()
        var first = 0L
        val returned = mutableListOf<Map<String, Any>>()
        val spoken = StringBuilder()
        var finish = ""
        var usage = Usage()
        exchange(http, apiKey, url, body) { response ->
            val source = response.body?.source() ?: throw ModelException(ModelErrorKind.NETWORK, "Gemini returned an empty response.")
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty() || data == "[DONE]") continue
                if (first == 0L) first = System.nanoTime()
                val chunk = json.readTree(data)
                if (chunk.has("error")) throw ModelException(ModelErrorKind.SERVER, "Gemini could not finish the reply.")
                if (chunk.path("promptFeedback").has("blockReason")) finish = "SAFETY"
                val candidate = chunk.path("candidates").firstOrNull()
                candidate?.path("content")?.path("parts")?.forEach { part ->
                    @Suppress("UNCHECKED_CAST")
                    val raw = json.convertValue(part, Map::class.java) as Map<String, Any>
                    returned += raw
                    if (part.has("text") && !part.path("thought").asBoolean(false)) {
                        val text = part.path("text").asText()
                        spoken.append(text)
                        onText(text)
                    }
                }
                candidate?.path("finishReason")?.asText()?.takeIf { it.isNotEmpty() }?.let { finish = it }
                if (chunk.has("usageMetadata")) usage = usage(chunk.path("usageMetadata"))
            }
        }
        currentCoroutineContext().ensureActive()
        if (finish.isEmpty()) throw ModelException(ModelErrorKind.NETWORK, "The connection dropped before Gemini finished. Try again.")
        val stop = when (finish) {
            "MAX_TOKENS" -> StopKind.MAX_TOKENS
            "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY" -> StopKind.REFUSAL
            "STOP" -> if (returned.any { it.containsKey("functionCall") }) StopKind.TOOL_USE else StopKind.END_TURN
            else -> StopKind.OTHER
        }
        val calls = if (stop == StopKind.TOOL_USE) returned.mapIndexedNotNull { index, part ->
            @Suppress("UNCHECKED_CAST")
            val function = part["functionCall"] as? Map<String, Any> ?: return@mapIndexedNotNull null
            val id = function["id"]?.toString() ?: "gemini_${history.size}_$index"
            @Suppress("UNCHECKED_CAST")
            val args = function["args"] as? Map<String, Any?> ?: emptyMap()
            ToolCall(id, function["name"].toString(), args)
        } else emptyList()
        if (stop == StopKind.END_TURN || stop == StopKind.TOOL_USE) {
            history = history + message("user", parts(turn.settled())) + message("model", returned)
            val wireIds = returned.mapNotNull { (it["functionCall"] as? Map<*, *>)?.get("id")?.toString() }.toSet()
            pending = calls.associate { it.id to PendingCall(it.name, it.id.takeIf(wireIds::contains)) }
        } else if (stop == StopKind.OTHER) {
            throw ModelException(ModelErrorKind.BAD_REQUEST, "Gemini could not finish the reply ($finish).")
        }
        return ModelTurn(spoken.toString().trim(), calls, stop, finish, usage, ReplyTiming(
            if (first == 0L) 0 else (first - started) / 1_000_000, (System.nanoTime() - started) / 1_000_000,
        ))
    }

    companion object {
        internal val json = ObjectMapper()
        internal val shared = OkHttpClient.Builder().followRedirects(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
        fun create(apiKey: String, config: AgentConfig) = GeminiModelSession(shared, apiKey, config)
        internal fun endpoint(model: String, stream: Boolean): String {
            return "https://generativelanguage.googleapis.com/v1beta/models/".toHttpUrl().newBuilder()
                .addPathSegment(model.trim().removePrefix("models/") + if (stream) ":streamGenerateContent" else ":generateContent")
                .apply { if (stream) addQueryParameter("alt", "sse") }.build().toString()
        }
        internal fun thinking(model: String, quick: Boolean, effort: Effort = Effort.LOW): Map<String, Any> {
            val settings = when {
                model == "gemini-helium" || model.startsWith("gemini-4-") || model.startsWith("gemini-3") ->
                    mapOf("thinkingLevel" to if (quick) "LOW" else effort.name)
                model.startsWith("gemini-2.5-") -> mapOf("thinkingBudget" to if (quick && "flash" in model) 0 else -1)
                else -> return emptyMap()
            }
            return mapOf("thinkingConfig" to settings)
        }
        private fun message(role: String, parts: List<Map<String, Any>>) = mapOf("role" to role, "parts" to parts)
        private fun content(part: Part): Map<String, Any> = when (part) {
            is Part.Text -> mapOf("text" to part.text)
            is Part.Image -> mapOf("inlineData" to mapOf("mimeType" to "image/jpeg", "data" to Base64.getEncoder().encodeToString(part.jpeg)))
        }
        private fun usage(node: JsonNode): Usage {
            val cached = node.path("cachedContentTokenCount").asLong()
            return Usage(
                inputTokens = (node.path("promptTokenCount").asLong() - cached).coerceAtLeast(0),
                cacheReadTokens = cached,
                outputTokens = node.path("candidatesTokenCount").asLong() + node.path("thoughtsTokenCount").asLong(),
            )
        }

        /** Cancelling the coroutine also closes a blocked socket read. */
        internal suspend fun <T> exchange(http: OkHttpClient, key: String, url: String, body: Any, read: (okhttp3.Response) -> T): T = coroutineScope {
            val request = Request.Builder().url(url).header("x-goog-api-key", key)
                .post(json.writeValueAsBytes(body).toRequestBody("application/json".toMediaType())).build()
            val call = http.newCall(request)
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                runInterruptible(Dispatchers.IO) {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            val kind = when (response.code) {
                                400, 404 -> ModelErrorKind.BAD_REQUEST
                                401 -> ModelErrorKind.AUTH
                                403 -> ModelErrorKind.PERMISSION
                                429 -> ModelErrorKind.RATE_LIMIT
                                503 -> ModelErrorKind.OVERLOADED
                                else -> ModelErrorKind.SERVER
                            }
                            throw ModelException(kind, "Gemini request failed (HTTP ${response.code}). Check your key, model and quota in Settings.")
                        }
                        read(response)
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw ModelException(ModelErrorKind.NETWORK, "Could not reach Gemini. Check your connection and try again.", e)
            } finally { cancellation.cancel() }
        }
    }
}

class GeminiJudge(
    private val apiKey: String,
    private val model: String,
    private val http: OkHttpClient = GeminiModelSession.shared,
    private val url: String = GeminiModelSession.endpoint(model, false),
) : UtteranceJudge {
    companion object {
        fun create(key: String, model: String): UtteranceJudge = GeminiJudge(key, model)
    }
    override suspend fun judge(utterance: String, scene: Scene): Verdict {
        val body = mapOf(
            "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to Triage.prompt(scene.moment)))),
            "contents" to listOf(mapOf("role" to "user", "parts" to listOf(mapOf("text" to Triage.describe(scene, utterance))))),
            "generationConfig" to (mapOf<String, Any>("maxOutputTokens" to 1024) + GeminiModelSession.thinking(model, true)),
        )
        val reply = GeminiModelSession.exchange(http, apiKey, url, body) { GeminiModelSession.json.readTree(it.body!!.byteStream()) }
        val text = reply.path("candidates").firstOrNull()?.path("content")?.path("parts")
            ?.filter { !it.path("thought").asBoolean(false) }?.joinToString("") { it.path("text").asText("") }.orEmpty()
        return Triage.parse(text, scene.moment)
    }
}
