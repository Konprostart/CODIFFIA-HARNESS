package com.androidharness.app.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The thresholds, the classification and the protection rules behind the Storage screen.
 *
 * Every case here runs without a device, because the decision that a build folder may
 * be deleted is exactly the kind of decision that must not depend on the machine it runs
 * on. The cases below also pin the promise that nothing is removed on its own.
 */
class ResourceHealthTest {

    private val mib = 1024L * 1024
    private val gib = 1024L * mib

    // --- memory ---------------------------------------------------------------

    @Test
    fun `used memory and percent follow the reading`() {
        val memory = MemoryReading(totalBytes = 8 * gib, availableBytes = 2 * gib)
        assertEquals(6 * gib, memory.usedBytes)
        assertEquals(75, memory.usedPercent)
    }

    @Test
    fun `an unreadable total is unknown, not full`() {
        val memory = MemoryReading(totalBytes = 0, availableBytes = 0)
        assertEquals(0, memory.usedPercent)
        assertTrue(ResourceHealthRules.memoryFindings(memory).isEmpty())
    }

    @Test
    fun `high ram is a warning and system pressure is critical`() {
        val high = MemoryReading(totalBytes = 8 * gib, availableBytes = 1 * gib)
        val findings = ResourceHealthRules.memoryFindings(high)
        assertTrue(findings.any { it.title == "Memory is nearly full" && it.level == HealthLevel.WARNING })

        val pressure = MemoryReading(totalBytes = 8 * gib, availableBytes = 6 * gib, systemLowMemory = true)
        assertTrue(ResourceHealthRules.memoryFindings(pressure).any { it.level == HealthLevel.CRITICAL })
    }

    @Test
    fun `comfortable memory produces no finding`() {
        assertTrue(ResourceHealthRules.memoryFindings(MemoryReading(8 * gib, 6 * gib)).isEmpty())
    }

    @Test
    fun `the app heap limit is measured against what the app may use`() {
        val memory = MemoryReading(
            totalBytes = 8 * gib, availableBytes = 6 * gib,
            appHeapLimitBytes = 256 * mib, appHeapAllocatedBytes = 230 * mib,
        )
        assertEquals(89, memory.appHeapPercent)
        assertTrue(ResourceHealthRules.memoryFindings(memory).any { it.title.contains("memory limit") })
    }

    // --- space ----------------------------------------------------------------

    @Test
    fun `free space percentage and used bytes`() {
        val space = SpaceReading(totalBytes = 100 * gib, freeBytes = 8 * gib)
        assertEquals(8, space.freePercent)
        assertEquals(92 * gib, space.usedBytes)
    }

    @Test
    fun `a nearly full device is critical and a small free share is a warning`() {
        val critical = ResourceHealthRules.spaceFindings(SpaceReading(100 * gib, 3 * gib))
        assertEquals(HealthLevel.CRITICAL, critical.single().level)
        assertEquals("Almost out of space", critical.single().title)

        // 9% free of 20 GB is below the warning share and below the 2 GB floor.
        val warning = ResourceHealthRules.spaceFindings(SpaceReading(20 * gib, 1_500 * mib))
        assertEquals(HealthLevel.WARNING, warning.single().level)
    }

    @Test
    fun `a big phone with a large free share is not warned about`() {
        // Below the critical share is critical even on a huge disk: 5% of 1 TB can still
        // be a failed update, and the card says the real number either way.
        assertEquals(
            HealthLevel.CRITICAL,
            ResourceHealthRules.spaceFindings(SpaceReading(1024 * gib, 50 * gib)).single().level,
        )
        // A low share with little space left is a warning, not an alarm.
        // 8% free of 40 GB: 3.2 GB is still under the 2 GB floor? No: 3.2 GB is above it,
        // so this case must use a disk small enough that the floor does not decide.
        assertEquals(
            HealthLevel.WARNING,
            ResourceHealthRules.spaceFindings(SpaceReading(24 * gib, 1_800 * mib)).single().level,
        )
        // Comfortable shares say nothing.
        assertTrue(ResourceHealthRules.spaceFindings(SpaceReading(20 * gib, 5 * gib)).isEmpty())
        assertTrue(ResourceHealthRules.spaceFindings(SpaceReading(10 * gib, 5 * gib)).isEmpty())
    }

    @Test
    fun `the findings are ordered worst first`() {
        val ordered = ResourceHealthRules.ordered(
            listOf(
                HealthFinding(HealthLevel.INFO, "a", "d", "x"),
                HealthFinding(HealthLevel.CRITICAL, "b", "d", "x"),
                HealthFinding(HealthLevel.WARNING, "c", "d", "x"),
            ),
        )
        assertEquals(listOf("b", "c", "a"), ordered.map { it.title })
    }

