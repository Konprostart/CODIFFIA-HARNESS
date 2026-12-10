package com.androidharness.app.diagnostics

import android.content.Context
import org.acra.config.CoreConfiguration
import org.acra.data.CrashReportData
import org.acra.sender.ReportSender
import org.acra.sender.ReportSenderException
import java.io.File

/**
 * Writes a crash report to the app's own storage and sends it nowhere.
 *
 * CODIFFIA runs on the phone and must never transmit a report on its own, so this is the only
 * sender registered: one file per crash under `filesDir/diagnostics/crashes`. The directory is
 * app-private, so no other application can read it, and nothing here touches the network.
 *
 * A failure is reported to ACRA as a [ReportSenderException] and never thrown further: a crash
 * reporter that fails must not turn one crash into two.
 */
class LocalCrashSender(
    private val context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
) : ReportSender {

    /** ACRA hands over the assembled report; it is stored as JSON, one file per crash. */
    override fun send(context: Context, errorContent: CrashReportData) {
        // The handler is installed on every start; keeping a file is the user's choice, read
        // here so toggling the switch needs no reinstall of the handler.
        if (!shouldStoreCrash(
                DiagnosticsCrashReporter.diagnosticsEnabled(context),
                DiagnosticsCrashReporter.crashReportsEnabled(context),
            )
        ) return
        try {
            val dir = crashDirectory(context).apply { mkdirs() }
            // The report carries a logcat tail, which can hold paths, prompt text or a token a
            // log line happened to include. [redactCrashReport] applies the same redactor the
            // export uses, line by line, so nothing sensitive reaches this file or any other:
            // the redacted text is the only thing written, and no raw copy is kept.
            val json = redactCrashReport(errorContent.toJSON())
            val name = "crash-${clock()}-${json.hashCode().toUInt().toString(16)}.txt"
            File(dir, name).writeText(json)
            prune(dir)
        } catch (e: Exception) {
            throw ReportSenderException("Could not store the crash report locally.", e)
        }
    }

    companion object {
        /** Reports kept before the oldest is removed. */
        const val MAX_REPORTS = 20

        fun crashDirectory(context: Context): File = File(File(context.filesDir, "diagnostics"), "crashes")

        /** Newest first, by file name: the timestamp is part of it. */
        fun reports(context: Context): List<File> =
            crashDirectory(context).listFiles { f -> f.isFile && f.name.endsWith(".txt") }
                ?.sortedWith(compareByDescending { it.name })
                ?: emptyList()

        fun count(context: Context): Int = reports(context).size

        fun latestAt(context: Context): Long? =
            reports(context).firstOrNull()?.name?.removePrefix("crash-")?.substringBefore('-')?.toLongOrNull()

        /** Keeps the directory bounded without a background job: the sender runs rarely. */
        private fun prune(dir: File) {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
                ?.sortedWith(compareByDescending { it.name })
                ?: return
            files.drop(MAX_REPORTS).forEach { it.delete() }
        }
    }
}

/**
 * Registers [LocalCrashSender] with ACRA.
 *
 * The core library has no sender of its own, so production builds need a factory that the
 * plugin loader can find. This one is added to the loader explicitly, which keeps every
 * network-capable sender out of the build.
 */
class LocalSenderFactory : org.acra.sender.ReportSenderFactory {
    override fun create(context: Context, config: CoreConfiguration): ReportSender = LocalCrashSender(context)
    override fun enabled(config: CoreConfiguration): Boolean = true
}

/**
 * Should a report be kept for this crash?
 *
 * Both switches must be on: the Diagnostics master switch, and crash collection within it.
 * Turning either off stops new files without touching the ones already stored.
 */
internal fun shouldStoreCrash(diagnosticsEnabled: Boolean, crashReportsEnabled: Boolean): Boolean =
    diagnosticsEnabled && crashReportsEnabled
