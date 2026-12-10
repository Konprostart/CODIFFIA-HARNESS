package com.androidharness.app.data.apks

import java.io.File

/**
 * Projects that build an APK with their own `build-apk.sh` instead of Gradle.
 *
 * A Java project built by a script (the shape this repo's own `build-apk.sh` has) has no
 * `assembleDebug` task, so the Gradle path finds nothing and the build was reported as "no
 * APK" even when the script succeeded. The contract is deliberately narrow:
 *
 *  - the project root has an `AndroidManifest.xml` *and* the script, because a script without
 *    a manifest is not an Android project and a manifest without the script has nothing to run;
 *  - the APK is the one the script names on an `APK: <path>` line, or, when it names none,
 *    the newest `.apk` the script left in the project that was not there before the run.
 *
 * Nothing here trusts the exit code: a script that exits 0 without writing a file is a failed
 * build, and the caller is told so.
 */
object ScriptApkBuild {

    private const val MANIFEST = "AndroidManifest.xml"
    private const val SCRIPT = "build-apk.sh"

    /** The script's documented way of saying where it put the APK. */
    private val APK_LINE = Regex("(?m)^\\s*APK:\\s*(.+?)\\s*$")

    /** A path the script may name: relative to the project, or absolute but still a file. */
    data class Declared(val path: String)

    /** Why a script project's build did not produce an APK. */
    data class Missing(val reason: String)

    /** True when [root] builds through its own script. */
    fun isScriptProject(root: File): Boolean = runCatching { scriptOf(root) != null }.getOrDefault(false)

    /**
     * The script to run for [root], or null when the project does not use one.
     *
     * The last segment of the path is compared exactly, so a folder called `xbuild-apk.sh` or
     * a file named `build-apk.sh.bak` never counts as the project's script.
     */
    fun scriptOf(root: File): File? {
        val manifest = runCatching { File(root, MANIFEST).isFile }.getOrDefault(false)
        if (!manifest) return null
        val script = File(root, SCRIPT)
        if (!runCatching { script.isFile }.getOrDefault(false)) return null
        // The file's own name is the script name: a parent folder that merely ends in the same
        // text is not this project's build script.
        if (script.name != SCRIPT) return null
        return script
    }

    /**
     * The APK path the build output names, relative to [root] when it can be.
     *
     * The last `APK:` line wins: a script that prints progress may name an intermediate file
     * first. An absolute path inside the project is reported relative to it, so the stored
     * file's location does not depend on where the project happens to be mounted.
     */
    fun declaredPath(root: File, output: String): File? {
        val declared = APK_LINE.findAll(output).map { it.groupValues[1].trim() }.lastOrNull()
            ?: return null
        val cleaned = declared.removeSurrounding("\"").removeSurrounding("'").takeIf { it.isNotEmpty() }
            ?: return null
        val file = File(cleaned).let { if (it.isAbsolute) it else File(root, cleaned) }
        return runCatching { file.canonicalFile }.getOrDefault(file)
    }

    /**
     * The APK a finished script build produced.
     *
     * [before] is every APK that existed in the project when the run started, so a script that
     * names nothing still counts only the files it wrote. A file that did not change since
     * [startedAt] is an old build and is not offered: "the script left the previous APK there"
     * is not a build output.
     */
    fun resolve(root: File, output: String, before: Set<String>, startedAt: Long): Result<File> {
        val declared = declaredPath(root, output)
        if (declared != null) {
            if (!declared.isFile) return Result.failure(IllegalStateException(
                "The build printed APK: ${declared.path}, but no file is there. The script did not finish writing it.",
            ))
            if (!declared.name.endsWith(".apk", ignoreCase = true)) {
                return Result.failure(IllegalStateException("${declared.name} is not an .apk file."))
            }
            return Result.success(declared)
        }
        val written = apksUnder(root)
            .filter { it.canonicalPath !in before && it.lastModified() >= startedAt - FRESH_SLACK_MS }
            .sortedByDescending { it.lastModified() }
            .firstOrNull()
        return if (written != null) {
            Result.success(written)
        } else {
            Result.failure(IllegalStateException(
                "The script finished but no APK was written. A script project must print its output as " +
                    "\"APK: <path>\", or leave a newly built .apk file in the project.",
            ))
        }
    }

    /**
     * Every APK in the project, skipping build folders the app itself owns.
     *
     * The store under `.harness/apk` is excluded on purpose: its files are copies the app made,
     * and counting one as a build output would file the same APK again on every run.
     */
    fun apksUnder(root: File): List<File> = root.walkTopDown()
        // The store under .harness/apk holds copies this app made; counting one as a build
        // output would file the same APK again on every run.
        .onEnter { it == root || (it.name != ".git" && !(it.name == ".harness" && it.parentFile == root)) }
        .filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
        .toList()

    /** The set of APK paths [apksUnder] returns now, for the before/after comparison. */
    fun snapshot(root: File): Set<String> = apksUnder(root).map { it.canonicalPath }.toSet()

    /** A file's modification time is not reliable below this; a fresh write is well inside it. */
    private const val FRESH_SLACK_MS = 2_000L

    /**
     * The check [ApkStore.buildOutput] applies before filing a Gradle build, as one place:
     * the file exists, is non-empty and is a zip. Returns null when it is usable.
     */
    fun checkReadable(apk: File): String? = when {
        !apk.isFile -> "No APK at ${apk.path}."
        apk.length() < 1_024 -> "${apk.name} is ${apk.length()} bytes, so it is not a finished APK."
        else -> {
            val head = ByteArray(4)
            val read = runCatching { java.io.RandomAccessFile(apk, "r").use { it.read(head) } }.getOrDefault(0)
            if (read < 4 || head[0] != 0x50.toByte() || head[1] != 0x4B.toByte()) {
                "${apk.name} is not a zip, so it is not an APK."
            } else null
        }
    }
}
