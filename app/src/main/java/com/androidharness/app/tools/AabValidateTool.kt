package com.androidharness.app.tools

import com.androidharness.app.data.env.BundletoolInstaller
import com.androidharness.app.data.env.BundletoolRepository
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.data.env.ShellTierRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Validates an Android App Bundle with Google's `bundletool`, offline.
 *
 * Only checks that can be made from the file itself: the archive is a readable zip, it is
 * an App Bundle rather than an APK, and its manifest names a package and a version. Signing
 * is reported as a fact about the file, never as a substitute for a valid bundle: a bundle
 * that fails validation is never described as shippable, whatever its signature says.
 */
class AabValidateTool(
    private val linuxEnv: LinuxEnvironmentManager,
    private val router: ShellTierRouter,
) : Tool {

    override val name = "aab_validate"

    override val description =
        "Validate an Android App Bundle (.aab) on this phone with Google's bundletool, without " +
            "publishing anything. Checks the archive, runs bundletool validate, and reports the " +
            "package name, versionName, versionCode and whether the bundle carries a signature. " +
            "Installs bundletool once on first use if it is missing. A bundle that fails any check " +
            "is reported as invalid even when it is signed. Read-only: it never uploads, never " +
            "changes the file and never touches a signing key."

    override val parametersSchema = Schema.obj(
        mapOf("path" to Schema.string("Workspace path of the .aab file to validate (required).")),
        required = listOf("path"),
    )

    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        return withContext(Dispatchers.IO) {
            validate(args, ctx)
        }
    }

    private suspend fun validate(args: JsonObject, ctx: ToolContext): ToolResult {
        val raw = args["path"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolFailure("Missing required argument: path")
        if (raw.isEmpty()) throw ToolFailure("Path must not be empty.")
        val root = ctx.workspace.shellRoot
            ?: throw ToolFailure("This workspace has no filesystem path to read the bundle from.")
        val aab = File(raw).let { if (it.isAbsolute) it else File(root, raw) }
        if (!aab.isFile) throw ToolFailure("Bundle not found: $raw")
        if (!aab.name.endsWith(".aab", ignoreCase = true)) {
            throw ToolFailure("'${aab.name}' is not an .aab file. Use aab_validate only on an App Bundle.")
        }
        if (!linuxEnv.isReady) throw ToolFailure("The Linux environment is not ready. Install it first, then retry.")

        val jar = installBundletoolJar(linuxEnv)
        // bundletool writes temp zips under a Termux path that does not exist here, so point
        // java.io.tmpdir at a directory this process owns.
        val tempDir = File(linuxEnv.prefix, "tmp/bundletool")
        tempDir.mkdirs()
        val tmp = "-Djava.io.tmpdir='${tempDir.absolutePath}'"
        val where = aab.parentFile ?: root

        val validate = router.run(
            "java $tmp -jar '${jar.absolutePath}' validate --bundle='${aab.absolutePath}'",
            where, 180_000, 64_000,
        )
        val valid = validate.exitCode == 0 && !validate.timedOut
        val failureText = (validate.rawOutput + validate.rawStderr).trim()

        var manifest = ""
        if (valid) {
            val dump = router.run(
                "java $tmp -jar '${jar.absolutePath}' dump manifest --bundle='${aab.absolutePath}'",
                where, 120_000, 256_000,
            )
            manifest = dump.rawOutput + dump.rawStderr
        }

        val signed = valid && bundleHasSignature(aab)
        return ToolResult(valid, buildReport(aab, valid, validate.exitCode, validate.timedOut, manifest, signed, failureText))
    }

    private fun buildReport(
        aab: File,
        valid: Boolean,
        exitCode: Int,
        timedOut: Boolean,
        manifest: String,
        signed: Boolean,
        failureText: String,
    ): String {
        val lines = mutableListOf<String>()
        lines += aab.name + (if (valid) " is a valid App Bundle." else " is NOT a valid App Bundle.")
        lines += ""
        val status = if (valid) "validation passed" else "validation failed"
        var summary = "bundletool " + BundletoolRepository.VERSION + ", " + status + " (exit " + exitCode
        if (timedOut) summary += ", timed out"
        summary += ")."
        lines += summary
        manifestAttribute(manifest, "package")?.let { lines += "Package: $it" }
        manifestAttribute(manifest, "versionName")?.let { lines += "versionName: $it" }
        manifestAttribute(manifest, "versionCode")?.let { lines += "versionCode: $it" }
        if (valid) {
            lines += "Signature: " + if (signed) "present (jar signature)"
            else "none - this bundle is unsigned; Play needs an upload key."
        }
        if (!valid) {
            lines += ""
            lines += "Why it failed:"
            failureText.lineSequence().filter { it.isNotBlank() }.take(6).forEach { lines += it }
        }
        return lines.joinToString("\n").trimEnd()
    }
}

/** File-level helpers with no receiver and no extension, so they cannot be shadowed. */
private fun installBundletoolJar(linuxEnv: LinuxEnvironmentManager): File {
    val toolsDir = File(linuxEnv.prefix, "share/java")
    return try {
        BundletoolInstaller(toolsDir).install()
    } catch (e: Exception) {
        throw ToolFailure("Could not install bundletool: " + (e.message ?: "download failed"))
    }
}

/** A signed bundle is a jar, so its signature lives under META-INF/*.RSA (or .DSA/.EC). */
internal fun bundleHasSignature(jar: File): Boolean {
    return try {
        java.util.zip.ZipFile(jar).use { zip ->
            zip.entries().asSequence().any { entry ->
                val entryName = entry.name
                entryName.startsWith("META-INF/") &&
                    !entryName.substringAfterLast('/').contains('/') &&
                    (entryName.endsWith(".RSA", true) || entryName.endsWith(".DSA", true) || entryName.endsWith(".EC", true))
            }
        }
    } catch (e: Exception) {
        false
    }
}

/** Reads one attribute from bundletool's manifest dump, tolerating the aapt2 text shape. */
internal fun manifestAttribute(dump: String, name: String): String? {
    val pattern = "android:" + name + "\\(0x[0-9a-fA-F]+\\)?=[\"]?([^\"\\n]+)[\"]?"
    val match = Regex(pattern).find(dump) ?: return null
    val value = match.groupValues.getOrNull(1)?.trim()
    return if (value.isNullOrEmpty()) null else value
}
