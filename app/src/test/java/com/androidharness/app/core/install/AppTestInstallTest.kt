package com.androidharness.app.core.install

import com.androidharness.app.data.apks.ApkInstaller
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules between "a build exists" and "the scenario runs against it".
 *
 * These are pure: a plan is a value, so the cases that matter (an older build, an app that may
 * not install at all, a cancelled install, an install that did not change the version) are all
 * decided without a device.
 */
class AppTestInstallTest {

    private fun plan(
        packageName: String = "com.example.app",
        versionCode: Int? = 12,
        replacesInstalled: Boolean = false,
        installedVersionCode: Long? = null,
        canRequestInstall: Boolean = true,
    ) = ApkInstaller.Plan(
        apk = File("/tmp/app.apk"),
        packageName = packageName,
        versionName = versionCode?.let { "1.$it" },
        versionCode = versionCode,
        replacesInstalled = replacesInstalled,
        installedVersionCode = installedVersionCode,
        canRequestInstall = canRequestInstall,
        contentUri = "content://apk/1",
    )

    @Test
    fun `a fresh install is offered and says the app is new`() {
        val p = plan()
        assertNull(ApkInstaller.check(p))
        assertTrue(ApkInstaller.describe(p).contains("not installed on this phone yet"))
        assertTrue(ApkInstaller.describe(p).contains("com.example.app"))
    }

    @Test
    fun `an update names the version it replaces`() {
        val p = plan(versionCode = 13, replacesInstalled = true, installedVersionCode = 12)
        assertNull(ApkInstaller.check(p))
        assertTrue(ApkInstaller.describe(p).contains("replaces the installed 12"))
    }

    @Test
    fun `a downgrade is refused before the installer opens`() {
        val p = plan(versionCode = 11, replacesInstalled = true, installedVersionCode = 12)
        val reason = ApkInstaller.check(p)
        assertTrue(reason != null && reason.contains("older"))
        // And CODIFFIA says out loud that it will not force it.
        assertTrue(reason!!.contains("will not do that"))
    }

    @Test
    fun `an app that may not install is refused with the setting to change`() {
        val reason = ApkInstaller.check(plan(canRequestInstall = false))
        assertTrue(reason != null && reason.contains("install unknown apps"))
    }

    @Test
    fun `the unknown-apps refusal is not repeated after the installer was confirmed`() {
        assertNull(ApkInstaller.check(plan(canRequestInstall = false), alreadyConfirmed = true))
        // The downgrade rule still holds then: the phone would only fail again.
        val downgrade = plan(versionCode = 1, replacesInstalled = true, installedVersionCode = 9, canRequestInstall = false)
        assertTrue(ApkInstaller.check(downgrade, alreadyConfirmed = true) != null)
    }

    @Test
    fun `begin reports waiting, never success`() {
        val started = AppTestInstall.begin(plan())
        assertTrue(started is AppTestInstall.AwaitingConfirmation)
        val message = (started as AppTestInstall.AwaitingConfirmation).message
        assertTrue(message.contains("only when you tap Install"))
    }

    @Test
    fun `begin refuses a plan that cannot go ahead`() {
        assertTrue(AppTestInstall.begin(plan(canRequestInstall = false)) is AppTestInstall.Blocked)
    }

    @Test
    fun `a cancelled install is not an install`() {
        // The package is still on the phone at the version it had before.
        val p = plan(versionCode = 13, replacesInstalled = true, installedVersionCode = 12)
        assertNull(AppTestInstall.verify(p, currentVersionCode = 12))
    }

    @Test
    fun `a confirmed install is reported with the version the phone now has`() {
        val p = plan(versionCode = 13, replacesInstalled = true, installedVersionCode = 12)
        val done = AppTestInstall.verify(p, currentVersionCode = 13)
        assertTrue(done is AppTestInstall.Installed)
        assertEquals(13L, (done as AppTestInstall.Installed).installedVersionCode)
    }

    @Test
    fun `a package that never appeared is not an install`() {
        assertNull(AppTestInstall.verify(plan(), currentVersionCode = null))
    }

    @Test
    fun `an update whose version cannot be read is not claimed`() {
        val p = plan(versionCode = null, replacesInstalled = true, installedVersionCode = 9)
        assertNull(AppTestInstall.verify(p, currentVersionCode = 10))
    }

    @Test
    fun `a fresh install is confirmed by presence`() {
        val done = AppTestInstall.verify(plan(replacesInstalled = false), currentVersionCode = 12)
        assertTrue(done is AppTestInstall.Installed)
    }
}
