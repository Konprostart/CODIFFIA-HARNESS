package com.androidharness.app.router

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The 9Router control client's key change and delete, against a local stand-in for the server.
 *
 * The routes come from 9Router's own source: `PUT /api/providers/[id]` with `{apiKey}` and
 * `DELETE /api/providers/[id]`. These tests pin the method, the path, the body and every way
 * the server can answer (200, 401, 404, 400, 500), because the screen's notices and the
 * "nothing changed" promises depend on telling them apart. No real key is used and nothing
 * leaves the loopback interface.
 */
class NineRouterKeyAndDeleteTest {

    private lateinit var server: MockWebServer
    private lateinit var data: File

    /** A key with a real vendor prefix, built from parts so no scanner mistakes it for one. */
    private val key = "sk-proj-" + "Bb1".repeat(12)

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
        data = createTempDirectory("9router-test").toFile()
    }

    @After
    fun stop() {
        server.shutdown()
        data.deleteRecursively()
    }

    /**
     * The real client, aimed at the stand-in. The token it sends is derived from the machine id
     * and the cli secret it creates on first use, so every call here goes through the same
     * authentication path production uses.
     */
    private fun control() = NineRouterControl(data, baseUrl = server.url("/").toString().trimEnd('/'))

    private fun respond(code: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body).setHeader("Content-Type", "application/json"))
    }

    private fun next(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request was sent")

    @Test
    fun `a new key is a PUT to the connection route carrying only apiKey`() {
        respond(200, """{"connection":{"id":"conn-1","provider":"openai","name":"CODIFFIA · OpenAI"}}""")
        val result = control().updateProviderKey("conn-1", key)

        val request = next()
        assertEquals("PUT", request.method)
        assertEquals("/api/providers/conn-1", request.path)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"apiKey\""))
        assertTrue(body.contains(key))
        // A PUT that also sent a name would rename the person's connection behind their back.
        assertFalse(body.contains("\"name\""))
        assertTrue(result is NineRouterKeyChange.Updated)
        assertEquals("conn-1", (result as NineRouterKeyChange.Updated).connection.id)
    }

    @Test
    fun `the key is not part of any result`() {
        respond(200, """{"connection":{"id":"conn-1","provider":"openai","name":"x"}}""")
        val result = control().updateProviderKey("conn-1", key)
        assertFalse(result.toString().contains(key))
    }

    @Test
    fun `a missing connection is NotFound, never Updated`() {
        respond(404, """{"error":"Connection not found"}""")
        assertTrue(control().updateProviderKey("conn-1", key) is NineRouterKeyChange.NotFound)
    }

    @Test
    fun `401 is its own outcome`() {
        respond(401, """{"error":"unauthorized"}""")
        assertTrue(control().updateProviderKey("conn-1", key) is NineRouterKeyChange.Unauthorized)
    }

    @Test
    fun `a refused key keeps the server's reason`() {
        respond(400, """{"error":"Invalid API key"}""")
        val result = control().updateProviderKey("conn-1", key)
        assertTrue(result is NineRouterKeyChange.Rejected)
        assertEquals("Invalid API key", (result as NineRouterKeyChange.Rejected).message)
    }

    @Test
    fun `a server error is a failure, never a success`() {
        respond(500, """{"error":"Failed to update connection"}""")
        assertTrue(control().updateProviderKey("conn-1", key) is NineRouterKeyChange.Failed)
    }

    @Test
    fun `an id with path syntax is refused before any request is sent`() {
        assertTrue(control().updateProviderKey("../machine-id", key) is NineRouterKeyChange.Failed)
        assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a blank key is refused before any request is sent`() {
        assertTrue(control().updateProviderKey("conn-1", "   ") is NineRouterKeyChange.Rejected)
        assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `delete is a DELETE on the connection route`() {
        respond(200, """{"message":"Connection deleted successfully"}""")
        val result = control().deleteProvider("conn-1")
        val request = next()
        assertEquals("DELETE", request.method)
        assertEquals("/api/providers/conn-1", request.path)
        assertEquals("", request.body.readUtf8())
        assertTrue(result is NineRouterDelete.Deleted)
    }

    @Test
    fun `deleting what was already gone is NotFound, not Deleted`() {
        respond(404, """{"error":"Connection not found"}""")
        assertTrue(control().deleteProvider("conn-1") is NineRouterDelete.NotFound)
    }

    @Test
    fun `a failed delete is never reported as done`() {
        respond(500, """{"error":"Failed to delete connection"}""")
        assertTrue(control().deleteProvider("conn-1") is NineRouterDelete.Failed)
    }

    @Test
    fun `every request carries this instance's cli token`() {
        respond(200, """{"message":"ok"}""")
        control().deleteProvider("conn-1")
        val token = next().getHeader("x-9r-cli-token")
        assertTrue(token != null && token.isNotBlank())
    }
}
