package com.androidharness.app.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.androidharness.app.data.db.AppDatabase
import com.androidharness.app.data.db.SlowToolCallPojo
import com.androidharness.app.data.db.ToolCallCountPojo
import java.io.File

/**
 * Everything the Diagnostics screen shows, gathered once per refresh.
 *
 * The snapshot is built off the main thread and holds only facts: no message text, no keys, no
 * paths. A field that could not be read is left empty rather than guessed, so the screen never
 * claims to know something it does not.
 */
data class DiagnosticsSnapshot(
    val appVersion: String,
    val versionCode: Long,
    val androidVersion: String,
    val databaseVersion: Int,
    val availableRamBytes: Long,
    val totalRamBytes: Long,
    val freeStorageBytes: Long,
    val totalStorageBytes: Long,
    val crashCount: Int,
    val latestCrashAt: Long?,
    val toolRows: List<ToolCallCountPojo>,
    val slowest: List<SlowToolCallPojo>,
    val lastBuild: SlowToolCallPojo?,
    val windowStart: Long,
)

/** How the app answers "where is this going wrong", from what it already records. */
internal object DiagnosticsCollector {

    /** The diagnostics window: the same week the Stats screen uses. */
    const val WINDOW_DAYS = 7

    suspend fun snapshot(
        context: Context,
        db: AppDatabase,
        versionName: String,
        versionCode: Long,
        now: Long = System.currentTimeMillis(),
    ): DiagnosticsSnapshot {
        val since = now - WINDOW_DAYS.toLong() * 24 * 60 * 60 * 1000L
        val dao = db.dao()

        val ram = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            info.availMem to info.totalMem
        }.getOrDefault(0L to 0L)

        val storage = runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes to stat.totalBytes
        }.getOrDefault(0L to 0L)

        return DiagnosticsSnapshot(
            appVersion = versionName,
            versionCode = versionCode,
            androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            databaseVersion = runCatching { db.openHelper.readableDatabase.version }.getOrDefault(0),
            availableRamBytes = ram.first,
            totalRamBytes = ram.second,
            freeStorageBytes = storage.first,
            totalStorageBytes = storage.second,
            crashCount = LocalCrashSender.count(context),
            latestCrashAt = LocalCrashSender.latestAt(context),
            toolRows = runCatching { dao.toolTimingsByTool(since, 20) }.getOrDefault(emptyList()),
            slowest = runCatching { dao.slowestToolTimings(since, 5) }.getOrDefault(emptyList()),
            lastBuild = runCatching { dao.lastOperation("build") }.getOrNull(),
            windowStart = since,
        )
    }

    /** Bytes as gigabytes, the unit a phone shows storage in. */
    fun gb(bytes: Long): String = "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))

    /** The report directory a person can reach from the export sheet. */
    fun reportDirectory(context: Context): File = LocalCrashSender.crashDirectory(context)
}
