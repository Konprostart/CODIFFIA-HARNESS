package com.androidharness.app.data.storage

/**
 * Reading numbers about the phone itself, and turning them into plain sentences.
 *
 * Nothing here runs in the background and nothing is measured until the Storage screen
 * asks, so an idle app costs no battery and no RAM for it. The thresholds are
 * deliberately conservative: a warning that fires on a healthy phone trains people to
 * ignore warnings.
 */
data class MemoryReading(
    val totalBytes: Long,
    val availableBytes: Long,
    /** Android's own low-memory threshold for this device, when it is available. */
    val lowMemoryThreshold: Long? = null,
    /** The heap this app may use, which is what an out-of-memory crash runs into. */
    val appHeapLimitBytes: Long? = null,
    val appHeapAllocatedBytes: Long? = null,
    /** True when the system itself says it is under memory pressure. */
    val systemLowMemory: Boolean = false,
) {
    init {
        require(totalBytes >= 0 && availableBytes >= 0) { "Memory readings cannot be negative." }
    }

    val usedBytes: Long get() = (totalBytes - availableBytes).coerceAtLeast(0)

    /** Share of RAM in use, 0..100. Zero total RAM means "unknown", not "full". */
    val usedPercent: Int get() = if (totalBytes <= 0) 0 else ((usedBytes * 100) / totalBytes).toInt()

    val appHeapPercent: Int
        get() = if (appHeapLimitBytes == null || appHeapLimitBytes <= 0) 0
        else (((appHeapAllocatedBytes ?: 0) * 100) / appHeapLimitBytes).toInt()
}

data class SpaceReading(
    val totalBytes: Long,
    val freeBytes: Long,
) {
    init {
        require(totalBytes >= 0 && freeBytes >= 0) { "Space readings cannot be negative." }
    }

    val usedBytes: Long get() = (totalBytes - freeBytes).coerceAtLeast(0)
    val freePercent: Int get() = if (totalBytes <= 0) 100 else ((freeBytes * 100) / totalBytes).toInt()
}

/** How serious a finding is, so the screen can order and colour it in one place. */
enum class HealthLevel { INFO, WARNING, CRITICAL }

/**
 * One finding about the phone, with the number that caused it.
 *
 * [advice] is what the user can do; it never describes an action the app takes by
 * itself, because none of these warnings delete anything.
 */
data class HealthFinding(
    val level: HealthLevel,
    val title: String,
    val detail: String,
    val advice: String,
    /** What an item would free, when the finding points at cleanable storage. */
    val reclaimableBytes: Long? = null,
)

/**
 * The rules that decide whether a phone is running out of something.
 *
 * Split from the measuring so a threshold can be tested at its edge without a device,
 * and so the same numbers are used by the screen and by any tool that reports health.
 */
object ResourceHealthRules {

    /** Free storage below this share of the device is worth saying out loud. */
    const val LOW_SPACE_PERCENT = 10
    /** Free storage below this share is the danger zone: installs and updates fail. */
    const val CRITICAL_SPACE_PERCENT = 4
    /** An absolute floor, because 10% of a 1 TB phone is still plenty. */
    const val LOW_SPACE_BYTES = 2L * 1024 * 1024 * 1024
    /** RAM in use above this share explains a slow, stuttering app. */
    const val HIGH_RAM_PERCENT = 85
    /** The app's own heap: above this, a large operation risks an out-of-memory crash. */
    const val HIGH_HEAP_PERCENT = 80
    /** A cache larger than this is worth offering to clean. */
    const val LARGE_CACHE_BYTES = 2L * 1024 * 1024 * 1024
    /** Stale build output older than this is a safe cleanup candidate. */
    const val STALE_BUILD_DAYS = 30L

    fun spaceFindings(space: SpaceReading): List<HealthFinding> {
        if (space.totalBytes <= 0) return emptyList()
        val free = space.freeBytes
        val title: String
        val level: HealthLevel
        when {
            space.freePercent <= CRITICAL_SPACE_PERCENT -> { level = HealthLevel.CRITICAL; title = "Almost out of space" }
            space.freePercent <= LOW_SPACE_PERCENT && free <= LOW_SPACE_BYTES ->
                { level = HealthLevel.WARNING; title = "Running low on space" }
            else -> return emptyList()
        }
        return listOf(
            HealthFinding(
                level = level,
                title = title,
                detail = "${formatBytes(free)} free of ${formatBytes(space.totalBytes)} (${space.freePercent}%).",
                advice = "Clean the caches and stale build folders listed below, or move a project to a server.",
            ),
        )
    }

