package com.androidharness.app.data.apks

import java.io.File

/**
 * Where a project's built APKs live, and how they are listed.
 *
 * One rule keeps projects apart: an APK is stored under **that project's own folder**, at
 * `.harness/apk/<versionName>-<versionCode>/<variant>/<file>.apk`, so two projects can use
 * the same version numbers and the same variant without ever seeing each other's files.
 * The path is derived from the project root by [directoryFor], never from a name the model
 * supplies, so a build cannot be filed under someone else's project.
 *
 * Nothing is deleted here. A build adds one file; old builds stay until the user removes
 * the project, which is what makes "install the previous version" possible.
 */
data class StoredApk(
    /** Version name as the build declared it, for example "1.2". */
    val versionName: String,
    val versionCode: Int,
    /** `debug` or `release`. */
    val variant: String,
    val file: File,
    val builtAt: Long,
) {
    val sizeBytes: Long get() = file.length()
}

/**
 * Reads and writes the APK store of one project.
 *
 * [root] is the project's own workspace folder; every path this class touches is inside
 * `<root>/.harness/apk`, so a project can never list or overwrite another's builds.
 */
class ApkStore(private val root: File) {

    /** `<root>/.harness/apk`. */
    val base: File get() = File(File(File(root, ".harness"), "apk"), "")

