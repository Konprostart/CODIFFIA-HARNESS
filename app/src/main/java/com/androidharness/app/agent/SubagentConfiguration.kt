package com.androidharness.app.agent

import com.androidharness.app.data.AppSettings
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.effectiveApiKey

/** Credentials travel with the selected provider and must never be logged. */
class SubagentConnection(val config: ProviderConfig, val apiKey: String)

/**
 * A task's chosen provider, its credentials, and the way to check a model against that
 * provider's own catalog — never against the parent's, which would accept an id the chosen
 * provider cannot serve.
 */
sealed interface ProviderLookup {
    class Found(
        val config: ProviderConfig,
        val apiKey: String,
        val resolveModel: suspend (String) -> SubagentModelResolution,
    ) : ProviderLookup

    /** No provider has this id; [available] lists the ids the user actually has. */
    class Unknown(val available: List<String>) : ProviderLookup

    /** The provider exists but has no usable key right now. */
    class NoCredentials(val providerId: String) : ProviderLookup

    /** The provider list itself could not be read. */
    class Failed(val message: String) : ProviderLookup
}

object SubagentConfiguration {
    fun configured(
        settings: AppSettings,
        providers: List<ProviderConfig>,
        apiKey: (String) -> String?,
    ): SubagentConnection? {
        val id = settings.subagentProviderId ?: return null
        val provider = providers.firstOrNull { it.id == id }
            ?: error("Subagent provider is unavailable. Choose another model in Sub-Agent settings.")
        val key = provider.effectiveApiKey(apiKey(id)).takeIf { it.isNotBlank() }
            ?: error("Subagent provider needs authentication. Reconnect it in Settings.")
        val model = settings.subagentModel?.takeIf { it.isNotBlank() } ?: provider.model
        return SubagentConnection(provider.copy(model = model), key)
    }

    suspend fun forTask(
        parent: ProviderConfig,
        parentKey: String,
        requestedModel: String?,
        configured: suspend () -> SubagentConnection?,
        resolver: (suspend (String) -> SubagentModelResolution)?,
        /** Optional explicit provider for this one task; null keeps the parent's. */
        requestedProvider: String? = null,
        /**
         * Looks a task's chosen provider up by id, with its own credentials.
         *
         * Null when the run cannot reach the provider list, which makes a provider request
         * fail loudly instead of silently running on the parent.
         */
        providerFor: (suspend (String) -> ProviderLookup)? = null,
    ): SubagentConnection {
        val wantedProvider = requestedProvider?.trim()?.takeIf { it.isNotBlank() }
        val wantedModel = requestedModel?.takeIf { it.isNotBlank() }
        // The user's Sub-Agent setting is a standing choice for a delegate that names nothing.
        // A model named on the call is a choice about this one delegate, so it must not be
        // discarded: with a setting present the call keeps its provider but takes the model.
        if (wantedProvider == null) {
            configured()?.let { base ->
                if (wantedModel == null) return base
                // Same provider, the caller's model, still checked against its own catalogue.
                val resolve = resolver ?: return base
                val model = when (val outcome = resolve(wantedModel)) {
                    is SubagentModelResolution.Resolved -> outcome.modelId
                    is SubagentModelResolution.Unknown -> error(
                        "Unknown task model '$wantedModel': ${outcome.available.take(25).joinToString()}. " +
                            "Omit `model` to use ${base.config.model}.",
                    )
                    is SubagentModelResolution.Failed -> error(
                        "Could not verify task model '$wantedModel': ${outcome.message}.",
                    )
                }
                return SubagentConnection(base.config.copy(model = model), base.apiKey)
            }
        }
        if (wantedProvider != null) {
            val lookup = providerFor
                ?: error("task `provider` is not available in this run. Retry the task without `provider`.")
            val found = when (val outcome = lookup(wantedProvider)) {
                is ProviderLookup.Found -> outcome
                is ProviderLookup.Unknown -> error(
                    "Unknown task provider '$wantedProvider'. Select one of: ${outcome.available.take(25).joinToString()}." ,
                )
                is ProviderLookup.NoCredentials -> error(
                    "The provider '$wantedProvider' needs authentication. Reconnect it in Settings, or omit `provider`.",
                )
                is ProviderLookup.Failed -> error("Could not read providers: ${outcome.message}. Omit `provider` to use the parent.")
            }
            // Model resolution is against the chosen provider's own catalog, never the parent's.
            val requested = requestedModel?.takeIf { it.isNotBlank() }
            val model = when {
                requested == null -> found.config.model
                else -> when (val outcome = found.resolveModel(requested)) {
                    is SubagentModelResolution.Resolved -> outcome.modelId
                    is SubagentModelResolution.Unknown -> error(
                        "Unknown task model '$requested' for provider '${found.config.name}': " +
                            if (outcome.available.isEmpty()) "its catalog is empty or does not list models"
                            else outcome.available.take(25).joinToString(),
                    )
                    is SubagentModelResolution.Failed -> error(
                        "Could not verify task model '$requested': ${outcome.message}. Omit `model` to use ${found.config.model}.",
                    )
                }
            }
            return SubagentConnection(found.config.copy(model = model), found.apiKey)
        }
        val requested = requestedModel?.takeIf { it.isNotBlank() }
            ?: return SubagentConnection(parent, parentKey)
        val resolve = resolver ?: error("task `model` overrides are not available in this run. Retry the task without `model`.")
        val model = when (val outcome = resolve(requested)) {
            is SubagentModelResolution.Resolved -> outcome.modelId
            is SubagentModelResolution.Unknown -> {
                val listing = if (outcome.available.isEmpty()) {
                    "the provider's catalog is empty or does not support listing models"
                } else {
                    outcome.available.take(25).joinToString() +
                        if (outcome.available.size > 25) " … (+${outcome.available.size - 25} more)" else ""
                }
                error("Unknown task model '$requested': $listing. Retry with a listed id, or omit `model` to use ${parent.model}.")
            }
            is SubagentModelResolution.Failed -> error(
                "Could not verify task model '$requested': ${outcome.message}. Retry the task, or omit `model` to use ${parent.model}.",
            )
        }
        return SubagentConnection(parent.copy(model = model), parentKey)
    }
}
