package anu.autotcpip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VersionTransitionFormatTest {

    @Test
    fun formatsFreshInstallVersions() {
        assertEquals(
            "v1.3.17",
            AdbPackageInstaller.formatVersionTransition(null, "1.3.17", 78L)
        )
        assertEquals(
            "build 78",
            AdbPackageInstaller.formatVersionTransition(null, null, 78L)
        )
        assertNull(
            AdbPackageInstaller.formatVersionTransition(null, null, null)
        )
    }

    @Test
    fun formatsVersionNameUpgradeTransition() {
        val prev = InstalledPackageSnapshot(versionName = "1.3.16", versionCode = 77L)
        assertEquals(
            "v1.3.16 \u2192 v1.3.17",
            AdbPackageInstaller.formatVersionTransition(prev, "1.3.17", 78L)
        )
    }

    @Test
    fun formatsSameVersionNameWithChangedVersionCode() {
        val prev = InstalledPackageSnapshot(versionName = "1.3.17", versionCode = 77L)
        assertEquals(
            "v1.3.17 (77 \u2192 78)",
            AdbPackageInstaller.formatVersionTransition(prev, "1.3.17", 78L)
        )
    }

    @Test
    fun formatsIdenticalReinstallAndBuildOnlyUpdates() {
        val prevSame = InstalledPackageSnapshot(versionName = "1.3.17", versionCode = 78L)
        assertEquals(
            "v1.3.17",
            AdbPackageInstaller.formatVersionTransition(prevSame, "1.3.17", 78L)
        )

        val prevNoName = InstalledPackageSnapshot(versionName = null, versionCode = 10L)
        assertEquals(
            "build 10 \u2192 11",
            AdbPackageInstaller.formatVersionTransition(prevNoName, null, 11L)
        )
    }

    @Test
    fun formatsByteSizesAccurately() {
        assertEquals("512 B", AdbPackageInstaller.formatBytes(512L))
        assertEquals("2.0 KB", AdbPackageInstaller.formatBytes(2048L))
        assertEquals("1.50 MB", AdbPackageInstaller.formatBytes(1572864L))
    }
}