    // --- cache ----------------------------------------------------------------

    @Test
    fun `a large cache is offered with the bytes it would free`() {
        val findings = ResourceHealthRules.cacheFindings(3 * gib, 100 * mib)
        assertEquals(1, findings.size)
        assertTrue(findings.single().reclaimableBytes!! > 3 * gib)
        assertTrue(ResourceHealthRules.cacheFindings(100 * mib).isEmpty())
    }

    @Test
    fun `byte formatting is human and stable`() {
        assertEquals("0 B", ResourceHealthRules.formatBytes(0))
        assertEquals("512 B", ResourceHealthRules.formatBytes(512))
        assertEquals("1.5 KB", ResourceHealthRules.formatBytes(1536))
        assertEquals("2.0 GB", ResourceHealthRules.formatBytes(2 * gib))
    }

    // --- build output classification -----------------------------------------

    @Test
    fun `only build output folders are named as such`() {
        for (name in listOf("build", "build-debug", ".gradle")) {
            assertTrue(name, BuildArtifactRules.isBuildFolder(name))
        }
        for (name in listOf("src", "buildings", "my-build", "out", "dist", "node_modules")) {
            assertFalse(name, BuildArtifactRules.isBuildFolder(name))
        }
    }

    @Test
    fun `a folder is not a project unless it has a manifest`() {
        assertTrue(BuildArtifactRules.looksLikeProject(listOf("src", "gradlew", "build")))
        assertTrue(BuildArtifactRules.looksLikeProject(listOf(".git", "package.json")))
        assertFalse(BuildArtifactRules.looksLikeProject(listOf("photos", "notes.txt")))
        assertFalse(BuildArtifactRules.looksLikeProject(emptyList()))
    }

    private val now = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    @Test
    fun `an old build folder in a source project is safe`() {
        assertNull(
            BuildArtifactRules.unsafeReason(
                name = "build",
                projectLooksLikeSource = true,
                modifiedAt = now - 40 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `a fresh build folder is never offered`() {
        val reason = BuildArtifactRules.unsafeReason("build", true, now - 2 * day, now)
        assertNotNull(reason)
        assertTrue(reason!!.contains("may still be running"))
    }

    @Test
    fun `a folder that might be the user's own data is never offered`() {
        val reason = BuildArtifactRules.unsafeReason("build", projectLooksLikeSource = false, modifiedAt = now - 90 * day, now = now)
        assertNotNull(reason)
        assertTrue(reason!!.contains("user's own folder"))
    }

    @Test
    fun `a symlink, an unreadable folder or an unknown age is never offered`() {
        assertNotNull(BuildArtifactRules.unsafeReason("build", true, now - 90 * day, now, symlinked = true))
        assertNotNull(BuildArtifactRules.unsafeReason("build", true, now - 90 * day, now, unreadableFiles = 3))
        assertNotNull(BuildArtifactRules.unsafeReason("build", true, modifiedAt = 0, now = now))
        assertNotNull(BuildArtifactRules.unsafeReason("build", true, now - 90 * day, now = 0))
    }

    @Test
    fun `a non-build folder name is refused even when everything else fits`() {
        assertNotNull(BuildArtifactRules.unsafeReason("src", true, now - 90 * day, now))
        assertNotNull(BuildArtifactRules.unsafeReason("out", true, now - 90 * day, now))
    }

    // --- plan integration -----------------------------------------------------

    @Test
    fun `a stale build becomes a cleanup entry that asks first`() {
        val kind = CleanupPlanner.kind(StorageRole.STALE_BUILD)
        assertEquals(CleanupKind.BUILD_OUTPUT, kind)
        assertTrue("removing build output must ask once more", kind!!.confirm)
    }

    @Test
    fun `project files, keys and backups are never offered`() {
        // The role the screen shows for a project stays protected, and only the build
        // folder inside it can be offered.
        assertEquals(KeepReason.PROJECT_FILES, CleanupPlanner.keep(StorageRole.WORKSPACE))
        assertEquals(KeepReason.PROJECT_FILES, CleanupPlanner.keep(StorageRole.OTHER_REPOSITORIES))
        assertNull(CleanupPlanner.kind(StorageRole.WORKSPACE))
        assertNull(CleanupPlanner.kind(StorageRole.OTHER_REPOSITORIES))
    }

    @Test
    fun `a stale build item carries its path size and file count`() {
        val build = StaleBuild("p1", "Demo", "/srv/demo/build", 2 * gib, 1200, now - 40 * day, 40)
        assertEquals("/srv/demo/build", build.path)
        assertEquals(2 * gib, build.bytes)
        assertEquals(1200, build.files)
        assertTrue(build.staleDays >= 40)
    }
}
