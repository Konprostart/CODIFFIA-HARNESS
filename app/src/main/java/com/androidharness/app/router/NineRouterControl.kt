package com.androidharness.app.router

import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Uses the same private local credentials and JSON protocol as 9Router's terminal UI. */
/**
 * A provider connection as 9Router reports it. It never carries the API key.
 *
 * Public because the settings state exposes these for the list of connected providers.
 */
@kotlinx.serialization.Serializable
/** Why adding a provider failed, so the screen can say something useful. */
sealed interface NineRouterProviderResult {
    data class Added(val connection: NineRouterConnection) : NineRouterProviderResult
    /** 409: a connection with this name already exists; [existingId] is the one to reuse. */
    data class AlreadyExists(val existingId: String?, val message: String) : NineRouterProviderResult
    /** 400 from 9Router: the provider or a required field is wrong. */
    data class Rejected(val message: String) : NineRouterProviderResult
    /** 401: this app's own credential for 9Router is wrong. */
    data object Unauthorized : NineRouterProviderResult
    data class Failed(val message: String) : NineRouterProviderResult
}

/** The outcome of replacing one connection's key, kept apart from adding a connection. */
sealed interface NineRouterKeyChange {
    data class Updated(val connection: NineRouterConnection) : NineRouterKeyChange
    /** The connection is gone from 9Router; nothing was written. */
    data object NotFound : NineRouterKeyChange
    /** 401: this app's own credential for 9Router is wrong. */
    data object Unauthorized : NineRouterKeyChange
    /** 400 from 9Router: the key was refused before it was stored. */
    data class Rejected(val message: String) : NineRouterKeyChange
    data class Failed(val message: String) : NineRouterKeyChange
}

/** The outcome of removing one connection. */
sealed interface NineRouterDelete {
    data object Deleted : NineRouterDelete
    /** It was not there when the delete arrived, so nothing was removed. */
    data object NotFound : NineRouterDelete
    data object Unauthorized : NineRouterDelete
    data class Rejected(val message: String) : NineRouterDelete
    data class Failed(val message: String) : NineRouterDelete
}

data class NineRouterConnection(
    val id: String,
    val provider: String,
    val name: String,
    val defaultModel: String? = null,
)

