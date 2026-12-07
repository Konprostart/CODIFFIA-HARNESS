package com.androidharness.app.data.storage

import com.androidharness.app.data.env.RemoteDiskUsage
import com.androidharness.app.data.env.RemoteMemoryReading
import com.androidharness.app.data.env.RemoteProbe
import com.androidharness.app.data.env.RemoteProbeParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parsing and display rules for a remote server's memory and disk.
 *
 * Everything here runs without a server: the numbers a person reads must not depend on
 * which machine answered, and "did not say" must never look like zero.
 */
class RemoteHealthTest {

    private val kib = 1024L
    private val mib = 1024L * kib
    private val gib = 1024L * mib

    // --- disk parsing ---------------------------------------------------------

    @Test
    fun `df -P -k lines become exact byte counts`() {
        val disks = RemoteProbeParser.readDisks(
            listOf(
                "DISK / 81756216 50331648",
                "DISK /home 1024000 512000",
                "DISK /tmp 8192000 4096000",
            ),
        )
        assertEquals(3, disks.size)
        assertEquals("/", disks[0].mountPoint)
        assertEquals(81756216 * kib, disks[0].totalBytes)
        assertEquals(50331648 * kib, disks[0].availableBytes)
        assertEquals((81756216L - 50331648L) * kib, disks[0].usedBytes)
    }

    @Test
    fun `a partial or nonsense disk line is dropped, never zero filled`() {
        val disks = RemoteProbeParser.readDisks(
            listOf(
                "DISK / 81756216",
                "DISK /home notanumber 512000",
                "DISK /tmp 100",
                "DISK /var 1000 500",
            ),
        )
        assertEquals(1, disks.size)
        assertEquals("/var", disks.single().mountPoint)
    }

    @Test
    fun `the same mount point twice is reported once`() {
        val disks = RemoteProbeParser.readDisks(listOf("DISK / 100 50", "DISK / 200 100"))
        assertEquals(1, disks.size)
        assertEquals(100 * kib, disks.single().totalBytes)
    }

    @Test
    fun `disk percentages are computed only when both numbers exist`() {
        assertEquals(50, RemoteDiskUsage("/", 200 * kib, 100 * kib).usedPercent)
        assertNull(RemoteDiskUsage("/", null, 100 * kib).usedPercent)
        assertNull(RemoteDiskUsage("/", 0, 0).usedPercent)
        assertNull(RemoteDiskUsage("/", 100 * kib, null).usedPercent)
    }

    // --- memory parsing -------------------------------------------------------

    @Test
    fun `free -k output becomes an exact memory reading`() {
        val memory = RemoteProbeParser.readMemory(listOf("MEM 4022940 1234567 2788373"))
        assertNotNull(memory)
        assertEquals(4022940 * kib, memory!!.totalBytes)
        assertEquals(2788373 * kib, memory.availableBytes)
        assertTrue(memory.usedBytes!! > 0)
    }

    @Test
    fun `a memory line without the available number is treated as missing`() {
        assertNull(RemoteProbeParser.readMemory(listOf("MEM 4022940 1234567")))
        assertNull(RemoteProbeParser.readMemory(listOf("MEM 0 0 0")))
        assertNull(RemoteProbeParser.readMemory(emptyList()))
        assertNull(RemoteProbeParser.readMemory(listOf("Mem: 3929 1200 700")))
    }

    // --- the whole probe carries them ----------------------------------------

    private val rawWithNumbers = """
        :::probe-start
        :::system
        Linux 6.5.0-14-generic x86_64
        OS=Ubuntu 24.04
        1000
        SYSTEMD=1
        INIT=systemd
        :::resources
        4
        MEM 4022940 1234567 2788373
        DISK / 81756216 50331648
        :::end
    """.trimIndent()

    @Test
    fun `a probe answer carries memory and disks into the environment`() {
        val result = RemoteProbeParser.parseResult(rawWithNumbers)
        assertTrue(result.trustworthy)
        assertNotNull(result.environment.memory)
        assertEquals(1, result.environment.disks.size)
        assertEquals("/", result.environment.disks.single().mountPoint)
    }

    @Test
    fun `a probe without numbers leaves them empty rather than inventing them`() {
        val raw = ":::probe-start\n:::system\nLinux 6 x86_64\n0\n:::resources\n4\n:::end"
        val env = RemoteProbeParser.parseResult(raw).environment
        assertNull(env.memory)
        assertTrue(env.disks.isEmpty())
    }

    @Test
    fun `the text report prints unknown instead of zero`() {
        val raw = ":::probe-start\n:::system\nLinux 6 x86_64\n0\n:::resources\n4\n:::end"
        val report = RemoteProbeParser.report(raw)
        assertFalse(report.contains("Disk /: 0 B"))
        assertFalse(report.contains("Memory: 0 B"))
    }

    // --- the probe stays read-only -------------------------------------------

    @Test
    fun `the new probe commands only read`() {
        val resources = RemoteProbe.sections.first { it.key == "resources" }.commands
        assertTrue(resources.any { it.contains("free -k") })
        assertTrue(resources.any { it.contains("df -P -k") })
        for (command in resources) {
            assertFalse(command, command.contains("sudo"))
            assertFalse(command, command.contains("rm "))
            assertFalse(command, command.contains("mv "))
            assertFalse(command, command.contains("> /"))
        }
    }

    // --- staleness and labelling ---------------------------------------------

    private fun remote(readAt: Long, failure: String? = null) = RemoteDeviceHealth(
        serverLabel = "ana@server",
        connectionId = "c1",
        projectPath = "/srv/app",
        readAt = readAt,
        memory = if (failure == null) RemoteMemoryReading(8 * gib, 2 * gib) else null,
        disks = if (failure == null) listOf(RemoteDiskUsage("/", 100 * gib, 40 * gib)) else emptyList(),
        failure = failure,
    )

    @Test
    fun `a reading older than five minutes is stale`() {
        val now = 1_700_000_000_000L
        assertFalse(RemoteHealth.isStale(remote(now - 60_000), now))
        assertTrue(RemoteHealth.isStale(remote(now - 6 * 60_000), now))
    }

    @Test
    fun `a failure never carries numbers`() {
        val failed = remote(1_700_000_000_000L, failure = "The connection failed.")
        assertFalse(failed.ok)
        assertNull(failed.memory)
        assertTrue(failed.disks.isEmpty())
    }

    @Test
    fun `the project disk is the mount that holds the project`() {
        val health = remote(0).copy(
            disks = listOf(
                RemoteDiskUsage("/", 100 * gib, 40 * gib),
                RemoteDiskUsage("/srv", 500 * gib, 10 * gib),
            ),
        )
        assertEquals("/srv", health.projectDisk!!.mountPoint)
    }

    @Test
    fun `without a matching mount the first disk is shown`() {
        val health = remote(0).copy(disks = listOf(RemoteDiskUsage("/data", 10 * gib, 2 * gib)))
        assertEquals("/data", health.projectDisk!!.mountPoint)
    }

    @Test
    fun `a server with no numbers reports empty disks, not a fake one`() {
        val health = remote(0).copy(memory = null, disks = emptyList())
        assertNull(health.projectDisk)
        assertNull(health.memory)
    }

    @Test
    fun `the label is user at host, with a port only when it is not the default`() {
        assertEquals("ana@server", RemoteHealth.label("ana", "server", 22))
        assertEquals("ana@server:2222", RemoteHealth.label("ana", "server", 2222))
        assertEquals("server", RemoteHealth.label(null, "server", 22))
        assertEquals("server", RemoteHealth.label(" ", "server", 0))
    }
}
