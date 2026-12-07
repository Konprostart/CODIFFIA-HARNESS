package com.androidharness.app.agent

/**
 * How a request's context budget is decided.
 *
 * Two ceilings exist and they are different things:
 *
 *  - the **user's** ceiling, [maxContextTokens] in Settings, which may be a fixed
 *    number or [UNLIMITED];
 *  - the **model's** real window, which comes from the catalog, a self-hosted server
 *    or an earlier rejection, and which no setting can raise.
 *
 * Unlimited means "the app adds no ceiling of its own". It never means "send
 * everything": the real window still wins, so an unlimited setting on a model with a
 * 128K window budgets 128K.
 */
internal object ContextBudgetPolicy {

    /**
     * The stored value that means "no app ceiling".
     *
     * Zero is used on purpose rather than `Int.MAX_VALUE`: it cannot be mistaken for a
     * real token count, it already means "let the app decide" for the auto-compact
     * setting next to it, and a saved backup carrying 0 keeps working in older builds
     * (where it validates as below the 8192 floor and is raised on read).
     */
    const val UNLIMITED = 0

    /** Lowest real token count a user may choose as a fixed ceiling. */
    const val MIN_FIXED = 8_192

    /** Highest fixed ceiling the picker offers. Unlimited is not a number. */
    const val MAX_FIXED = 2_000_000

    fun isUnlimited(configured: Int): Boolean = configured == UNLIMITED

    /**
     * A stored value read back from settings or a backup.
     *
     * Older builds only understood 8192..2_000_000, so anything outside that range is
     * treated as Unlimited only when it is exactly [UNLIMITED]; a stray negative or an
     * absurd number falls back to [default] instead of silently removing a ceiling.
     */
    fun normalize(stored: Int, default: Int): Int = when {
        stored == UNLIMITED -> UNLIMITED
        stored < MIN_FIXED || stored > MAX_FIXED -> default
        else -> stored
    }

    /**
     * The ceiling a chat or a Code run budgets against.
     *
     * [modelWindow] is the smallest window the app knows for this model (catalog,
     * server, learned from a rejection). When it is null the app has no better answer
     * than the user's setting, so Unlimited falls back to [fallbackWindow] instead of
     * an unbounded number.
     */
    fun ceiling(configured: Int, modelWindow: Long?, fallbackWindow: Int): Int {
        val real = modelWindow?.takeIf { it > 0 }?.toLong()
        val chosen = if (isUnlimited(configured)) null else configured.toLong()
        val resolved = listOfNotNull(real, chosen).minOrNull() ?: fallbackWindow.toLong()
        return resolved.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }
}
