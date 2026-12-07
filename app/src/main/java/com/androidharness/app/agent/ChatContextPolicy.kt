package com.androidharness.app.agent

/** Chat's ceiling is independent of the Code context setting. */
internal object ChatContextPolicy {
    const val LIMIT = 250_000

    fun limit(configured: Int, modelLimit: Long?, local: Boolean): Int {
        val real = modelLimit?.takeIf { it > 0 }
        val unlimited = ContextBudgetPolicy.isUnlimited(configured)
        // Chat's own ceiling stays unless the user's fixed choice is lower. Unlimited
        // lifts only the user's number: Chat still honours its 250K room, and a local
        // model is still bounded by the window it was started with.
        // A fixed number below Chat's room is ignored on purpose: Chat's ceiling is its own,
        // and only a local model or a smaller model window can lower it.
        val available = when {
            local && unlimited -> real ?: LIMIT.toLong()
            unlimited -> LIMIT.toLong()
            else -> LIMIT.toLong()
        }
        return minOf(available, real ?: available).toInt()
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
        // Unlimited removes the app's own ceiling only; a real window still applies, and
        // with no known window the previous default is the honest answer rather than
        // an unbounded number.
        if (ContextBudgetPolicy.isUnlimited(configured)) {
            return (real ?: com.androidharness.app.data.AppSettings.DEFAULT_MAX_CONTEXT.toLong()).toInt()
        }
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
