package com.androidharness.app.agent

/** Chat's ceiling is independent of the Code context setting. */
internal object ChatContextPolicy {
    const val LIMIT = 250_000

    /**
     * Denominator the ring shows when Unlimited is chosen and no model window is known.
     * It is a display number only; the run itself is bounded in `ContextBudgetPolicy.ceiling`.
     */
    private const val UNKNOWN_WINDOW = com.androidharness.app.data.AppSettings.DEFAULT_MAX_CONTEXT

    fun limit(configured: Int, modelLimit: Long?, local: Boolean): Int {
        val real = modelLimit?.takeIf { it > 0 }
        // Chat's own 250K room is the ceiling for a hosted model whatever the Code setting
        // says. A local model was started with a window, and the setting is what the user
        // told the app that window is; Unlimited simply leaves it to the reported window.
        val available = when {
            !local -> LIMIT.toLong()
            ContextBudgetPolicy.isUnlimited(configured) -> real ?: LIMIT.toLong()
            else -> configured.coerceAtLeast(1).toLong()
        }
        return minOf(LIMIT.toLong(), available, real ?: LIMIT.toLong()).toInt()
    }

    /** Code keeps its configured context unless the server reports a smaller one. */
    fun cap(configured: Int, serverLimit: Long?): Int =
        serverLimit?.takeIf { it > 0 }?.let { minOf(configured.toLong(), it).toInt() } ?: configured

    /**
     * Smallest catalog value trusted as a context window. Some model lists
     * fill the field from max_tokens, which is often the reply limit, and a
     * 4K or 8K reply cap read as the whole window would compact every turn.
     */
    const val MIN_CATALOG_CONTEXT = 16_384L

    /**
     * The window a Code run budgets against: the configured setting, lowered
     * by what the server, the model list or an earlier rejection says the
     * model really accepts.
     */
    fun codeLimit(configured: Int, serverLimit: Long?, catalogLimit: Long?, learnedLimit: Int?): Int {
        val real = listOfNotNull(
            serverLimit?.takeIf { it > 0 },
            catalogLimit?.takeIf { it >= MIN_CATALOG_CONTEXT },
            learnedLimit?.takeIf { it > 0 }?.toLong(),
        ).minOrNull()
        // Unlimited removes the app's own ceiling only; a real window still applies. With
        // no known window the default stands in for the ring's denominator, which is a
        // display choice — the run itself is bounded by the same rule in `ceiling`.
        if (ContextBudgetPolicy.isUnlimited(configured)) return ContextBudgetPolicy.ceiling(configured, real, UNKNOWN_WINDOW)
        return cap(configured, real)
    }

    /** The window a run budgets against, from the request's setting, the model list and any learned window. */
    fun runLimit(chat: Boolean, configured: Int, catalogLimit: Long?, learnedLimit: Int?, local: Boolean): Int =
        if (chat) {
            // limit() already applies Chat's own room and the model window; multiplying by
            // the user's number again would turn Unlimited into zero.
            limit(configured, modelLimit(catalogLimit, learnedLimit), local)
        } else codeLimit(configured, null, catalogLimit, learnedLimit)

    /** The model limit Chat should use: the catalog's, or a smaller one learned from a rejection. */
    fun modelLimit(catalogLimit: Long?, learnedLimit: Int?): Long? =
        listOfNotNull(catalogLimit?.takeIf { it > 0 }, learnedLimit?.takeIf { it > 0 }?.toLong()).minOrNull()

    /** Reserve room for the reply and estimation error before the context is full. */
    fun compactAt(limit: Int, output: Int): Int {
        val reserve = maxOf(limit / 20, output.coerceAtLeast(0)).coerceAtMost(limit / 2)
        return limit - reserve
    }
}
