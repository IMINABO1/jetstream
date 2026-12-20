package dev.jetstream.core

import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.SpeechKind
import dev.jetstream.core.attention.Moment
import dev.jetstream.core.attention.Scene
import dev.jetstream.core.gemini.GeminiJudge
import dev.jetstream.core.triage.SmartStudyJudge
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProviderJudgesTest {
    @Test fun `Gemini sorts speech with its own key and existing scene prompt`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":"REQUEST"}]}}]}"""))
            val judge = GeminiJudge("google-key", "gemini-helium", OkHttpClient(), server.url("/generate").toString())
            assertEquals(SpeechKind.REQUEST, judge.judge("open settings", Scene(Moment.Idle)).kind)
            val request = server.takeRequest()
            assertEquals("google-key", request.getHeader("x-goog-api-key"))
            val body = ObjectMapper().readTree(request.body.readUtf8())
            assertTrue(body["contents"][0]["parts"][0]["text"].asText().contains("open settings"))
            assertFalse(body.has("tools"))
        }
    }

    @Test fun `SmartStudy sorts speech through Azure without an OpenAI key`() = runBlocking {
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setBody("""{"output":[{"type":"message","content":[{"type":"output_text","text":"CORRECTION"}]}]}"""))
            val judge = SmartStudyJudge("azure-key", "sol-deployment", server.url("/responses").newBuilder().host("127.0.0.1").build().toString(), OkHttpClient())
            assertEquals(SpeechKind.CORRECTION, judge.judge("not that one", Scene(Moment.Working("open settings"))).kind)
            val request = server.takeRequest()
            assertEquals("azure-key", request.getHeader("api-key"))
            val body = ObjectMapper().readTree(request.body.readUtf8())
            assertEquals("sol-deployment", body["model"].asText())
            assertEquals("low", body["reasoning"]["effort"].asText())
            assertFalse(body["store"].asBoolean())
        }
    }
}