    fun memoryFindings(memory: MemoryReading): List<HealthFinding> {
        val out = mutableListOf<HealthFinding>()
        if (memory.systemLowMemory) {
            out += HealthFinding(
                HealthLevel.CRITICAL,
                "The system is low on memory",
                "Android reports memory pressure right now.",
                "Close other apps, and avoid starting a long build until it settles.",
            )
        }
        if (memory.usedPercent >= HIGH_RAM_PERCENT) {
            out += HealthFinding(
                HealthLevel.WARNING,
                "Memory is nearly full",
                "${formatBytes(memory.usedBytes)} of ${formatBytes(memory.totalBytes)} RAM in use (${memory.usedPercent}%).",
                "Close apps you are not using; a build needs the same memory as the rest of the phone.",
            )
        }
        if (memory.appHeapPercent >= HIGH_HEAP_PERCENT && memory.appHeapLimitBytes != null) {
            out += HealthFinding(
                HealthLevel.WARNING,
                "This app is close to its memory limit",
                "${formatBytes(memory.appHeapAllocatedBytes ?: 0)} of ${formatBytes(memory.appHeapLimitBytes)} in use (${memory.appHeapPercent}%).",
                "Restart the app before a large build; the limit is per app, not per phone.",
            )
        }
        return out
    }

    fun cacheFindings(cacheBytes: Long, scratchBytes: Long = 0): List<HealthFinding> {
        val total = cacheBytes + scratchBytes
        if (total < LARGE_CACHE_BYTES) return emptyList()
        return listOf(
            HealthFinding(
                HealthLevel.INFO,
                "Caches take ${formatBytes(total)}",
                "Package, Gradle and plugin caches: ${formatBytes(cacheBytes)}. Scratch files: ${formatBytes(scratchBytes)}.",
                "Review them below; caches download again when needed, so cleaning them is safe.",
                reclaimableBytes = total,
            ),
        )
    }

    /** Newest first when equal severity, so the worst thing is on top. */
    fun ordered(findings: List<HealthFinding>): List<HealthFinding> = findings.sortedWith(
        compareByDescending<HealthFinding> { it.level }.thenByDescending { it.reclaimableBytes ?: 0L },
    )

    /** Bytes in the units a person reads, with no floating point surprise. */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "0 B"
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${bytes} B" else String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }
}

/**
 * A build folder inside a project, with everything needed to decide whether it may be
 * offered for cleanup.
 *
 * A folder is only ever a candidate when all of this is true: it is a direct child of a
 * project root, its name is exactly `build` or starts with `build-`/`.gradle-`, no file
 * in it changed within [STALE_DAYS], the project has a lock or manifest next to it (so
 * it really is a source project and not a user's data folder that happens to be called
 * build), and its own folder is not in use right now.
 */
data class StaleBuild(
    val projectId: String,
    val projectName: String,
    val path: String,
    val bytes: Long,
    val files: Int,
    val modifiedAt: Long,
    val staleDays: Long,
)

/**
 * Decides which folders are build output rather than the user's source.
 *
 * Everything is a pure function of what was read, so the risky part — deciding that a
 * folder may be deleted — is testable without a filesystem, and cannot quietly widen
 * because of a new folder name.
 */
object BuildArtifactRules {

    /** Names that only ever mean build output. `.gradle` is a real bug magnet, so it is explicit. */
    private val PROJECT_MARKERS = listOf(
        ".git", "gradlew", "gradle.properties", "settings.gradle", "settings.gradle.kts",
        "build.gradle", "build.gradle.kts", "Cargo.toml", "package.json", "pom.xml", "go.mod",
        "pyproject.toml", "Makefile",
    )

    /** True for a direct child name that is build output. */
    fun isBuildFolder(name: String): Boolean =
        name == "build" || name.startsWith("build-") || name == ".gradle"

    /**
     * True when the project root really looks like a source project. A folder with none
     * of these is treated as the user's own data and is never offered.
     */
    fun looksLikeProject(rootEntries: Collection<String>): Boolean =
        rootEntries.any { it in PROJECT_MARKERS }

    /**
     * Why a folder must not be offered, or null when it is safe.
     *
     * [modifiedAt] is the newest modification time anywhere inside the folder, not just
     * its top level: a build that is still writing keeps its nested files fresh even
     * when the top folder looks old.
     */
    fun unsafeReason(
        name: String,
        projectLooksLikeSource: Boolean,
        modifiedAt: Long,
        now: Long,
        staleDays: Long = ResourceHealthRules.STALE_BUILD_DAYS,
        unreadableFiles: Int = 0,
        symlinked: Boolean = false,
    ): String? = when {
        !isBuildFolder(name) -> "not build output"
        !projectLooksLikeSource -> "the project has no manifest or Gradle/Cargo files, so this may be the user's own folder"
        symlinked -> "it is a symlink, so what it points at cannot be judged"
        unreadableFiles > 0 -> "some files inside could not be read, so its age is unknown"
        now <= 0L || modifiedAt <= 0L -> "its age could not be determined"
        (now - modifiedAt) < staleDays * 24L * 60L * 60L * 1000L -> "it changed within the last $staleDays days, so a build may still be running"
        else -> null
    }
}
