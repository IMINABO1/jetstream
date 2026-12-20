package dev.jetstream.app.settings

import dev.jetstream.core.agent.Provider
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderSettingsTest {
    @Test fun `self-provided Azure starts with no endpoint or deployment`() {
        val settings = AppSettings(provider = Provider.AZURE)
        assertEquals("", settings.azureEndpoint)
        assertEquals("", settings.azureDeployment)
        assertEquals("", settings.activeModel)
        assertEquals("", settings.agentConfig().model)
        assertEquals("", settings.agentConfig().azureEndpoint)
    }

    @Test fun `switching providers keeps their separate models and Azure endpoint`() {
        val settings = AppSettings(geminiModel = "gemini-helium", azureDeployment = "my-deployment", azureEndpoint = "https://example.com/openai/v1/responses")
        val azure = settings.copy(provider = Provider.AZURE).agentConfig()
        assertEquals("my-deployment", azure.model)
        assertEquals(settings.azureEndpoint, azure.azureEndpoint)
        assertEquals("gemini-helium", settings.copy(provider = Provider.GEMINI).activeModel)
        assertEquals(Provider.AZURE.defaultModel, settings.copy(provider = Provider.AZURE, azureDeployment = " ").activeModel)
        assertEquals("", settings.copy(azureEndpoint = "").agentConfig().azureEndpoint)
    }
}
