package com.androidharness.app.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the app asks a provider for token usage.
 *
 * A bare local server rejects `stream_options`, so the request must stay conservative — but
 * 9Router answers it on loopback and without it every 9Router request would be recorded as
 * zero tokens.
 */
class UsageAccountingTest {

    private fun supports(baseUrl: String) = OpenAiCompatProvider(
        okhttp3.OkHttpClient(),
        kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
    ).supportsUsageAccounting(baseUrl)

    @Test
    fun `a cloud endpoint is asked for usage`() {
        assertTrue(supports("https://api.openai.com/v1"))
        assertTrue(supports("https://api.deepseek.com/v1"))
    }

    @Test
    fun `a bare local server is not asked`() {
        assertFalse("llama.cpp rejects unknown fields", supports("http://127.0.0.1:8080/v1"))
        assertFalse("ollama", supports("http://localhost:11434/v1"))
        assertFalse("lan box", supports("http://192.168.1.20:8000/v1"))
    }

    @Test
    fun `9Router on loopback is asked, because it proxies real models`() {
        val port = com.androidharness.app.router.NineRouterManager.PORT
        assertTrue(supports("http://127.0.0.1:$port/v1"))
        assertTrue(supports("http://localhost:$port/v1"))
        assertTrue(supports("http://[::1]:$port/v1"))
    }

    @Test
    fun `another loopback port is still treated as a local model server`() {
        val port = com.androidharness.app.router.NineRouterManager.PORT
        assertFalse(supports("http://127.0.0.1:${port + 1}/v1"))
        assertFalse("a different host on the same port is not 9Router", supports("http://192.168.1.5:$port/v1"))
    }

    @Test
    fun `the detection ignores scheme case and a path`() {
        val port = com.androidharness.app.router.NineRouterManager.PORT
        assertTrue(supports("HTTP://127.0.0.1:$port/v1/chat/completions"))
    }
}
