package com.androidharness.app.data.storage

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import java.io.File

/**
 * Reads the phone's real numbers when the Storage screen asks for them.
 *
 * There is no poll, no listener and no background service: every call here happens
 * once, on demand, on a background thread, and returns plain values. An app sitting
 * idle therefore spends nothing on this screen's existence.
 */
class DeviceResourceReader(private val context: Context) {

    /** RAM as Android reports it, plus this app's own heap headroom. */
    fun memory(): MemoryReading = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val runtime = Runtime.getRuntime()
        MemoryReading(
            totalBytes = info.totalMem,
            availableBytes = info.availMem,
            lowMemoryThreshold = info.threshold.takeIf { it > 0 },
            appHeapLimitBytes = runtime.maxMemory(),
            appHeapAllocatedBytes = runtime.totalMemory() - runtime.freeMemory(),
            systemLowMemory = info.lowMemory,
        )
    }.getOrElse {
        // A device that refuses the reading is reported as unknown, never as healthy.
        MemoryReading(totalBytes = 0, availableBytes = 0)
    }

    /** The shared storage the user installs to, which is the one that runs out first. */
    fun space(): SpaceReading = runCatching {
        val stats = StatFs(Environment.getDataDirectory().absolutePath)
        SpaceReading(totalBytes = stats.totalBytes, freeBytes = stats.availableBytes)
    }.getOrElse { SpaceReading(0, 0) }

    /**
     * Builds that are safe to offer: a direct `build`/`build-*`/`.gradle` child of a
     * project root, inside a project that looks like source, with nothing changed for
     * [ResourceHealthRules.STALE_BUILD_DAYS] days.
     *
     * The walk refuses to follow symlinks and gives up on a folder it cannot fully read,
     * because an unreadable file could be the one a build is writing right now.
     */
    fun staleBuilds(
        projects: List<Pair<String, Pair<String, File>>>,
        now: Long = System.currentTimeMillis(),
    ): List<StaleBuild> {
        val out = mutableListOf<StaleBuild>()
        for ((id, pair) in projects) {
            val (name, root) = pair
            if (!root.isDirectory || !root.canRead()) continue
            val entries = runCatching { root.list()?.toList().orEmpty() }.getOrDefault(emptyList())
            val looksLikeSource = BuildArtifactRules.looksLikeProject(entries)
            for (entry in entries) {
                if (!BuildArtifactRules.isBuildFolder(entry)) continue
                val folder = File(root, entry)
                val scan = measure(folder)
                if (BuildArtifactRules.unsafeReason(
                        name = entry,
                        projectLooksLikeSource = looksLikeSource,
                        modifiedAt = scan.newest,
                        now = now,
                        unreadableFiles = scan.unreadable,
                        symlinked = scan.symlinked,
                    ) != null
                ) continue
                out += StaleBuild(
                    projectId = id,
                    projectName = name,
                    path = folder.absolutePath,
                    bytes = scan.bytes,
                    files = scan.files,
                    modifiedAt = scan.newest,
                    staleDays = (now - scan.newest) / (24L * 60 * 60 * 1000),
                )
            }
        }
        return out.sortedByDescending { it.bytes }
    }

    private data class FolderScan(val bytes: Long, val files: Int, val newest: Long, val unreadable: Int, val symlinked: Boolean)

    private fun measure(folder: File): FolderScan {
        if (isSymlink(folder)) return FolderScan(0, 0, 0, 0, symlinked = true)
        var bytes = 0L
        var files = 0
        var newest = folder.lastModified()
        var unreadable = 0
        val stack = ArrayDeque<File>()
        stack.add(folder)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = runCatching { dir.listFiles() }.getOrNull()
            if (children == null) {
                // A folder we cannot list cannot be judged safe: report it and skip it.
                unreadable++
                continue
            }
            for (child in children) {
                if (isSymlink(child)) { unreadable++; continue }
                if (child.isDirectory) {
                    stack.add(child)
                    continue
                }
                val length = runCatching { child.length() }.getOrDefault(-1L)
                if (length < 0) { unreadable++; continue }
                bytes += length
                files++
                val modified = child.lastModified()
                if (modified > newest) newest = modified
            }
        }
        return FolderScan(bytes, files, newest, unreadable, symlinked = false)
    }

    private fun isSymlink(file: File): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    /** True when this build asks for the low-memory warning path; kept for tests to pin. */
    val isLowRamDevice: Boolean
        get() = runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
        }.getOrDefault(false)

    @Suppress("unused")
    private val sdkForDisplay: Int get() = Build.VERSION.SDK_INT
}
