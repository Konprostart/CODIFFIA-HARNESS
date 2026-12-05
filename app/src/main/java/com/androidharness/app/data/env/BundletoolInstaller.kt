package com.androidharness.app.data.env

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The `bundletool` jar, which is the only supported way to validate an App Bundle.
 *
 * It is not in Google's SDK repository (that only carries platform archives and the NDK),
 * so it comes from Google's own GitHub release. The URL is a constant rather than something
 * parsed from a listing, and the SHA-256 of the exact release is pinned: a substituted jar
 * is refused before it is renamed into place.
 */
internal object BundletoolRepository {
    const val VERSION = "1.18.3"
    const val FILE_NAME = "bundletool-all-$VERSION.jar"
    const val URL = "https://github.com/google/bundletool/releases/download/$VERSION/$FILE_NAME"
    const val BYTES = 32_520_401L
    const val SHA256 = "a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29"

    fun location(toolsDir: File): File = File(toolsDir, FILE_NAME)
}

internal class BundletoolInstaller(
    private val toolsDir: File,
    private val baseUrl: String = BundletoolRepository.URL,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .callTimeout(15, TimeUnit.MINUTES)
        .build()

    fun installed(): Boolean = BundletoolRepository.location(toolsDir).let { it.isFile && it.length() == BundletoolRepository.BYTES }

    /**
     * Downloads the pinned jar and verifies it against [BundletoolRepository.SHA256].
     * A mismatch deletes the partial file and installs nothing.
     */
    fun install(onProgress: (Long, Long?) -> Unit = { _, _ -> }): File {
        val target = BundletoolRepository.location(toolsDir)
        if (installed()) return target
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${BundletoolRepository.FILE_NAME}.part")
        client.newCall(Request.Builder().url(baseUrl).build()).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code} downloading bundletool." }
            val body = checkNotNull(response.body) { "Empty bundletool download." }
            val total = body.contentLength().takeIf { it > 0 } ?: BundletoolRepository.BYTES
            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            var lastReport = 0L
            onProgress(0, total)
            temp.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        read += n
                        // The pinned size is a ceiling, so a substituted stream cannot fill the disk.
                        check(read <= BundletoolRepository.BYTES) { "bundletool is larger than the pinned release." }
                        val now = System.nanoTime()
                        if (now - lastReport >= 100_000_000L) { onProgress(read, total); lastReport = now }
                    }
                }
            }
            onProgress(read, total)
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != BundletoolRepository.SHA256 || read != BundletoolRepository.BYTES) {
                temp.delete()
                throw IllegalStateException("Checksum mismatch for bundletool. Nothing was installed.")
            }
        }
        if (target.exists()) target.delete()
        check(temp.renameTo(target)) { "Could not install bundletool." }
        return target
    }
}
