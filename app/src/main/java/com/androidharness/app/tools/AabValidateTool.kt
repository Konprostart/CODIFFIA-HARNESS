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
            "publishing anything. Checks the archive, runs `bundletool validate`, and reports the " +
            "package name, versionName, versionCode and whether the bundle carries a signature. " +
            "Installs bundletool once on first use if it is missing. A bundle that fails any check " +
            "is reported as invalid even when it is signed. Read-only: it never uploads, never " +
            "changes the file and never touches a signing key."
    override val parametersSchema = Schema.obj(
        mapOf(
            "path" to Schema.string("Workspace path of the .aab file to validate (required)."),
        ),
        required = listOf("path"),
    )
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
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

        val jar = installBundletool()
        // bundletool writes temp zips under a Termux path that does not exist here, so point
        // java.io.tmpdir at a directory this process owns.
        val tempDir = File(linuxEnv.prefix, "tmp/bundletool").apply { mkdirs() }
        val tmp = "-Djava.io.tmpdir='${tempDir.absolutePath}'"
        val command = "java $tmp -jar '${jar.absolutePath}' validate --bundle='${aab.absolutePath}'"
        val result = router.run(command, aab.parentFile ?: root, timeoutMs = 180_000, maxOutput = 64_000)
        val output = (result.rawOutput + result.rawStderr).trim()
        val valid = result.exitCode == 0 && !result.timedOut

        // Read the identifiers only from a bundle that bundletool accepted.
        val manifest = if (valid) {
            router.run(
                "java $tmp -jar '${jar.absolutePath}' dump manifest --bundle='${aab.absolutePath}'",
                aab.parentFile ?: root, timeoutMs = 120_000, maxOutput = 256_000,
            ).let { (it.rawOutput + it.rawStderr) }
        } else ""

        val unsigned = valid && !hasSignature(aab)
        val report = buildString {
            append(fileNameOf(aab)).append(if (valid) " is a valid App Bundle" else " is NOT a valid App Bundle")
            append(".\n\n")
            append("bundletool ").append(BundletoolRepository.VERSION).append(", ")
            append(if (valid) "validation passed" else "validation failed")
            append(" (exit ").append(result.exitCode)
            if (result.timedOut) append(", timed out")
            append(").\n")
            val pkg = manifest.value("package")
            if (pkg != null) append("Package: ").append(pkg).append('\n')
            val verName = manifest.value("versionName")
            if (verName != null) append("versionName: ").append(verName).append('\n')
            val verCode = manifest.value("versionCode")
            if (verCode != null) append("versionCode: ").append(verCode).append('\n')
            if (valid) {
                append("Signature: ")
                append(if (unsigned) "none — this bundle is unsigned; Play needs an upload key." else "present (jar signature)")
                append('\n')
            }
            if (!valid) {
                append("\nWhy it failed:\n")
                append(output.lineSequence().filter { it.isNotBlank() }.take(6).joinToString("\n"))
            }
        }.trimEnd()
        ToolResult(valid, report)
    }

    /** Installs bundletool on first use, through the same tools directory the SDK uses. */
    private fun installBundletool(): File {
        val toolsDir = File(linuxEnv.prefix, "share/java")
        val installer = BundletoolInstaller(toolsDir)
        return runCatching { installer.install() }.getOrElse { e ->
            throw ToolFailure("Could not install bundletool: ${e.message ?: "download failed"}")
        }
    }

    /** A signed bundle is a jar, so its signature lives under META-INF/*.RSA (or .DSA/.EC). */
    private fun hasSignature(aab: File): Boolean = runCatching {
        java.util.zip.ZipFile(aab).use { zip ->
            zip.entries().asSequence().any { entry ->
                val name = entry.name
                name.startsWith("META-INF/") &&
                    !name.substringAfterLast('/').contains('/') &&
                    listOf(".RSA", ".DSA", ".EC").any { name.endsWith(it, ignoreCase = true) }
            }
        }
    }.getOrDefault(false)

    private fun fileNameOf(file: File) = file.name

    /** Reads one attribute from bundletool's manifest dump, tolerating the aapt2 text shape. */
    private fun String.value(name: String): String? {
        val match = Regex("""android:$name(?:\(0x[0-9a-fA-F]+\))?=["]?([^"\n]+)["]?""").find(this) ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }
}
