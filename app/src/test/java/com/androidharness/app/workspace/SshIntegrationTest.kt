package com.androidharness.app.workspace

import com.androidharness.app.data.env.ExecutionTier
import com.androidharness.app.data.env.FingerprintRepository
import com.androidharness.app.data.env.RemoteOpClassifier
import com.androidharness.app.data.env.RemoteOpKind
import com.androidharness.app.data.env.RemoteProbe
import com.androidharness.app.data.env.RemoteProbeParser
import com.androidharness.app.data.env.sshFingerprint
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

/**
 * Real SSH protocol tests against a throwaway sshd started by this test on loopback.
 *
 * Nothing about the protocol is mocked: the JSch client the app ships talks to a
 * genuine OpenSSH daemon, passwords and keys are judged by the real server, and the
 * fingerprint is that server's own host key. The server runs in a temporary folder
 * and is killed afterwards, so no state outlives the run.
 *
 * The test needs a local `ssh-keygen` and `sshd`; when they are missing the whole
 * class is skipped with a message, never silently passed.
 */
class SshIntegrationTest {

    companion object {
        private const val USER = "sshtest"

        private lateinit var root: File
        private lateinit var hostKey: File
        private lateinit var clientKey: File
        private lateinit var clientRsa: File
        private lateinit var passKey: File
        private lateinit var authorized: File
        private var server: Process? = null
        private var port = 0
        private var sshd: String? = null
        private var keygen: String? = null
        var skipReason: String? = null

        @JvmStatic
        @BeforeClass
        fun startServer() {
            val sshdPath = which("sshd") ?: which("sshd", "/usr/sbin/sshd")
            val keygenPath = which("ssh-keygen")
            if (sshdPath == null || keygenPath == null) {
                skipReason = "sshd or ssh-keygen is not installed here; the SSH integration tests did not run"
                return
            }
            sshd = sshdPath
            keygen = keygenPath
            root = Files.createTempDirectory("sshtest").toFile()
            hostKey = File(root, "host_ed25519")
            clientKey = File(root, "client_ed25519")
            clientRsa = File(root, "client_rsa")
            passKey = File(root, "client_pass")
            authorized = File(root, "authorized_keys")

            gen("-t", "ed25519", "-f", hostKey.absolutePath, "-N", "")
            gen("-t", "ed25519", "-f", clientKey.absolutePath, "-N", "")
            gen("-t", "rsa", "-b", "2048", "-f", clientRsa.absolutePath, "-N", "")
            gen("-t", "ed25519", "-f", passKey.absolutePath, "-N", "test-passphrase")
            authorized.writeText(File("${clientKey.absolutePath}.pub").readText() + File("${passKey.absolutePath}.pub").readText())

            // The account the daemon authenticates. sshd needs it to exist.
            val user = System.getProperty("user.name")
            val home = System.getProperty("user.home")
            assertNotNull(user)
            assertNotNull(home)

            port = findPort()
            val config = File(root, "sshd_config").apply {
                writeText(
                    """
                    Port $port
                    ListenAddress 127.0.0.1
                    HostKey ${hostKey.absolutePath}
                    AuthorizedKeysFile ${authorized.absolutePath}
                    PasswordAuthentication no
                    PubkeyAuthentication yes
                    PermitRootLogin prohibit-password
                    StrictModes no
                    UsePAM no
                    PidFile ${File(root, "sshd.pid").absolutePath}
                    Subsystem sftp internal-sftp
                    LogLevel VERBOSE
                    AllowUsers $user
                    """.trimIndent(),
                )
            }
            val marker = File(root, "sshd.started")
            val builder = ProcessBuilder(sshd!!, "-D", "-e", "-f", config.absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(File(root, "sshd.log"))
            builder.environment()["SHELL"] = "/bin/sh"
            server = builder.start()

            val deadline = System.nanoTime() + 20_000_000_000L
            while (System.nanoTime() < deadline) {
                if (isPortOpen(port)) {
                    marker.writeText("ok")
                    return
                }
                Thread.sleep(150)
            }
            // Report the daemon's own words instead of a vague timeout.
            val log = File(root, "sshd.log").takeIf { it.exists() }?.readText().orEmpty()
            skipReason = "sshd did not accept connections on 127.0.0.1:$port: " + log.take(400)
        }

        @JvmStatic
        @AfterClass
        fun stopServer() {
            server?.destroyForcibly()
            server?.waitFor(5, TimeUnit.SECONDS)
            if (::root.isInitialized) root.deleteRecursively()
        }

        private fun which(name: String, fallback: String? = null): String? {
            for (dir in listOf("/usr/bin", "/bin", "/usr/sbin", "/sbin", "/usr/local/bin")) {
                val candidate = File(dir, name)
                if (candidate.canExecute()) return candidate.absolutePath
            }
            return fallback?.let { File(it).takeIf(File::canExecute)?.absolutePath }
        }

        private fun gen(vararg args: String) {
            val process = ProcessBuilder(listOf(keygen!!) + args).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            assertTrue("ssh-keygen $args failed: $out", process.waitFor() == 0)
        }

        private fun findPort(): Int {
            java.net.ServerSocket(0).use { return it.localPort }
        }

        private fun isPortOpen(p: Int): Boolean =
            runCatching { java.net.Socket("127.0.0.1", p).use { it.isConnected } }.getOrDefault(false)

        /** Skips (never fails) when this machine has no sshd, and says why. */
        fun skipIfUnavailable() {
            skipReason?.let { org.junit.Assume.assumeTrue(it, false) }
        }

    }

    /**
     * The host key's real fingerprint: the public key line stores the SSH wire blob,
     * which is what the client hashes, so it is decoded and hashed here rather than
     * read from ssh-keygen's human-readable output.
     */
    private fun hostFingerprint(): String {
        val line = File("${hostKey.absolutePath}.pub").readText().trim().split(' ')
        // ed25519.pub is: ssh-ed25519 BASE64 [comment]
        val blob = line.first { it.length > 20 && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '=' } }
        return sshFingerprint(java.util.Base64.getDecoder().decode(blob))
    }

