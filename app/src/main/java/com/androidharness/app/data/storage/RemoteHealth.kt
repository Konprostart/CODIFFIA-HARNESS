package com.androidharness.app.data.storage

import com.androidharness.app.data.env.RemoteDiskUsage
import com.androidharness.app.data.env.RemoteMemoryReading
import com.androidharness.app.data.env.RemoteProbe
import com.androidharness.app.data.env.RemoteProbeParser
import com.androidharness.app.workspace.SshFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One reading of a remote server: which server, which folder, when it was read, and
 * what it said about memory and disk.
 *
 * Every value is nullable on purpose. A server that does not answer, or that has no
 * `free` or `df`, leaves the field null and the screen prints "unknown"; nothing here
 * turns a missing answer into zero, and nothing is cached across a project change.
 */
data class RemoteDeviceHealth(
    /** The SSH server as the user sees it, host and user only. */
    val serverLabel: String,
    val connectionId: String,
    /** The project folder on the server, so the numbers are tied to a place. */
    val projectPath: String,
    val readAt: Long,
    val memory: RemoteMemoryReading? = null,
    val disks: List<RemoteDiskUsage> = emptyList(),
    /** Set when the read failed; the card then shows only this sentence. */
    val failure: String? = null,
) {
    val ok: Boolean get() = failure == null

    /**
     * The mount that holds the project: the longest matching prefix wins, so `/srv/app`
     * on a server with `/` and `/srv` reports `/srv`. Without a match the first disk the
     * probe asked about is shown, and with no disks at all this is null.
     */
    val projectDisk: RemoteDiskUsage?
        get() = disks
            .filter { projectPath == it.mountPoint || projectPath.startsWith(it.mountPoint.trimEnd('/') + "/") }
            .maxByOrNull { it.mountPoint.length }
            ?: disks.firstOrNull()
}

/**
 * Reads a server's own numbers through the probe that already exists.
 *
 * It runs [RemoteProbe.script], which RemoteOpClassifier already treats as read-only,
 * over the live [SshFs] session. No new connection, no service, no polling: this is
 * called when the Storage screen asks and returns once.
 *
 * A short timeout is deliberate. This is a screen, not a job: a server that does not
 * answer within [TIMEOUT_MS] is reported as unreachable rather than leaving the user
 * waiting on a card.
 */
object RemoteHealth {

    /** Long enough for a slow VPS to answer `uname`, `free` and `df`; short enough to show a failure. */
    const val TIMEOUT_MS = 20_000

    suspend fun read(
        fs: SshFs,
        serverLabel: String,
        projectPath: String = fs.root,
        now: Long = System.currentTimeMillis(),
    ): RemoteDeviceHealth = withContext(Dispatchers.IO) {
        val base = RemoteDeviceHealth(
            serverLabel = serverLabel,
            connectionId = fs.location.connectionId,
            projectPath = projectPath,
            readAt = now,
        )
        try {
            val result = fs.run(RemoteProbe.script(), cwd = fs.root, timeoutMs = TIMEOUT_MS, maxOutput = 60_000)
            if (result.timedOut) {
                return@withContext base.copy(failure = "The server did not answer within ${TIMEOUT_MS / 1000} seconds.")
            }
            if (result.exitCode != 0 && result.rawOutput.isBlank()) {
                val detail = (result.rawStderr.ifBlank { result.note.orEmpty() }).take(200).ifBlank { "exit ${result.exitCode}" }
                return@withContext base.copy(failure = "The server did not answer: $detail")
            }
            val parsed = RemoteProbeParser.parseResult(result.rawOutput)
            if (!parsed.trustworthy) {
                return@withContext base.copy(failure = "The server answered with something that is not machine output.")
            }
            val environment = parsed.environment
            base.copy(
                memory = environment.memory,
                disks = environment.disks,
                failure = if (environment.memory == null && environment.disks.isEmpty()) {
                    "This server did not report memory or disk space."
                } else null,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A dropped connection, a bad key, a refused host: all the same to this card.
            base.copy(failure = e.message?.take(200) ?: "The connection failed.")
        }
    }

    /**
     * True when a reading is old enough that it must not be shown as current.
     * The card uses this to say "read N minutes ago" instead of pretending.
     */
    fun isStale(health: RemoteDeviceHealth, now: Long = System.currentTimeMillis()): Boolean =
        now - health.readAt > 5 * 60 * 1000L

    /** The label the user recognises: `user@host`. */
    fun label(user: String?, host: String, port: Int): String =
        buildString {
            if (!user.isNullOrBlank()) append(user).append('@')
            append(host)
            if (port != 22 && port != 0) append(':').append(port)
        }
}
