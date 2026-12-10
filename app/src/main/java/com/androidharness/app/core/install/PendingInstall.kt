package com.androidharness.app.core.install

import android.content.Context

import com.androidharness.app.data.apks.ApkInstaller

/**
 * Remembers that `app_test` opened Android's installer, across an app restart.
 *
 * The installer is a separate process and the person may stay on its screen long enough for
 * Android to take CODIFFIA out of memory. The tool's own arguments then come back without
 * `install_confirmed`, and a second "Done?" prompt for an install that already happened is
 * noise. This note is what lets a later call in the same session say what it is waiting for.
 *
 * Only facts about a screen are stored: the package and the APK's path. Nothing is written
 * after an install, because the phone's PackageManager is the record of what was installed.
 */
object PendingInstall {

    private const val PREFS = "app_test_install"
    private const val KEY_PACKAGE = "package"
    private const val KEY_PATH = "path"

    /** Called right after the installer screen is opened. */
    fun remember(context: Context, plan: ApkInstaller.Plan) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PACKAGE, plan.packageName)
            .putString(KEY_PATH, plan.apk.absolutePath)
            .apply()
    }

    /** The package the last call asked to install, or null when there is no open hand-off. */
    fun packageOf(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PACKAGE, null)

    /** Cleared once a call has read the phone and reported the outcome. */
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
