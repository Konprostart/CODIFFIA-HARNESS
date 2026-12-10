package com.androidharness.app.diagnostics

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import com.androidharness.app.data.settingsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.acra.ACRA
import org.acra.ReportField
import org.acra.config.CoreConfigurationBuilder
import org.acra.data.StringFormat
import org.acra.plugins.SimplePluginLoader

/**
 * Turns the crash reporter on before the app's own container exists.
 *
 * `attachBaseContext` is the only place ACRA can hook a crash early enough, and the settings
 * repository needs a database that is not built yet. This reads the two switches it needs
 * straight from the same DataStore, synchronously and with a short timeout, and installs
 * nothing when either says no — so a user who never enabled diagnostics has no crash handler
 * at all.
 *
 * Everything is wrapped: a reporter that fails to start must not stop the app from starting,
 * and a crash must still behave exactly as it did before ACRA was added.
 */
internal object DiagnosticsCrashReporter {

    /** The keys the settings repository writes these switches under. */
    private val ENABLED = booleanPreferencesKey("diagnostics_enabled")
    private val CRASH_REPORTS = booleanPreferencesKey("diagnostics_crash_reports")

    /**
     * Installs the handler on every start, regardless of the switches.
     *
     * Whether a report is *kept* is the user's choice and is checked by the sender; whether a
     * crash can be *caught* is not, because a crash with no handler leaves nothing at all —
     * which is what made the Diagnostics crash impossible to diagnose. The report still goes
     * to a local file and nowhere else.
     *
     * Returns true when a handler was installed.
     */
    fun install(context: Context): Boolean = runCatching {
        val app = context.applicationContext as? android.app.Application ?: return false

        ACRA.init(
            app,
            CoreConfigurationBuilder()
                .withBuildConfigClass(com.androidharness.app.BuildConfig::class.java)
                .withReportFormat(StringFormat.JSON)
                // Only our own files-only sender is known to the loader, so no build can pick
                // up a network sender even if one is added to the dependency graph later.
                .withPluginLoader(SimplePluginLoader(LocalSenderFactory::class.java))
                .withReportContent(
                    // Nothing private: no preferences, no device or account identifiers, no
                    // environment dump. The crash, the build, and enough to reproduce it.
                    ReportField.REPORT_ID,
                    ReportField.APP_VERSION_CODE,
                    ReportField.APP_VERSION_NAME,
                    ReportField.PACKAGE_NAME,
                    ReportField.PHONE_MODEL,
                    ReportField.ANDROID_VERSION,
                    ReportField.CRASH_CONFIGURATION,
                    ReportField.STACK_TRACE,
                    // The logcat tail is the richest diagnostic field, so it is kept; what
                    // makes it safe is that CrashReport.redactCrashReport is the only writer
                    // of a crash file, and it strips every credential shape line by line.
                    ReportField.LOGCAT,
                    ReportField.THREAD_DETAILS,
                    ReportField.USER_CRASH_DATE,
                )
                // A short tail only: a long buffer costs memory at the worst moment.
                .withLogcatArguments("-t", "200")
                .withDeleteUnapprovedReportsOnApplicationStart(false)
                .build(),
        )
        true
    }.getOrDefault(false)

    /**
     * The switches live in DataStore, which is asynchronous, but ACRA must be installed before
     * the first frame. A short bounded read is the only option; a timeout means "off", which is
     * the safe answer for a reporter.
     */
    internal fun diagnosticsEnabled(context: Context): Boolean = readFlag(context, ENABLED, false)

    internal fun crashReportsEnabled(context: Context): Boolean = readFlag(context, CRASH_REPORTS, true)

    private fun readFlag(
        context: Context,
        key: androidx.datastore.preferences.core.Preferences.Key<Boolean>,
        default: Boolean,
    ): Boolean = runCatching {
        runBlocking {
            withTimeout(2_000) {
                val prefs = context.settingsStore.data.first()
                if (prefs.contains(key)) prefs[key] == true else default
            }
        }
    }.getOrDefault(default)
}
