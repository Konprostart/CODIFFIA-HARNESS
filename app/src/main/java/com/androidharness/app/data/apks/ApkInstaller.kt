package com.androidharness.app.data.apks

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.androidharness.app.core.install.ApkInspector
import java.io.File

/**
 * Handing an APK to Android's own package installer.
 *
 * CODIFFIA never installs silently here. The installer is a system screen, the person taps
 * Install, and the result is reported from what the system actually says afterwards: the
 * package being present and its version code, read from PackageManager. That is the whole of
 * the contract this class can promise.
 */
object ApkInstaller {

    /** What the app asked for and where the installer stands. */
    data class Plan(
        val apk: File,
        val packageName: String,
        val versionName: String?,
        val versionCode: Int?,
        /** A package with this id is already installed, so an install is an update. */
        val replacesInstalled: Boolean,
        val installedVersionCode: Long?,
        /** This app may start the installer at all ("install unknown apps"). */
        val canRequestInstall: Boolean,
        /** The uri this APK is shared under; equal paths must yield equal uris. */
        val contentUri: String,
    )

    /**
     * What the person has to know before they confirm anything.
     *
     * One line, no jargon: which app, which version, whether the phone already has it and
     * where the file came from. This is also the record the report quotes, so it names the
     * exact bytes that were handed over.
     */
    fun describe(plan: Plan): String = buildString {
        append(plan.packageName)
        if (plan.versionName != null || plan.versionCode != null) {
            append(" ")
            append(listOfNotNull(plan.versionName, plan.versionCode?.toString()).joinToString(" (").let {
                if (plan.versionName != null && plan.versionCode != null) "$it)" else it
            })
        }
        append(if (plan.replacesInstalled) {
            " replaces the installed ${plan.installedVersionCode?.toString() ?: "build"}"
        } else {
            " is not installed on this phone yet"
        })
        append(". File: ${plan.apk.name} (${plan.apk.length()} bytes).")
    }

    /** Why an APK cannot be offered, or the plan that can. */
    sealed interface Result {
        data class Ready(val plan: Plan) : Result
        data class Refused(val reason: String) : Result
    }

    /**
     * Checks [apk] and the device before the installer screen is opened.
     *
     * [packageManager] is passed in so the checks can be exercised without an app: the
     * decision ("is this the same app, is it newer") is the part worth testing.
     */
    fun plan(
        apk: File,
        packageManager: PackageManager,
        canRequestInstall: Boolean = true,
        contentUri: String = apk.absolutePath,
    ): Result = when (val verdict = ApkInspector.inspect(apk)) {
        is ApkInspector.Verdict.Unusable -> Result.Refused(verdict.reason)
        is ApkInspector.Verdict.Usable -> {
            val installed = runCatching { packageManager.getPackageInfo(verdict.packageName, 0) }.getOrNull()
            Result.Ready(
                Plan(
                    apk = apk,
                    packageName = verdict.packageName,
                    versionName = verdict.versionName,
                    versionCode = verdict.versionCode,
                    replacesInstalled = installed != null,
                    installedVersionCode = installed?.let { pkg ->
                        if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else @Suppress("DEPRECATION") pkg.versionCode.toLong()
                    },
                    canRequestInstall = canRequestInstall,
                    contentUri = contentUri,
                ),
            )
        }
    }

    /** True when this app is allowed to hand APKs to the installer. */
    fun canRequestInstall(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        else true

    /** The "install unknown apps" page, when the app is not allowed to start the installer yet. */
    fun unknownSourcesIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * Opens the system installer for [plan].
     *
     * The URI is a one-file FileProvider grant, so the installer can read this APK and nothing
     * else in the app's storage. Nothing is deleted afterwards; the store owns the file.
     */
    fun start(context: Context, plan: Plan) {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.update", plan.apk)
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /**
     * What the phone says about [packageName] now.
     *
     * This is the only trustworthy result: the installer has no callback CODIFFIA can rely on
     * across a process restart, so the app is read back after the screen closes.
     */
    fun installedVersionCode(packageManager: PackageManager, packageName: String): Long? =
        runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        }.getOrNull()

    /** The launcher intent for an installed package, so "can it actually open" is a real answer. */
    fun launchIntent(packageManager: PackageManager, packageName: String): Intent? =
        runCatching { packageManager.getLaunchIntentForPackage(packageName) }.getOrNull()

    /**
     * Whether the install should be offered, given the plan.
     *
     * An older build over a newer one is refused here rather than by the installer: it would
     * fail there as a generic downgrade, after the person already confirmed.
     *
     * [alreadyConfirmed] is true for a re-check after the installer screen closed, so the
     * "allow unknown apps" refusal is only raised before it opens, not after the person just
     * accepted for that one install.
     */
    fun check(plan: Plan, alreadyConfirmed: Boolean = false): String? = when {
        !plan.canRequestInstall && !alreadyConfirmed ->
            "CODIFFIA is not allowed to install apps yet. Allow \"install unknown apps\" for CODIFFIA, then try again."
        plan.replacesInstalled && plan.versionCode != null && plan.installedVersionCode != null &&
            plan.versionCode < plan.installedVersionCode ->
            "${plan.packageName} ${plan.versionCode} is older than the installed ${plan.installedVersionCode}. " +
                "Uninstalling the installed app first is the only way Android allows a downgrade, and CODIFFIA will not do that."
        else -> null
    }
}