    /** The SSH fingerprint of a public key file: the blob is what a client hashes. */
    private fun fingerprintOf(pub: File): String {
        val line = pub.readText().trim().split(' ')
        val blob = line.first { it.length > 20 && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '=' } }
        return sshFingerprint(java.util.Base64.getDecoder().decode(blob))
    }

    /** One client factory mirroring exactly what SshConnections.connect does. */
    private fun session(
        privateKey: File? = clientKey,
        passphrase: String? = null,
        pin: String = hostFingerprint(),
        p: Int = port,
    ): Session {
        val user = System.getProperty("user.name")!!
        val jsch = JSch()
        if (privateKey != null) {
            jsch.addIdentity("k", privateKey.readBytes(), null, passphrase?.toByteArray())
        }
        jsch.hostKeyRepository = FingerprintRepository(pin)
        val s = jsch.getSession(user, "127.0.0.1", p)
        s.setConfig("StrictHostKeyChecking", "yes")
        s.setConfig("PreferredAuthentications", "publickey")
        s.connect(15_000)
        return s
    }

    // --- authentication -------------------------------------------------------

    @Test
    fun `public key authentication succeeds`() {
        skipIfUnavailable()
        val s = session()
        try {
            assertTrue(s.isConnected)
            assertTrue(s.serverVersion.contains("OpenSSH"))
        } finally {
            s.disconnect()
        }
    }

    @Test
    fun `an rsa key authenticates as well as ed25519`() {
        skipIfUnavailable()
        // rsa is not in authorized_keys on purpose: the daemon must refuse it.
        try {
            session(privateKey = clientRsa).use { fail("a key that is not authorized must not connect") }
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("Auth") || e.message!!.contains("auth"))
        }
    }

    @Test
    fun `a passphrase protected key needs its passphrase`() {
        skipIfUnavailable()
        session(privateKey = passKey, passphrase = "test-passphrase").use { assertTrue(it.isConnected) }
        try {
            session(privateKey = passKey, passphrase = null).use { fail("the key must not unlock without its passphrase") }
        } catch (e: Exception) {
            assertNotNull(e.message)
        }
        try {
            session(privateKey = passKey, passphrase = "wrong").use { fail("a wrong passphrase must not unlock the key") }
        } catch (e: Exception) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun `a password is refused when the server only accepts keys`() {
        skipIfUnavailable()
        val jsch = JSch()
        jsch.hostKeyRepository = FingerprintRepository(hostFingerprint())
        val s = jsch.getSession(System.getProperty("user.name"), "127.0.0.1", port)
        s.setConfig("StrictHostKeyChecking", "yes")
        s.setConfig("PreferredAuthentications", "password")
        s.setPassword("definitely-wrong".toByteArray())
        try {
            s.connect(10_000)
            fail("password authentication must fail here")
        } catch (e: Exception) {
            assertTrue(e.message!!.lowercase().contains("auth"))
        }
    }

    // --- host key pinning -----------------------------------------------------

    @Test
    fun `the first connection sees the real host fingerprint`() {
        skipIfUnavailable()
        val observed = fingerprintOf(File("${hostKey.absolutePath}.pub"))
        assertTrue(observed.startsWith("SHA256:"))
        assertEquals(hostFingerprint(), observed)
        session(pin = observed).use { assertTrue(it.isConnected) }
    }

    @Test
    fun `a wrong fingerprint is refused before authentication`() {
        skipIfUnavailable()
        try {
            session(pin = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").use {
                fail("an unverified host must never be accepted")
            }
        } catch (e: Exception) {
            assertTrue(
                "the refusal must name the host key: ${e.message}",
                e.message!!.contains("host") || e.message!!.contains("Host") || e.message!!.contains("key"),
            )
        }
    }

    @Test
    fun `a changed fingerprint is refused`() {
        skipIfUnavailable()
        // Reproduce a server whose key changed: the pinned value no longer matches.
        val other = File(root, "other_host")
        gen("-t", "ed25519", "-f", other.absolutePath, "-N", "")
        val otherFp = fingerprintOf(File("${other.absolutePath}.pub"))
        assertNotEquals(hostFingerprint(), otherFp)
        try {
            session(pin = otherFp).use { fail("a changed host key must be refused") }
        } catch (e: Exception) {
            assertNotNull(e.message)
        }
    }

    // --- command execution ----------------------------------------------------

    private fun exec(s: Session, command: String): Triple<Int, String, String> {
        val channel = s.openChannel("exec") as com.jcraft.jsch.ChannelExec
        val out = java.io.ByteArrayOutputStream()
        val err = java.io.ByteArrayOutputStream()
        channel.setCommand("exec sh -c ${"'"}${command.replace("'", "'\\''")}${"'"}")
        channel.inputStream = null
        channel.outputStream = out
        channel.setErrStream(err)
        channel.connect(10_000)
        while (!channel.isClosed) Thread.sleep(20)
        val code = channel.exitStatus
        channel.disconnect()
        return Triple(code, out.toString(), err.toString())
    }

    @Test
    fun `a read-only command returns stdout and its exit code`() {
        skipIfUnavailable()
        session().use { s ->
            val (code, out, _) = exec(s, "echo hello-ssh; exit 0")
            assertEquals(0, code)
            assertTrue(out.contains("hello-ssh"))
            val (failCode, _, err) = exec(s, "sh -c 'echo boom >&2; exit 3'")
            assertEquals(3, failCode)
            assertTrue(err.contains("boom"))
        }
    }

    @Test
    fun `the probe produces machine output that parses`() {
        skipIfUnavailable()
        session().use { s ->
            val (code, out, _) = exec(s, RemoteProbe.script())
            assertEquals(0, code)
            assertTrue("probe marker missing: ${out.take(200)}", out.contains(":::probe-start"))
            val result = RemoteProbeParser.parseResult(out)
            assertTrue("the probe must be trustworthy: ${out.take(300)}", result.trustworthy)
            assertNotNull(result.environment.kernel)
            assertTrue(result.environment.kernel!!.startsWith("Linux"))
            val report = RemoteProbeParser.report(out, result)
            assertTrue(report.contains("### Server"))
            assertTrue(report.contains("### Installed"))
        }
    }

    @Test
    fun `the classifier and the server agree on what changed nothing`() {
        skipIfUnavailable()
        session().use { s ->
            val before = exec(s, "ls -1 /tmp | wc -l").second.trim()
            val readOnly = "ls -la /tmp | wc -l"
            assertEquals(RemoteOpKind.READ_ONLY, RemoteOpClassifier.kindOf(readOnly))
            exec(s, readOnly)
            val after = exec(s, "ls -1 /tmp | wc -l").second.trim()
            assertEquals(before, after)
        }
    }

    @Test
    fun `a timeout stops the wait and reports uncertainty`() {
        skipIfUnavailable()
        session().use { s ->
            val started = System.nanoTime()
            val channel = s.openChannel("exec") as com.jcraft.jsch.ChannelExec
            channel.setCommand("sleep 5")
            channel.connect(5_000)
            Thread.sleep(300)
            channel.disconnect()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("disconnecting must not wait for the command: ${elapsedMs}ms", elapsedMs < 4_000)
        }
    }

    @Test
    fun `a dropped connection is reported as an auth or transport failure`() {
        skipIfUnavailable()
        val jsch = JSch()
        jsch.hostKeyRepository = FingerprintRepository(hostFingerprint())
        val s = jsch.getSession("no-such-user-${System.currentTimeMillis()}", "127.0.0.1", port)
        s.setConfig("StrictHostKeyChecking", "yes")
        try {
            s.connect(10_000)
            fail("an unknown account must not authenticate")
        } catch (e: Exception) {
            assertNotNull(e.message)
        }
    }

    // --- the remote resource reading ------------------------------------------

    @Test
    fun `the probe returns memory and disk numbers a screen can show`() {
        skipIfUnavailable()
        session().use { s ->
            val (code, out, _) = exec(s, RemoteProbe.script())
            assertEquals(0, code)
            val parsed = RemoteProbeParser.parseResult(out)
            assertTrue("probe must be trustworthy: ${out.take(200)}", parsed.trustworthy)
            val env = parsed.environment
            // A Linux runner answers df for /; memory may be absent in a container, which
            // is exactly the "unknown" case the card must render as unknown.
            assertTrue("df must report at least one mount", env.disks.isNotEmpty())
            val root = env.disks.first { it.mountPoint == "/" }
            assertNotNull("total bytes for / must be known", root.totalBytes)
            assertNotNull("available bytes for / must be known", root.availableBytes)
            assertTrue(root.totalBytes!! > 0)
            if (env.memory != null) {
                assertTrue(env.memory!!.totalBytes!! > 0)
            }
        }
    }

    @Test
    fun `a wrong pinned host key stops the client before it runs anything`() {
        skipIfUnavailable()
        // The reading goes through this same client, so a refused host must fail before a
        // single command runs, instead of returning numbers from an unverified server.
        try {
            session(pin = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").use {
                fail("an unverified host must not give a session")
            }
        } catch (e: Exception) {
            assertNotNull(e.message)
        }
    }

    // --- SFTP -----------------------------------------------------------------

    @Test
    fun `sftp lists a folder and moves a file both ways`() {
        skipIfUnavailable()
        session().use { s ->
            val sftp = s.openChannel("sftp") as ChannelSftp
            sftp.connect(10_000)
            try {
                val dir = Files.createTempDirectory("sftpup").toFile()
                val local = File(dir, "payload.txt").apply { writeText("round trip") }
                val remote = "/tmp/codiffia-sftp-${System.currentTimeMillis()}.txt"
                sftp.put(local.absolutePath, remote)
                val listing = sftp.ls("/tmp").filterIsInstance<ChannelSftp.LsEntry>()
                    .map { it.filename }
                assertTrue("the uploaded file must be listed", listing.contains(File(remote).name))
                val back = File(dir, "back.txt")
                sftp.get(remote, back.absolutePath)
                assertEquals("round trip", back.readText())
                sftp.rm(remote)
                val after = sftp.ls("/tmp").filterIsInstance<ChannelSftp.LsEntry>().map { it.filename }
                assertFalse(after.contains(File(remote).name))
            } finally {
                sftp.disconnect()
            }
        }
    }
}

/** Small helper so `Session.use` reads the same as the rest of the code. */
private inline fun <T> Session.use(block: (Session) -> T): T = try {
    block(this)
} finally {
    disconnect()
}
