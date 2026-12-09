package com.androidharness.app.diagnostics

/**
 * What the Diagnostics screen says about the different parts of the app.
 *
 * The rules live here, away from Compose, so each classification can be tested without a
 * device: the screen only renders what these functions decide.
 */

/** How a part of the app is doing, in the words the screen shows. */
enum class HealthState { OFF, NOT_CONFIGURED, UNTESTED, WORKING, FAILED, UNKNOWN }

/** The agent, as far as a person watching it can tell. */
enum class AgentState { IDLE, RUNNING, FAILED, WAITING }

/**
 * Provider health from the last attempt that was actually made.
 *
 * "Untested" and "working" are deliberately different: having a saved key says nothing about
 * whether the provider answers, and saying "connected" without a successful response would be
 * a claim the app cannot support.
 */
fun providerHealth(configured: Boolean, lastOk: Boolean?, lastAt: Long?, error: String?): HealthState = when {
    !configured -> HealthState.NOT_CONFIGURED
    error != null -> HealthState.FAILED
    lastOk == true -> HealthState.WORKING
    lastOk == false -> HealthState.FAILED
    lastAt != null -> HealthState.WORKING
    else -> HealthState.UNTESTED
}

/**
 * Agent state from the run itself, never from a process merely being alive.
 *
 * [running] is what the engine says it is doing. [waiting] means a question is open. A run
 * that ended with an error is failed, not idle: the difference is what the user needs to see.
 */
fun agentState(running: Boolean, waiting: Boolean, lastFailed: Boolean): AgentState = when {
    running -> AgentState.RUNNING
    waiting -> AgentState.WAITING
    lastFailed -> AgentState.FAILED
    else -> AgentState.IDLE
}

/**
 * A background process that has produced nothing for longer than [thresholdMs].
 *
 * Only a process that is still marked running and has written nothing can be stalled; a
 * process that already exited is finished, not stuck. Returning the reason lets the screen say
 * why it is warning instead of asserting "stuck".
 */
data class StallWarning(val stalled: Boolean, val reason: String, val quietForMs: Long)

fun stallWarning(
    running: Boolean,
    lastOutputAt: Long?,
    now: Long,
    thresholdMs: Long,
): StallWarning {
    if (!running) return StallWarning(false, "Finished.", 0)
    if (lastOutputAt == null) {
        return StallWarning(false, "Running; no output yet.", 0)
    }
    val quiet = (now - lastOutputAt).coerceAtLeast(0)
    return if (quiet > thresholdMs) {
        StallWarning(true, "No output for ${formatDuration(quiet)}. It may be waiting or stuck.", quiet)
    } else {
        StallWarning(false, "Last output ${formatDuration(quiet)} ago.", quiet)
    }
}

/** Durations as a person reads them, used by the screen and the export. */
fun formatDuration(ms: Long): String = when {
    ms < 1_000 -> "${ms}ms"
    ms < 60_000 -> "${"%.1f".format(ms / 1_000.0)}s"
    else -> "${ms / 60_000}m ${(ms % 60_000) / 1_000}s"
}

/**
 * Is an operation, reported by one of the counters, over the slow threshold?
 *
 * Kept separate so "slow" is one number in one place rather than a literal in a screen.
 */
fun isSlow(durationMs: Long, thresholdMs: Long = SLOW_THRESHOLD_MS): Boolean = durationMs >= thresholdMs

/** A tool call slower than this is worth showing in the slowest list. */
const val SLOW_THRESHOLD_MS = 5 * 60 * 1000L

/** A background process silent for longer than this gets a stall warning. */
const val STALL_THRESHOLD_MS = 5 * 60 * 1000L
