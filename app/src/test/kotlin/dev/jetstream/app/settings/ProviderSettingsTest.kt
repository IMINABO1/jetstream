package dev.jetstream.app.settings

import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.Provider
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderSettingsTest {
    @Test fun `switching providers keeps their separate models and Azure endpoint`() {
        val settings = AppSettings(geminiModel = "gemini-helium", smartStudyDeployment = "my-sol", smartStudyEndpoint = "https://example.com/openai/v1/responses")
        val azure = settings.copy(provider = Provider.SMARTSTUDY).agentConfig()
        assertEquals("my-sol", azure.model)
        assertEquals(settings.smartStudyEndpoint, azure.smartStudyEndpoint)
        assertEquals("gemini-helium", settings.copy(provider = Provider.GEMINI).activeModel)
        assertEquals(Provider.SMARTSTUDY.defaultModel, settings.copy(provider = Provider.SMARTSTUDY, smartStudyDeployment = " ").activeModel)
        assertEquals(AgentConfig.SMARTSTUDY_ENDPOINT, settings.copy(smartStudyEndpoint = "").agentConfig().smartStudyEndpoint)
    }
}
