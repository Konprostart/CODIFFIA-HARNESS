package com.androidharness.app.data.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The read-only probe, the classifier and the report, without a server. */
class RemoteServerTest {

    // --- classification -------------------------------------------------------

    @Test
    fun `read-only commands are recognized`() {
        for (cmd in listOf(
            "uname -a", "cat /etc/os-release", "ls -la /var/www", "df -h", "free -m", "ps aux",
            "systemctl status nginx", "docker ps", "docker logs app --tail 50", "ss -ltn",
            "tail -n 100 /var/log/nginx/error.log", "grep -r TODO src", "git log --oneline -5",
            "id", "whoami", "nproc", "uptime",
        )) {
            assertTrue(cmd, RemoteOpClassifier.isReadOnly(cmd))
            assertEquals(cmd, RemoteOpKind.READ_ONLY, RemoteOpClassifier.kindOf(cmd))
        }
    }

    @Test
    fun `anything that can write or escalate is not read-only`() {
        for (cmd in listOf(
            "apt-get install -y nginx", "npm install", "echo x > /etc/hosts", "mkdir /srv/app",
            "sudo systemctl restart nginx", "rm -rf /var/www/old", "curl -o file https://x",
            "cat log | tee out.txt", "docker run -d nginx", "systemctl restart nginx",
            "chmod 600 key", "git checkout main", "unknown-tool --do-something",
        )) {
            assertFalse(cmd, RemoteOpClassifier.isReadOnly(cmd))
            assertTrue(cmd, RemoteOpClassifier.kindOf(cmd) != RemoteOpKind.READ_ONLY)
        }
    }

    @Test
    fun `destructive commands get their own kind`() {
        for (cmd in listOf(
            "rm -rf /", "reboot", "ufw disable", "iptables -F", "dd if=/dev/zero of=/dev/sda",
            "docker system prune -a", "userdel ana", "chown -R root:root /",
        )) {
            assertEquals(cmd, RemoteOpKind.DESTRUCTIVE, RemoteOpClassifier.kindOf(cmd))
        }
    }

    @Test
    fun `the unknown default is change, never read-only`() {
        assertEquals(RemoteOpKind.CHANGE, RemoteOpClassifier.kindOf("some-unseen-binary --flag"))
        assertEquals(RemoteOpKind.CHANGE, RemoteOpClassifier.kindOf(""))
    }

    // --- plan and approval ----------------------------------------------------

    private fun step(cmd: String, root: Boolean = false) =
        RemoteStep(cmd, RemoteOpClassifier.kindOf(cmd), "do ${cmd.take(20)}", listOf("/srv/app"), "risk", "check", root)

    @Test
    fun `a read-only plan needs no approval and a changing one does`() {
        val readOnly = RemotePlan("Look", "ssh://a", "/srv/app", listOf(step("ls -la"), step("cat /etc/os-release")))
        assertFalse(readOnly.needsApproval)
        assertFalse(readOnly.hasDestructive)
        val change = RemotePlan("Install", "ssh://a", "/srv/app", listOf(step("apt-get install -y nginx")))
        assertTrue(change.needsApproval)
    }

    @Test
    fun `the approval text shows what why commands targets risk and proof`() {
        val plan = RemotePlan("Install nginx", "ssh://server-1", "/srv/app", listOf(step("apt-get install -y nginx", root = true)))
        val text = plan.approvalText()
        assertTrue(text.contains("Install nginx"))
        assertTrue(text.contains("Server: ssh://server-1 · project: /srv/app"))
        assertTrue(text.contains("apt-get install -y nginx"))
        assertTrue(text.contains("(sudo)"))
        assertTrue(text.contains("touches: /srv/app"))
        assertTrue(text.contains("risk:"))
        assertTrue(text.contains("checked by:"))
    }

    @Test
    fun `a destructive plan says so on the card`() {
        val plan = RemotePlan("Clean", "ssh://a", "/srv/app", listOf(step("ufw disable")))
        assertTrue(plan.hasDestructive)
        assertTrue(plan.approvalText().contains("can delete data or cut off access"))
    }

    // --- probe script ---------------------------------------------------------

    @Test
    fun `every probe command is read-only`() {
        for (section in RemoteProbe.sections) {
            for (command in section.commands) {
                assertFalse("${section.key}: $command", command.contains(">>"))
                assertFalse("${section.key}: $command", command.contains("sudo -S"))
                assertFalse("${section.key}: $command", command.startsWith("rm "))
                assertFalse("${section.key}: $command", command.startsWith("install "))
                assertFalse("${section.key}: $command", command.contains("apt-get install"))
            }
        }
    }

    @Test
    fun `the probe script is marked and ends with a zero exit`() {
        val script = RemoteProbe.script()
        assertTrue(script.startsWith("set +e"))
        assertTrue(script.contains(":::probe-start"))
        assertTrue(script.contains(":::system"))
        assertTrue(script.contains(":::network"))
        assertTrue(script.trimEnd().endsWith("exit 0"))
    }

    // --- parsing and the report ----------------------------------------------

