package dev.jetstream.core

import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.*
import dev.jetstream.core.openai.OpenAiModelSession
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class AzureModelSessionTest {
    @Test fun `Azure requires a user-provided deployment and HTTPS endpoint`() = runBlocking {
        for (config in listOf(
            AgentConfig(provider = Provider.AZURE, model = ""),
            AgentConfig(provider = Provider.AZURE, model = "test-deployment", azureEndpoint = ""),
        )) {
            val error = assertFailsWith<ModelException> {
                OpenAiModelSession(OkHttpClient(), "test-key", config).send(UserTurn(parts = listOf(Part.Text("hi"))))
            }
            assertEquals(ModelErrorKind.BAD_REQUEST, error.kind)
        }
    }

    @Test fun `Azure validation errors preserve the full message and identify the unsupported parameter`() {
        val message = "Unsupported value: " + "details ".repeat(100) + "END OF ERROR"
        val body = ObjectMapper().writeValueAsString(mapOf("error" to mapOf(
            "message" to message, "code" to "unsupported_value", "param" to "reasoning.effort",
        )))
        val error = OpenAiModelSession.failure(400, body, Provider.AZURE.label)
        assertEquals(ModelErrorKind.BAD_REQUEST, error.kind)
        assertTrue(error.userMessage.contains(message))
        assertTrue(error.userMessage.contains("HTTP 400"))
        assertTrue(error.userMessage.contains("reasoning.effort"))
    }

    @Test fun `Azure endpoint uses its own key deployment and compatible image options`() = runBlocking {
        for ((quick, expectedEffort) in listOf(true to "low", false to "high")) {
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setBody("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hello\"}]}]}}\n\n"))
            val config = AgentConfig(provider = Provider.AZURE, model = "test-deployment", priorityTier = true,
                quickThinking = quick, effort = Effort.HIGH,
                azureEndpoint = server.url("/openai/v1/responses").newBuilder().host("127.0.0.1").build().toString())
            val result = OpenAiModelSession(OkHttpClient(), "azure-test", config).send(UserTurn(parts = listOf(Part.Text("hi"), Part.Image(byteArrayOf(1)))))
            assertEquals("Hello", result.text)
            val request = server.takeRequest()
            assertEquals("/openai/v1/responses", request.path)
            assertEquals("azure-test", request.getHeader("api-key"))
            assertNull(request.getHeader("Authorization"))
            val body = ObjectMapper().readTree(request.body.readUtf8())
            assertEquals("test-deployment", body["model"].asText())
            assertEquals(expectedEffort, body["reasoning"]["effort"].asText())
            assertFalse(body.has("service_tier"))
            assertFalse(body.has("prompt_cache_key"))
            assertEquals("high", body["input"][0]["content"][1]["detail"].asText())
            assertFalse(body["store"].asBoolean())
        }
        }
    }
}
