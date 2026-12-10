package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.SubagentUsagePojo

/**
 * What one delegated `task` call spent, rolled up across the models it used.
 *
 * This is an attribution view, not a second total: every row here is a `usage_events` row that
 * [statsSnapshot] has already counted once in the window's totals, so adding these to the hero
 * would double every delegated token. The screen shows them as a share of the total instead.
 */
internal data class SubagentSpend(
    val callId: String,
    val input: Long,
    val output: Long,
    val requests: Long,
    /** Provider and model pairs this call used, most expensive first. */
    val models: List<String>,
) {
    val total: Long get() = input + output
}

/**
 * Groups the window's subagent usage rows by the `task` call that spent them.
 *
 * Rows are already summed per (call, provider, model) by the DAO, so grouping by id here only
 * merges a call that switched models mid-run. A row with a blank call id cannot be attributed
 * to anything and is dropped rather than shown under an invented label; a call that reported
 * no tokens is kept with its request count, so "ran, provider reported nothing" reads as that
 * instead of a real zero.
 */
internal fun subagentSpend(rows: List<SubagentUsagePojo>): List<SubagentSpend> =
    rows.filter { it.subagentCallId.isNotBlank() }
        .groupBy { it.subagentCallId }
        .map { (callId, callRows) ->
            SubagentSpend(
                callId = callId,
                input = callRows.sumOf { it.inputTokens },
                output = callRows.sumOf { it.outputTokens },
                requests = callRows.sumOf { it.requests },
                models = callRows.filter { it.model.isNotBlank() }
                    .sortedByDescending { it.inputTokens + it.outputTokens }
                    .map { if (it.providerName.isBlank()) it.model else "${it.providerName} · ${it.model}" },
            )
        }
        .sortedByDescending { it.total }

/**
 * A delegated call's share of the window's total tokens, or null when the total is unknown.
 *
 * Null rather than 0 when the total is zero: a percentage of nothing is not "0%", and printing
 * one would claim more than the rows support.
 */
internal fun delegationShare(subagentTotal: Long, windowTotal: Long): Double? =
    if (windowTotal <= 0 || subagentTotal <= 0) null else subagentTotal.toDouble() / windowTotal
