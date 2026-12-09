package com.androidharness.app.router

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The providers 9Router accepts, so a person can connect one without its dashboard.
 *
 * The list is a snapshot of 9Router's own catalogue (`AI_PROVIDERS`, read from the installed
 * 0.5.128 build) rather than something parsed at runtime: the package ships minified Next.js
 * chunks whose module ids change on every build, and a rename there must not empty the screen.
 * When 9Router adds a provider, this file is updated once; a provider that is missing simply
 * is not offered, and 9Router still rejects an unknown id if one is ever sent.
 */
@Serializable
data class NineRouterProvider(
    val id: String,
    val name: String,
    /** `apikey`, `free`, or `free-nokey` for the local Ollama endpoint. */
    val category: String,
    val apiKeyRequired: Boolean = true,
    /** The server root has to be typed in, because 9Router cannot guess it. */
    val baseUrlRequired: Boolean = false,
    /** AWS Bedrock also accepts a named profile instead of a key. */
    val profileRequired: Boolean = false,
    val note: String? = null,
) {
    /** Only these providers can be connected with a key alone, which is what the screen offers. */
    val connectableWithKey: Boolean get() = apiKeyRequired && !baseUrlRequired
}

@Serializable
private data class NineRouterCatalog(
    val _nineRouterVersion: String = "",
    val providers: List<NineRouterProvider> = emptyList(),
)

/**
 * Reads the bundled catalogue. Pure apart from the file read, so the filtering rules can be
 * tested against a parsed list.
 */
object NineRouterCatalogLoader {

    /** The 9Router build this list was taken from; a different installed build is reported. */
    const val VERSION = "0.5.128"

    private val json = Json { ignoreUnknownKeys = true }

    fun load(context: Context): List<NineRouterProvider> = runCatching {
        context.resources.openRawResource(com.androidharness.app.R.raw.nine_router_providers)
            .bufferedReader().use { it.readText() }
    }.mapCatching { json.decodeFromString<NineRouterCatalog>(it).providers }
        .getOrDefault(emptyList())

    /** The version the snapshot was taken from, shown so a stale list is visible. */
    fun version(context: Context): String = runCatching {
        context.resources.openRawResource(com.androidharness.app.R.raw.nine_router_providers)
            .bufferedReader().use { it.readText() }
    }.mapCatching { json.decodeFromString<NineRouterCatalog>(it)._nineRouterVersion }
        .getOrDefault("")

    /**
     * Case-insensitive search over id and name.
     *
     * A blank query keeps everything, and the order the file was written in (alphabetical
     * within category) is kept so the list does not jump while typing.
     */
    fun search(providers: List<NineRouterProvider>, query: String): List<NineRouterProvider> {
        val q = query.trim()
        if (q.isEmpty()) return providers
        return providers.filter { it.id.contains(q, true) || it.name.contains(q, true) }
    }

    /** The ones the Add provider screen can connect with a key alone. */
    fun connectable(providers: List<NineRouterProvider>): List<NineRouterProvider> =
        providers.filter { it.apiKeyRequired && !it.baseUrlRequired }

    /**
     * Providers that need more than a key, listed separately so the screen can say why they
     * are not in the simple flow instead of hiding them without a word.
     */
    fun needingSetup(providers: List<NineRouterProvider>): List<NineRouterProvider> =
        providers.filter { it.baseUrlRequired || it.profileRequired || !it.apiKeyRequired }
}
