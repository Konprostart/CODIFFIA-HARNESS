package com.androidharness.app.agent

import com.androidharness.app.data.AppSettings
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Choosing a provider and a model for one delegate, including the two ways it could go wrong
 * quietly: a model argument dropped because a standing setting exists, and an error swallowed
 * into the parent's model.
 */
class SubagentRoutingFixTest {

    private val parent = ProviderConfig("openai", "OpenAI", ProviderType.OPENAI_COMPAT, "https://openai.example/v1", "gpt-4o")
    private val cheap = ProviderConfig("deepseek", "DeepSeek", ProviderType.OPENAI_COMPAT, "https://deepseek.example/v1", "deepseek-chat")

    private fun found(config: ProviderConfig) = ProviderLookup.Found(config, "key-${config.id}") { requested ->
        SubagentModels.match(requested, listOf(config.model, "gpt-4o-mini", "deepseek-reasoner"))
    }

    private fun call(
        requestedProvider: String? = null,
        requestedModel: String? = null,
        configured: suspend () -> SubagentConnection? = { null },
        resolver: (suspend (String) -> SubagentModelResolution)? = { id ->
            SubagentModels.match(id, listOf("gpt-4o", "gpt-4o-mini", "deepseek-chat"))
        },
        providerFor: (suspend (String) -> ProviderLookup)? = null,
    ) = runBlocking {
        SubagentConfiguration.forTask(parent, "parent-key", requestedModel, configured, resolver, requestedProvider, providerFor)
    }

    @Test
    fun `a model named on the call is honoured even when the setting names a provider`() {
        // Before the fix the standing setting returned early and this model was silently ignored.
        val setting = { SubagentConfiguration.configured(AppSettings(subagentProviderId = cheap.id), listOf(parent, cheap)) { "deepseek-key" } }
        val c = runBlocking { SubagentConfiguration.forTask(parent, "parent-key", "gpt-4o-mini", setting, { id -> SubagentModels.match(id, listOf("gpt-4o", "gpt-4o-mini")) }) }
        assertEquals("the setting's provider still serves it", "deepseek", c.config.id)
        assertEquals("but the model is the one asked for", "gpt-4o-mini", c.config.model)
        assertEquals("deepseek-key", c.apiKey)
    }

    @Test
    fun `the setting alone still works when the call names no model`() {
        val setting = { SubagentConfiguration.configured(AppSettings(subagentProviderId = cheap.id), listOf(parent, cheap)) { "deepseek-key" } }
        val c = runBlocking { SubagentConfiguration.forTask(parent, "parent-key", null, setting, null) }
        assertEquals(cheap.copy(model = cheap.model), c.config)
    }

    @Test
    fun `an unavailable model against the setting is refused, never replaced`() {
        val setting = { SubagentConfiguration.configured(AppSettings(subagentProviderId = cheap.id), listOf(parent, cheap)) { "deepseek-key" } }
        try {
            runBlocking { SubagentConfiguration.forTask(parent, "parent-key", "nope-model", setting, { id -> SubagentModels.match(id, listOf("gpt-4o")) }) }
            fail("an unknown model must be refused")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Unknown task model"))
        }
    }

    @Test
    fun `a model without a resolver is not silently accepted`() {
        val setting = { SubagentConfiguration.configured(AppSettings(subagentProviderId = cheap.id), listOf(parent, cheap)) { "deepseek-key" } }
        // Without a resolver the setting's own model is used; the call's model cannot be
        // checked, and the connection is that provider's default rather than a guess.
        val c = runBlocking { SubagentConfiguration.forTask(parent, "parent-key", "gpt-4o-mini", setting, null) }
        assertEquals(cheap.model, c.config.model)
    }

    @Test
    fun `another provider brings its own key and never the parent's`() {
        val c = call(requestedProvider = "deepseek", providerFor = { found(cheap) })
        assertEquals("deepseek", c.config.id)
        assertTrue(c.apiKey != "parent-key")
    }

    @Test
    fun `no arguments inherits the parent exactly`() {
        val c = call()
        assertEquals(parent, c.config)
        assertEquals("parent-key", c.apiKey)
    }
}
