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
 * Letting one `task` call run on a different provider than the conversation.
 *
 * The rules are checked at the point where the subagent's connection is built, because that
 * is where a wrong choice would otherwise reach a real request.
 */
class SubagentProviderSelectionTest {

    private val parent = ProviderConfig("openai", "OpenAI", ProviderType.OPENAI_COMPAT, "https://openai.example/v1", "gpt-4o")
    private val deepseek = ProviderConfig("deepseek", "DeepSeek", ProviderType.OPENAI_COMPAT, "https://deepseek.example/v1", "deepseek-chat")
    private val ollama = ProviderConfig("local", "Local", ProviderType.OPENAI_COMPAT, "http://127.0.0.1:11434/v1", "qwen3")

    private fun found(config: ProviderConfig, key: String = "key-${config.id}", models: List<String> = listOf(config.model)) =
        ProviderLookup.Found(config, key) { requested -> SubagentModels.match(requested, models) }

    /** A provider whose catalog cannot be read; the explicit model must then be refused. */
    private fun brokenCatalog(config: ProviderConfig) =
        ProviderLookup.Found(config, "key-${config.id}") { SubagentModelResolution.Failed("catalog down") }

    private fun lookups(vararg entries: Pair<String, ProviderLookup>) = { id: String ->
        entries.firstOrNull { it.first == id }?.second
            ?: ProviderLookup.Unknown(entries.map { it.first })
    }

    private fun call(
        requestedProvider: String? = null,
        requestedModel: String? = null,
        providerFor: (suspend (String) -> ProviderLookup)? = null,
        configured: suspend () -> SubagentConnection? = { null },
        resolver: (suspend (String) -> SubagentModelResolution)? = { id -> SubagentModels.match(id, listOf("gpt-4o", "gpt-4o-mini")) },
    ) = runBlocking {
        SubagentConfiguration.forTask(
            parent = parent, parentKey = "parent-key",
            requestedModel = requestedModel, configured = configured, resolver = resolver,
            requestedProvider = requestedProvider, providerFor = providerFor,
        )
    }

    @Test
    fun `no arguments inherit the parent provider and model`() {
        val c = call()
        assertEquals(parent, c.config)
        assertEquals("parent-key", c.apiKey)
    }

    @Test
    fun `another model on the same provider keeps the parent credentials`() {
        val c = call(requestedModel = "gpt-4o-mini")
        assertEquals("openai", c.config.id)
        assertEquals("gpt-4o-mini", c.config.model)
        assertEquals("parent-key", c.apiKey)
    }

    @Test
    fun `another provider runs on its own credentials and default model`() {
        val c = call(requestedProvider = "deepseek", providerFor = lookups("deepseek" to found(deepseek)))
        assertEquals("deepseek", c.config.id)
        assertEquals("deepseek-chat", c.config.model)
        assertEquals("key-deepseek", c.apiKey)
        // The parent's key must never travel to the other provider.
        assertTrue(c.apiKey != "parent-key")
    }

    @Test
    fun `provider and model together are checked against that provider's catalog`() {
        val c = call(
            requestedProvider = "deepseek",
            requestedModel = "deepseek-reasoner",
            providerFor = lookups("deepseek" to found(deepseek, models = listOf("deepseek-chat", "deepseek-reasoner"))),
        )
        assertEquals("deepseek-reasoner", c.config.model)

        // A model that exists on the parent but not on the chosen provider is refused.
        try {
            call(
                requestedProvider = "deepseek",
                requestedModel = "gpt-4o-mini",
                providerFor = lookups("deepseek" to found(deepseek, models = listOf("deepseek-chat"))),
            )
            fail("a model outside the chosen provider's catalog must be refused")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("deepseek-chat"))
        }
    }

    @Test
    fun `a local provider can serve a delegated task`() {
        val c = call(requestedProvider = "local", providerFor = lookups("local" to found(ollama, key = "local-key")))
        assertEquals("local", c.config.id)
        assertEquals("qwen3", c.config.model)
    }

    @Test
    fun `an unknown provider is refused with the ids the user has`() {
        try {
            call(requestedProvider = "nope", providerFor = lookups("openai" to found(parent), "deepseek" to found(deepseek)))
            fail("unknown provider must be refused")
        } catch (e: IllegalStateException) {
            assertTrue("names the choices", e.message!!.contains("openai"))
            assertTrue(e.message!!.contains("deepseek"))
        }
    }

    @Test
    fun `a provider without credentials is refused, not replaced by the parent`() {
        try {
            call(requestedProvider = "deepseek", providerFor = lookups("deepseek" to ProviderLookup.NoCredentials("deepseek")))
            fail("a provider with no key must be refused")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("authentication"))
        }
    }

    @Test
    fun `provider overrides are unavailable without a resolver`() {
        try {
            call(requestedProvider = "deepseek", providerFor = null)
            fail("no resolver must refuse, not silently use the parent")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("not available"))
        }
    }

    @Test
    fun `a catalog failure for the chosen provider is reported, not ignored`() {
        // Without a model, the provider's own default runs: no catalog read is needed.
        val c = call(requestedProvider = "deepseek", providerFor = lookups("deepseek" to brokenCatalog(deepseek)))
        assertEquals("deepseek-chat", c.config.model)

        // With one, the catalog decides, and its failure is the answer.
        try {
            call(
                requestedProvider = "deepseek",
                requestedModel = "other",
                providerFor = lookups("deepseek" to brokenCatalog(deepseek)),
            )
            fail("a failed catalog check must refuse the model")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("catalog down"))
        }
    }

    @Test
    fun `the sub-agent setting still applies when the task names no provider`() {
        val setting = AppSettings(subagentProviderId = "local", subagentModel = "qwen3")
        val c = call(configured = {
            SubagentConfiguration.configured(setting, listOf(parent, ollama)) { "local-key" }
        })
        assertEquals("local", c.config.id)
        assertEquals("qwen3", c.config.model)
    }

    @Test
    fun `an explicit provider on the call wins over the standing sub-agent setting`() {
        val setting = AppSettings(subagentProviderId = "openai", subagentModel = "gpt-4o")
        val c = call(
            requestedProvider = "deepseek",
            providerFor = lookups("deepseek" to found(deepseek)),
            configured = { SubagentConfiguration.configured(setting, listOf(parent, deepseek)) { "openai-key" } },
        )
        assertEquals("deepseek", c.config.id)
    }

    @Test
    fun `an old task call without new arguments keeps working`() {
        // Backward compatibility: the only argument an existing caller ever sent was `prompt`.
        val c = call(requestedProvider = null, requestedModel = null, providerFor = null)
        assertEquals(parent, c.config)
    }
}