    /**
     * The folder one build is filed under: `.harness/apk/1.2-5/debug`.
     *
     * A version that cannot be used as a folder name is normalised rather than trusted, so
     * a manifest value can never point the store outside the project.
     */
    fun directoryFor(versionName: String, versionCode: Int, variant: String): File {
        val safeName = versionName.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "0" }
        val safeCode = versionCode.coerceAtLeast(0)
        val safeVariant = when (variant.lowercase()) {
            "release" -> "release"
            else -> "debug"
        }
        return File(File(base, "$safeName-$safeCode"), safeVariant)
    }

    /**
     * Copies [built] (an APK Gradle produced) into the project's store.
     *
     * Returns the stored file. A second build of the same version and variant replaces the
     * file of that build, because it is the same app; a new version or a different variant
     * gets its own folder, so earlier builds survive.
     */
    fun store(built: File, versionName: String, versionCode: Int, variant: String): File {
        require(built.isFile && built.length() > 0) { "The build did not produce an APK to keep." }
        val target = directoryFor(versionName, versionCode, variant)
        if (!target.isDirectory) target.mkdirs()
        val destination = File(target, built.name)
        built.copyTo(destination, overwrite = true)
        return destination
    }

    /**
     * Every stored build, newest first.
     *
     * A folder whose name does not parse is skipped rather than guessed; a project with no
     * builds returns an empty list, which the screen shows as "no APK yet".
     */
    fun list(): List<StoredApk> {
        val folders = base.listFiles { f -> f.isDirectory } ?: return emptyList()
        val out = mutableListOf<StoredApk>()
        for (versionFolder in folders) {
            val (name, code) = parseVersionFolder(versionFolder.name) ?: continue
            val variants = versionFolder.listFiles { f -> f.isDirectory } ?: continue
            for (variantFolder in variants) {
                val apks = variantFolder.listFiles { f -> f.isFile && f.name.endsWith(".apk") } ?: continue
                for (apk in apks) {
                    out += StoredApk(name, code, variantFolder.name, apk, apk.lastModified())
                }
            }
        }
        return out.sortedWith(compareByDescending<StoredApk> { it.versionCode }.thenByDescending { it.builtAt })
    }

    /** The single most recent build, or null when the project has none. */
    fun latest(): StoredApk? = list().firstOrNull()

    /** The newest build of one variant, for offering "install the debug one" directly. */
    fun latest(variant: String): StoredApk? = list().firstOrNull { it.variant.equals(variant, ignoreCase = true) }

    /** `1.2-5` to ("1.2", 5); null when the folder was not written by [directoryFor]. */
    internal fun parseVersionFolder(folder: String): Pair<String, Int>? {
        val dash = folder.lastIndexOf('-')
        if (dash <= 0) return null
        val code = folder.substring(dash + 1).toIntOrNull() ?: return null
        return folder.substring(0, dash) to code
    }

    companion object {
        /**
         * The APKs a Gradle build writes, by variant, relative to an Android module.
         *
         * AGP has used `outputs/apk/<variant>/` for years and `outputs/apk/<variant>/<flavour>/`
         * for a flavoured build; both are searched, and the newest file wins. This is a
         * reading of the build's own output, not a path the user types.
         */
        fun apkCandidates(moduleDir: File, variant: String): List<File> {
            val outputs = File(moduleDir, "build/outputs/apk")
            if (!outputs.isDirectory) return emptyList()
            return outputs.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".apk") }
                .filter { it.parentFile?.path?.contains(File.separator + variant) == true || it.name.contains(variant) }
                .filterNot { it.name.contains("unsigned") }
                .sortedByDescending { it.lastModified() }
                .toList()
        }

        /** Where a Gradle module for an app usually is: `app/`, else the project root. */
        fun moduleDir(root: File): File = File(root, "app").takeIf { it.isDirectory } ?: root

        /**
         * The newest APK a `gradlew <task>` produced under [root], for any of the Gradle task
         * paths the app can be built with (`assembleDebug`, `assembleRelease`,
         * `assembleFreeDebug`, `bundle` excluded because it writes no APK).
         *
         * The task name is read, not assumed: `assembleRelease` must not file a debug APK.
         */
        fun buildOutput(root: File, task: String, prefix: File?): ApkBuildOutput? {
            val variant = variantOf(task) ?: return null
            val module = moduleDir(root)
            val apk = apkCandidates(module, variant).firstOrNull() ?: return null
            val metadata = readMetadata(apk, prefix) ?: return null
            return ApkBuildOutput(apk = apk, variant = variant, metadata = metadata)
        }

        /** `assembleDebug` to `debug`, `assembleFreeRelease` to `release`; null for other tasks. */
        fun variantOf(task: String): String? {
            val name = task.trim().substringAfterLast(' ').substringAfterLast('/').substringAfterLast(':')
            if (!name.startsWith("assemble")) return null
            val suffix = name.removePrefix("assemble")
            if (suffix.isBlank()) return null
            return when {
                suffix.endsWith("Release", ignoreCase = true) -> "release"
                suffix.endsWith("Debug", ignoreCase = true) -> "debug"
                else -> null
            }
        }

        /**
         * The same reading for a project that builds with its own script.
         *
         * A script has no task name to read, so the variant comes from what it is: a script
         * that mentions `release` is a release build, everything else is filed as debug. The
         * APK itself is found by [ScriptApkBuild], which requires the file the script wrote.
         */
        fun scriptVariant(command: String): String =
            if (Regex("(?i)\\brelease\\b").containsMatchIn(command)) "release" else "debug"

        /**
         * True when [command] runs a script build (`sh build-apk.sh`, `./build-apk.sh`), so the
         * screen knows to look for the script's APK instead of a Gradle task's.
         */
        fun isScriptCommand(command: String): Boolean =
            Regex("(^|[/\\s])build-apk\\.sh(\\s|$)").containsMatchIn(command)

        /**
         * versionName and versionCode as the APK itself declares them, read with aapt2 from
         * the app's own Linux toolchain.
         *
         * Returns null when the toolchain or the tool is absent, so a build on a machine
         * without aapt2 files nothing rather than inventing a version number. Nothing here
         * guesses from `build.gradle.kts`, because the built file is the fact.
         *
         * [prefix] is the Linux prefix that holds `bin/aapt2` (see `LinuxEnvironment.prefix`).
         */
        fun readMetadata(apk: File, prefix: File?): ApkMetadata? {
            if (prefix == null) return null
            val aapt2 = File(File(prefix, "bin"), "aapt2").takeIf { it.canExecute() } ?: return null
            val process = runCatching {
                ProcessBuilder(aapt2.absolutePath, "dump", "badging", apk.absolutePath)
                    .redirectErrorStream(true)
                    .start()
            }.getOrNull() ?: return null
            val output = runCatching { process.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
            process.waitFor()
            return parseBadging(output)
        }

        /**
         * versionName and versionCode out of aapt2's badging line:
         * `package: name='x' versionCode='13' versionName='1.12' ...`
         */
        fun parseBadging(output: String): ApkMetadata? {
            val line = output.lineSequence().firstOrNull { it.startsWith("package:") } ?: return null
            val name = Regex("versionName='([^']*)'").find(line)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            val code = Regex("versionCode='([^']*)'").find(line)?.groupValues?.get(1)?.toIntOrNull()
            if (name == null || code == null) return null
            return ApkMetadata(name, code)
        }
    }
}

/** What an APK declares about itself, read from the built file. */
data class ApkMetadata(val versionName: String, val versionCode: Int)

/** A finished Gradle build: the file, which variant it was, and what it declares. */
data class ApkBuildOutput(val apk: File, val variant: String, val metadata: ApkMetadata)