    private val ubuntuRaw = """
        :::probe-start
        :::system
        Linux 6.5.0-14-generic x86_64
        OS=Ubuntu 24.04
        1000
        SUDO_NEEDS_PASSWORD
        SYSTEMD=1
        INIT=systemd
        :::resources
        4
        Mem: 3929 1200 700
        DISK / 78G 48G 39%
        :::packageManagers
        PKG=apt-get
        PKG=apt
        :::tools
        TOOL=git git version 2.43.0
        TOOL=node v20.11.0
        TOOL=npm 10.2.4
        TOOL=python3 Python 3.12.3
        TOOL=nginx nginx version: nginx/1.24.0
        TOOL=docker Docker version 25.0.3, build 4debf41
        :::compose
        COMPOSE=Docker Compose version v2.24.0
        :::services
        SVC=nginx.service
        SVC=ssh.service
        PROC=nginx
        :::network
        LISTEN=0.0.0.0:22
        LISTEN=0.0.0.0:80
        UFW=Status: active
        :::docker
        DOCKER=web nginx:latest Up 2 hours
        :::home
        HOME=/home/ana
        HOMEITEM=app
        :::uptime
        UPTIME=up 3 days
        :::end
    """.trimIndent()

    @Test
    fun `a linux server is parsed into the environment`() {
        val result = RemoteProbeParser.parseResult(ubuntuRaw)
        assertTrue(result.trustworthy)
        val env = result.environment
        assertEquals("Ubuntu 24.04", env.osName)
        assertEquals("x86_64", env.arch)
        assertTrue(env.systemd)
        assertFalse(env.android)
        assertFalse(env.sudo)
        assertEquals(listOf("apt-get", "apt"), env.packageManagers)
        assertEquals("apt-get", env.packageManager())
        assertEquals("v20.11.0", env.runtimes["node"])
        assertTrue(env.docker!!.contains("25.0.3"))
        assertTrue(env.dockerCompose!!.contains("2.24.0"))
        assertEquals(listOf("nginx"), env.webServers)
        assertFalse(env.root)
    }

    @Test
    fun `the report fills the five buckets`() {
        val report = RemoteProbeParser.report(ubuntuRaw)
        assertTrue(report.contains("### Server"))
        assertTrue(report.contains("### Installed"))
        assertTrue(report.contains("node: v20.11.0"))
        assertTrue(report.contains("### Active"))
        assertTrue(report.contains("nginx.service"))
        assertTrue(report.contains("LISTEN") || report.contains("0.0.0.0:80"))
        assertTrue(report.contains("containers"))
        assertTrue(report.contains("### Not supported here") || report.contains("### Cannot check"))
    }

    @Test
    fun `an android termux server is not told to use systemd`() {
        val raw = """
            :::probe-start
            :::system
            Linux 5.10.0 aarch64
            10123
            ANDROID=1
            ANDROID_VERSION=14
            TERMUX_LIKE=/data/data/com.termux/files/usr
            SUDO_NONE
            :::packageManagers
            PKG=pkg
            :::tools
            TOOL=git git version 2.43.0
            TOOL=node v20.0.0
            :::end
        """.trimIndent()
        val result = RemoteProbeParser.parseResult(raw)
        assertTrue(result.trustworthy)
        val env = result.environment
        assertTrue(env.termux)
        assertTrue(env.android)
        assertFalse(env.systemd)
        assertEquals("aarch64", env.arch)
        assertEquals("pkg", env.packageManager())
        assertTrue(env.osName!!.contains("Android"))
        assertTrue(env.capability("systemd") is RemoteCapability.NotSupported)
        assertTrue(env.capability("x86_64-binary") is RemoteCapability.NotSupported)
    }

    @Test
    fun `a container without systemd is reported as such, not as missing`() {
        val raw = ":::probe-start\n:::system\nLinux 6.1.0 x86_64\n0\nSYSTEMD=1\n:::packageManagers\nPKG=apk\n:::end"
        val result = RemoteProbeParser.parseResult(raw)
        val env = result.environment
        // SYSTEMD=1 without INIT=systemd means the binary exists but is not running as init.
        assertFalse(env.systemd)
        assertTrue(env.root)
        assertTrue(env.capability("systemd") is RemoteCapability.NotSupported)
        assertTrue(RemoteProbeParser.report(raw, result).contains("no systemd"))
    }

    @Test
    fun `output that is not machine output is never turned into facts`() {
        // A login banner or an environment marker echo is not a server profile.
        for (raw in listOf(
            "",
            "Welcome to Ubuntu 22.04 LTS\nLast login: Mon",
            ":::system\n:::end",
            "ANDROID=1\nANDROID_VERSION=13\nTERMUX_LIKE=/x",
        )) {
            val result = RemoteProbeParser.parseResult(raw)
            assertFalse(raw, result.trustworthy)
            assertEquals(null, result.environment.osName)
            assertTrue(result.environment.runtimes.isEmpty())
            val report = RemoteProbeParser.report(raw, result)
            assertTrue(report.contains("did not return machine output"))
        }
    }

    @Test
    fun `a missing docker suggests how to install it here`() {
        val withoutDocker = ubuntuRaw.replace("TOOL=docker Docker version 25.0.3, build 4debf41\n", "")
        val env = RemoteProbeParser.parseResult(withoutDocker).environment
        val docker = env.capability("docker")
        assertTrue(docker is RemoteCapability.NotInstalled)
        assertTrue((docker as RemoteCapability.NotInstalled).hint.contains("apt-get"))
    }

    @Test
    fun `the process manager follows what the server really has`() {
        assertEquals("systemd", RemoteProbeParser.parseResult(ubuntuRaw).environment.processManager())
        val termux = RemoteProbeParser.parseResult(
            ":::probe-start\n:::system\nLinux 5 aarch64\n10123\nANDROID=1\nTERMUX_LIKE=/x\n:::end",
        ).environment
        assertEquals("termux-run", termux.processManager())
        val bare = RemoteProbeParser.parseResult(":::probe-start\n:::system\nLinux 6 x86_64\n0\n:::end").environment
        assertEquals("background", bare.processManager())
    }
}