internal class NineRouterControl(
    private val data: File,
    /**
     * Where 9Router listens. The default is the local server this app starts; a test points
     * it at a stand-in so the routes can be asserted without a running 9Router.
     */
    private val baseUrl: String = "http://127.0.0.1:${NineRouterManager.PORT}",
) {
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    private fun token(): String {
        fun persisted(file: File, create: () -> String): String {
            file.parentFile!!.mkdirs()
            if (!file.exists() || file.length() == 0L) {
                // A plain rename is the same guarantee AtomicFile gives for a file this small
                // (write a sibling, then swap): it never exposes a half-written credential,
                // and unlike android.util.AtomicFile it also runs off-device under a JVM test.
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.writeText(create())
                check(temp.renameTo(file)) { "9Router control credentials could not be saved." }
            }
            return file.readText().trim().also { check(it.isNotEmpty()) { "9Router control credentials are unavailable." } }
        }
        val machine = persisted(File(data, "machine-id")) { UUID.randomUUID().toString() }
        val secret = persisted(File(data, "auth/cli-secret")) { ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) } }
        return cliToken(machine, secret)
    }
    fun request(method: String, path: String, body: JsonObject? = null): JsonObject {
        require(path.startsWith("/api/") && !path.contains("..") && !path.contains('?'))
        val payload = body?.toString()?.toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}$path")
            .header("x-9r-cli-token", token()).method(method, if (method in listOf("POST", "PUT", "PATCH")) payload ?: "{}".toRequestBody("application/json".toMediaType()) else null).build()
        return http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "9Router control request failed (HTTP ${response.code}). Start 9Router and try again." }
            Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        }
    }
    fun integrationKey(): String {
        val keys = request("GET", "/api/keys")["keys"]?.jsonArray.orEmpty()
        val existing = keys.map { it.jsonObject }.firstOrNull { it["name"]?.jsonPrimitive?.content == KEY_NAME && it["isActive"]?.jsonPrimitive?.booleanOrNull != false }
        val key = existing?.get("key")?.jsonPrimitive?.contentOrNull
        if (!key.isNullOrBlank()) return key
        return request("POST", "/api/keys", buildJsonObject { put("name", KEY_NAME) })["key"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: error("9Router did not return an API key.")
    }
    companion object {
        const val KEY_NAME = "CODIFFIA HARNESS"

        /** 9Router connection ids are opaque, but never path syntax or a traversal. */
        private val CONNECTION_ID = Regex("[A-Za-z0-9_-]{1,128}")

        internal fun cliToken(machine: String, secret: String): String = MessageDigest.getInstance("SHA-256")
            .digest((machine + "9r-cli-auth" + secret).toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    }

    // ---- providers (the screen's Add provider flow) -------------------------------------

    /**
     * Adds a connection. Only the three fields 9Router requires are sent: the provider id, a
     * name, and the key. Base URL and model are left for 9Router to fill from its own
     * catalogue, which is what makes the simple flow possible.
     *
     * The key travels inside the request body only; it is never logged, never echoed by the
     * response (9Router strips it), and never stored here.
     */
    fun addProvider(provider: String, name: String, apiKey: String): NineRouterProviderResult = try {
        val body = buildJsonObject {
            put("provider", provider)
            put("name", name)
            put("apiKey", apiKey)
        }
        val response = rawRequest("POST", "/api/providers", body)
        when (response.code) {
            201, 200 -> {
                val connection = response.body["connection"]?.jsonObject
                val id = connection?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()
                NineRouterProviderResult.Added(
                    NineRouterConnection(
                        id = id,
                        provider = connection?.get("provider")?.jsonPrimitive?.contentOrNull ?: provider,
                        name = connection?.get("name")?.jsonPrimitive?.contentOrNull ?: name,
                        defaultModel = connection?.get("defaultModel")?.jsonPrimitive?.contentOrNull,
                    ),
                )
            }
            409 -> NineRouterProviderResult.AlreadyExists(
                existingId = response.body["existingId"]?.jsonPrimitive?.contentOrNull,
                message = response.body["error"]?.jsonPrimitive?.contentOrNull ?: "This provider is already connected under that name.",
            )
            401 -> NineRouterProviderResult.Unauthorized
            in 400..499 -> NineRouterProviderResult.Rejected(
                response.body["error"]?.jsonPrimitive?.contentOrNull ?: "9Router refused the request (HTTP ${response.code}).",
            )
            else -> NineRouterProviderResult.Failed(
                response.body["error"]?.jsonPrimitive?.contentOrNull ?: "9Router returned HTTP ${response.code}.",
            )
        }
    } catch (e: Exception) {
        NineRouterProviderResult.Failed(e.message ?: "Could not reach 9Router.")
    }

    /** Existing connections, newest state each time. Empty when none or when the read fails. */
    fun listProviders(): List<NineRouterConnection> = try {
        rawRequest("GET", "/api/providers").body["connections"]?.jsonArray.orEmpty().mapNotNull { element ->
            runCatching {
                val o = element.jsonObject
                NineRouterConnection(
                    id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    provider = o["provider"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    defaultModel = o["defaultModel"]?.jsonPrimitive?.contentOrNull,
                )
            }.getOrNull()
        }.filter { it.id.isNotBlank() }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * Replaces the API key of an existing connection.
     *
     * The route is 9Router's own: `PUT /api/providers/[id]` with the new `apiKey`, answered
     * with `{connection}`. A 404 means the connection is gone, so the caller has to decide
     * between re-adding it and reporting it, rather than assuming the write landed. The key
     * is carried in the body only: it is not logged and is not part of any result or state.
     */
    fun updateProviderKey(connectionId: String, apiKey: String): NineRouterKeyChange {
        if (!CONNECTION_ID.matches(connectionId)) {
            return NineRouterKeyChange.Failed("That connection id is not a 9Router connection id.")
        }
        val key = apiKey.trim()
        if (key.isEmpty()) return NineRouterKeyChange.Rejected("Enter the new API key.")
        return try {
            val body = buildJsonObject { put("apiKey", key) }
            val response = rawRequest("PUT", "/api/providers/$connectionId", body)
            when (response.code) {
                200, 201 -> {
                    val connection = response.body["connection"] as? JsonObject
                    NineRouterKeyChange.Updated(
                        NineRouterConnection(
                            id = connection?.get("id")?.jsonPrimitive?.contentOrNull ?: connectionId,
                            provider = connection?.get("provider")?.jsonPrimitive?.contentOrNull.orEmpty(),
                            name = connection?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty(),
                            defaultModel = connection?.get("defaultModel")?.jsonPrimitive?.contentOrNull,
                        ),
                    )
                }
                401 -> NineRouterKeyChange.Unauthorized
                404 -> NineRouterKeyChange.NotFound
                in 400..499 -> NineRouterKeyChange.Rejected(
                    response.body["error"]?.jsonPrimitive?.contentOrNull
                        ?: "9Router refused the new key (HTTP ${response.code}).",
                )
                else -> NineRouterKeyChange.Failed(
                    response.body["error"]?.jsonPrimitive?.contentOrNull ?: "9Router returned HTTP ${response.code}.",
                )
            }
        } catch (e: Exception) {
            NineRouterKeyChange.Failed(e.message ?: "Could not reach 9Router.")
        }
    }

    /**
     * Removes a connection from 9Router.
     *
     * `DELETE /api/providers/[id]` answers 200 with `{message}`; 404 means it was already
     * gone, which is not a failure for the person who asked to delete it but is reported as
     * such so the screen can say "it was not there" instead of claiming it deleted something.
     */
    fun deleteProvider(connectionId: String): NineRouterDelete {
        if (!CONNECTION_ID.matches(connectionId)) {
            return NineRouterDelete.Failed("That connection id is not a 9Router connection id.")
        }
        return try {
            val response = rawRequest("DELETE", "/api/providers/$connectionId")
            when (response.code) {
                200, 204 -> NineRouterDelete.Deleted
                401 -> NineRouterDelete.Unauthorized
                404 -> NineRouterDelete.NotFound
                in 400..499 -> NineRouterDelete.Rejected(
                    response.body["error"]?.jsonPrimitive?.contentOrNull
                        ?: "9Router refused to delete this connection (HTTP ${response.code}).",
                )
                else -> NineRouterDelete.Failed(
                    response.body["error"]?.jsonPrimitive?.contentOrNull ?: "9Router returned HTTP ${response.code}.",
                )
            }
        } catch (e: Exception) {
            NineRouterDelete.Failed(e.message ?: "Could not reach 9Router.")
        }
    }

    /** Model ids one connection serves, read from 9Router's own list for that connection. */
    fun providerModels(connectionId: String): List<String> = try {
        val body = rawRequest("GET", "/api/providers/$connectionId/models").body
        (body["models"]?.jsonArray ?: body["data"]?.jsonArray).orEmpty().mapNotNull { element ->
            val o = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            o["id"]?.jsonPrimitive?.contentOrNull
        }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * One request that keeps the HTTP status, because the caller has to tell 401 from 409 and
     * a thrown exception loses that. Nothing about the request body is put in the result.
     */
    private fun rawRequest(method: String, path: String, body: JsonObject? = null): RawResponse {
        require(path.startsWith("/api/") && !path.contains("..") && !path.contains('?'))
        val payload = body?.toString()?.toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}$path")
            .header("x-9r-cli-token", token())
            .method(method, if (method in listOf("POST", "PUT", "PATCH")) payload ?: "{}".toRequestBody("application/json".toMediaType()) else null)
            .build()
        return http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            RawResponse(
                code = response.code,
                body = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrDefault(JsonObject(emptyMap())),
            )
        }
    }

    private data class RawResponse(val code: Int, val body: JsonObject)
}
