package com.androidharness.app.tools

import java.io.File
import java.nio.file.Files

/**
 * A scratch folder for guard tests.
 *
 * The system temp dir is app-private storage on Android, and app-private storage
 * is exactly what AccessGuard refuses, so a folder made there would make every
 * guard answer "private". Try the shared-storage equivalents first and fall back to
 * the system temp dir (CI), which is outside the app packages and therefore fine.
 */
internal fun guardTmp(prefix: String): File {
    val candidates = listOfNotNull(
        System.getenv("EXTERNAL_STORAGE")?.let { File(it, "Android/data/com.androidharness.app/files/.harness-test") },
        File("/storage/emulated/0/Android/data/com.androidharness.app/files/.harness-test"),
        File(System.getProperty("java.io.tmpdir") ?: "/tmp", "harness-guard-tests"),
    )
    for (base in candidates) {
        val made = runCatching { base.mkdirs(); Files.createTempDirectory(base.toPath(), prefix).toFile() }.getOrNull()
        if (made != null && made.isDirectory) return made
    }
    return Files.createTempDirectory(prefix).toFile()
}
