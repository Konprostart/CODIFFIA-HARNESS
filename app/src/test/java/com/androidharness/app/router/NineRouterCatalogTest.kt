package com.androidharness.app.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bundled provider list and how the Add provider screen uses it.
 *
 * The catalogue itself is checked as text, because the JVM tests have no Android resources:
 * the JSON is read from the source tree it ships in, so a broken or hand-edited file fails
 * here rather than on a phone.
 */
class NineRouterCatalogTest {

    private val json: String by lazy {
        // Gradle runs unit tests with the module as the working directory, as the other tests here do.
        listOf("src/main/res/raw/nine_router_providers.json", "app/src/main/res/raw/nine_router_providers.json")
            .map { java.io.File(it) }
            .firstOrNull { it.isFile }
            ?.readText()
            ?: error("nine_router_providers.json not found from ${java.io.File(".").absolutePath}")
    }

    private val providers: List<NineRouterProvider> by lazy {
        kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromString<NineRouterCatalogJson>(json).providers
    }

    @kotlinx.serialization.Serializable
    private data class NineRouterCatalogJson(val providers: List<NineRouterProvider> = emptyList())

    @Test
    fun `the catalogue holds the confirmed 9Router providers`() {
        assertEquals("93 API-key and 4 free providers", 97, providers.size)
        assertEquals(92, providers.count { it.category == "apikey" })
        assertEquals(4, providers.count { it.category == "free" })
        // The local Ollama endpoint is the one API-key category provider with no key.
        assertEquals(1, providers.count { it.category == "free-nokey" })
    }

    @Test
    fun `every id is unique and stable`() {
        val ids = providers.map { it.id }
        assertEquals("ids must not repeat", ids.size, ids.distinct().size)
        assertTrue(providers.all { it.id.isNotBlank() && it.name.isNotBlank() })
    }

    @Test
    fun `oauth providers are deliberately absent`() {
        // These need a browser login, not a key, and this flow cannot do that.
        for (oauth in listOf("claude", "codex", "cursor", "github", "gitlab", "antigravity", "zed")) {
            assertFalse("$oauth is OAuth-only and must not be offered here", providers.any { it.id == oauth })
        }
    }

    @Test
    fun `the providers that need more than a key are marked`() {
        val ollama = providers.single { it.id == "ollama-local" }
        assertFalse("Ollama needs no key", ollama.apiKeyRequired)
        assertFalse(ollama.connectableWithKey)

        for (selfHosted in listOf("selfhosted-tts", "selfhosted-stt", "selfhosted-embedding")) {
            val p = providers.single { it.id == selfHosted }
            assertTrue("$selfHosted needs a server root", p.baseUrlRequired)
            assertFalse("$selfHosted cannot be connected with a key alone", p.connectableWithKey)
        }

        for (bedrock in listOf("bedrock", "bedrock-xai")) {
            val p = providers.single { it.id == bedrock }
            assertTrue("$bedrock accepts a profile instead of a key", p.profileRequired)
            assertFalse("$bedrock cannot be connected with a key alone", p.connectableWithKey)
        }
    }

    @Test
    fun `standard providers are connectable with a key alone`() {
        for (standard in listOf("openai", "anthropic", "deepseek", "groq", "mistral", "together")) {
            val p = providers.single { it.id == standard }
            assertTrue("$standard takes an API key", p.apiKeyRequired)
            assertFalse("$standard needs no base URL", p.baseUrlRequired)
            assertTrue("$standard is offered in the simple flow", p.connectableWithKey)
        }
    }

    @Test
    fun `the screen offers only the key-only providers`() {
        val connectable = NineRouterCatalogLoader.connectable(providers)
        assertTrue(connectable.all { it.apiKeyRequired && !it.baseUrlRequired })
        assertFalse("Ollama stays out of the key flow", connectable.any { it.id == "ollama-local" })
        assertFalse(connectable.any { it.id == "bedrock" })
        assertEquals(providers.size - NineRouterCatalogLoader.needingSetup(providers).size, connectable.size)
    }

    @Test
    fun `search matches id and name, and ignores case`() {
        val all = NineRouterCatalogLoader.search(providers, "")
        assertEquals("a blank query keeps everything", providers.size, all.size)
        val deepseek = NineRouterCatalogLoader.search(providers, "DEEPSEEK")
        assertTrue(deepseek.any { it.id == "deepseek" })
        assertTrue("the name matches too", deepseek.any { it.name.contains("DeepSeek", true) })
        assertTrue(NineRouterCatalogLoader.search(providers, "zzzz-none").isEmpty())
    }

    @Test
    fun `the snapshot names the 9Router version it came from`() {
        assertTrue("a stale list must be visible", json.contains("\"_nineRouterVersion\": \"0.5.128\""))
    }
}
