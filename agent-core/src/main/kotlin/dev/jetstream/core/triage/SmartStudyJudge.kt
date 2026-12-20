package dev.jetstream.core.triage

import dev.jetstream.core.agent.*
import dev.jetstream.core.cancellableHttp
import dev.jetstream.core.attention.Scene
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** Uses the user's Azure deployment; no separate OpenAI account is needed. */
class SmartStudyJudge(
    private val key: String,
    private val deployment: String,
    private val endpoint: String,
    private val http: OkHttpClient = azureHttp,
) : UtteranceJudge {
    companion object {
        private val azureHttp = Judges.http.newBuilder().followRedirects(false).build()
        fun create(key: String, deployment: String, endpoint: String): UtteranceJudge = SmartStudyJudge(key, deployment, endpoint)
    }
    override suspend fun judge(utterance: String, scene: Scene): Verdict {
        val url = endpoint.toHttpUrl()
        require(url.isHttps || url.host == "localhost" || url.host == "127.0.0.1") { "Use an HTTPS Azure endpoint." }
        val request = Request.Builder().url(url).header("api-key", key)
            .post(Judges.JSON.writeValueAsBytes(mapOf(
                "model" to deployment, "instructions" to Triage.prompt(scene.moment),
                "input" to Triage.describe(scene, utterance), "store" to false, "max_output_tokens" to 1024,
                "reasoning" to mapOf("effort" to "low"),
            )).toRequestBody("application/json".toMediaType())).build()
        val reply = try {
            cancellableHttp(http, request) {
                if (!it.isSuccessful) throw ModelException(ModelErrorKind.SERVER, "SmartStudy speech sorting failed (HTTP ${it.code}).")
                Judges.JSON.readTree(it.body!!.byteStream())
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw ModelException(ModelErrorKind.NETWORK, "Could not reach SmartStudy.", e)
        }
        val text = reply.path("output").filter { it.path("type").asText() == "message" }
            .flatMap { it.path("content").toList() }.joinToString("") { it.path("text").asText("") }
        return Triage.parse(text, scene.moment)
    }
}
