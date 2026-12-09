package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.ModelUsagePojo
import com.androidharness.app.data.db.SessionEntity
import com.androidharness.app.data.db.StatsUsagePojo
import java.time.Instant
import java.time.ZoneId

internal data class StatsWindow(val since: Long, val until: Long)

internal enum class StatsRange(val label: String, private val days: Long?) {
    DAY("Today", 1),
    WEEK("1 week", 7),
    MONTH("1 month", 30),
    LIFETIME("Lifetime", null);

    fun window(now: Long, zone: ZoneId = ZoneId.systemDefault()): StatsWindow {
        val count = days ?: return StatsWindow(0, Long.MAX_VALUE)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return StatsWindow(today.minusDays(count - 1).atStartOfDay(zone).toInstant().toEpochMilli(),
            today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
    }
}

internal data class StatsBundle(
    val input: Long = 0,
    val output: Long = 0,
    val cached: Long = 0,
    val cacheWrite: Long = 0,
    val requests: Long = 0,
    /** Requests whose provider sent no usage; their tokens are unknown, not zero. */
    val unreportedRequests: Long = 0,
    val sessionCount: Int = 0,
    /** Best session cache hit rate from usage in the selected window. */
    val peakHitRate: Double? = null,
) {
    val freshInput: Long get() = (input - cached - cacheWrite).coerceAtLeast(0)
}

internal data class StatsSnapshot(val bundle: StatsBundle = StatsBundle(), val byModel: List<ModelUsagePojo> = emptyList())

/**
 * One project's totals, from the same rows the screen already has.
 *
 * The join is the session's own project id: usage rows carry a session, and the session
 * carries the project, so nothing is duplicated and no new table is needed.
 */
internal data class ProjectStats(
    val projectId: String,
    val projectName: String,
    val bundle: StatsBundle,
    val byModel: List<ModelUsagePojo>,
)

/**
 * Groups usage by the project each session belongs to.
 *
 * A session without a project (a chat, or a session from before projects existed) is
 * left out rather than attributed to whichever project happens to be first: a wrong
 * number is worse than a missing one.
 */
internal fun projectStats(
    rows: List<StatsUsagePojo>,
    sessions: List<SessionEntity>,
    projects: List<Pair<String, String>>,
): List<ProjectStats> {
    val projectOf = sessions.associate { it.id to it.projectId }
    val names = projects.toMap()
    return rows
        .mapNotNull { row -> projectOf[row.sessionId]?.let { it to row } }
        .groupBy({ it.first }, { it.second })
        .mapNotNull { (projectId, projectRows) ->
            val name = names[projectId] ?: return@mapNotNull null
            val stats = statsSnapshot(projectRows)
            ProjectStats(projectId, name, stats.bundle, stats.byModel)
        }
        .sortedByDescending { it.bundle.input + it.bundle.output }
}

/** The hero, breakdown and cache metrics share one dated request snapshot. */
internal fun statsSnapshot(rows: List<StatsUsagePojo>, lifetimeSessions: List<SessionEntity>? = null): StatsSnapshot {
    // Older versions saved only session totals. Keep them in Lifetime without
    // inventing dates for those requests or attributing them to a recent chat touch.
    val totals = lifetimeSessions?.map { s ->
        StatsUsagePojo(s.id, "", "", s.totalInputTokens, s.totalOutputTokens,
            s.totalCachedTokens, s.totalCacheWriteTokens, s.requestCount)
    } ?: rows
    val sessionTotals = totals.groupBy { it.sessionId }
    // Sessions that recorded requests but no tokens at all are the ones whose provider never
    // reported usage; saying "unknown" beats printing a confident zero.
    val unreported = totals.count { it.requests > 0 && it.inputTokens == 0L && it.outputTokens == 0L }.toLong()
    val bundle = StatsBundle(totals.sumOf { it.inputTokens }, totals.sumOf { it.outputTokens },
        totals.sumOf { it.cachedTokens }, totals.sumOf { it.cacheWriteTokens }, totals.sumOf { it.requests },
        unreportedRequests = unreported,
        sessionTotals.size, sessionTotals.values.mapNotNull { session ->
            val input = session.sumOf { it.inputTokens }
            if (input > 0) session.sumOf { it.cachedTokens }.toDouble() / input else null
        }.maxOrNull())
    val models = rows.groupBy { it.providerName to it.model }.map { (identity, modelRows) ->
        ModelUsagePojo(identity.first, identity.second, modelRows.sumOf { it.inputTokens },
            modelRows.sumOf { it.outputTokens }, modelRows.sumOf { it.cachedTokens },
            modelRows.sumOf { it.cacheWriteTokens }, modelRows.sumOf { it.requests },
            peakInputTokens = modelRows.sumOf { it.peakInputTokens },
            peakOutputTokens = modelRows.sumOf { it.peakOutputTokens },
            peakCachedTokens = modelRows.sumOf { it.peakCachedTokens },
            peakCacheWriteTokens = modelRows.sumOf { it.peakCacheWriteTokens })
    }.sortedByDescending { it.totalTokens }
    return StatsSnapshot(bundle, models)
}
