package com.androidharness.app.core.install

import com.androidharness.app.data.apks.ApkInstaller

/**
 * The install half of `app_test`: where it is, and what to do next.
 *
 * The install itself is one system screen, and this app cannot see past it. So the work is
 * split in two: [begin] checks the APK and the device and says exactly what the person is
 * about to confirm; [verify] reads the result back from the phone and only then allows a test
 * run. A tool that wrote "installed" after opening a screen would be lying whenever the person
 * tapped Cancel.
 */
object AppTestInstall {

    /** Where one install attempt stands. */
    sealed interface Step

    /** Stopped before the installer opened, with the reason a person can act on. */
    data class Blocked(val reason: String) : Step

    /** The installer was opened; the app is not installed until [verify] says so. */
    data class AwaitingConfirmation(val plan: ApkInstaller.Plan, val message: String) : Step

    /** The phone reports the app installed at this version. */
    data class Installed(val plan: ApkInstaller.Plan, val installedVersionCode: Long) : Step

    /**
     * Whether the installer may be opened for [plan], and what to tell the person.
     *
     * Every refusal arrives here rather than after the system screen: by then the only
     * feedback is Android's own, which neither names this project nor says what to change.
     */
    fun begin(plan: ApkInstaller.Plan): Step {
        ApkInstaller.check(plan)?.let { return Blocked(it) }
        return AwaitingConfirmation(
            plan,
            "Android's installer is open for ${ApkInstaller.describe(plan)}\n" +
                "It is the system screen, not this app: the install happens only when you tap Install there, " +
                "and nothing is installed if you cancel. When the screen closes, run app_test again and CODIFFIA " +
                "asks the phone what was actually installed before it tests anything.",
        )
    }

    /**
     * What the phone says after the installer screen closed.
     *
     * A package that was not there before and is there now is an install. A package that was
     * already there has to be present at the new version code or higher: "still the old one"
     * and "updated" look identical to a presence check, and reporting the first as the second
     * is the failure this whole split exists to avoid.
     */
    fun verify(plan: ApkInstaller.Plan, currentVersionCode: Long?): Step? {
        if (currentVersionCode == null) return null // not installed: nothing happened
        if (plan.replacesInstalled) {
            val before = plan.installedVersionCode ?: return null
            val expected = plan.versionCode?.toLong() ?: return null
            if (currentVersionCode < expected && currentVersionCode <= before) return null
        }
        return Installed(plan, currentVersionCode)
    }
}
