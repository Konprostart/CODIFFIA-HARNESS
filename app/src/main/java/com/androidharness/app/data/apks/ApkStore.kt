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
    }
}
