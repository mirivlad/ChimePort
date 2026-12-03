package top.mirv.chimeport

import org.junit.Assert.*
import org.junit.Test

class UpdatePolicyTest {
    @Test fun onlyAndroidReleasesWithUniqueAssetAndChecksum() {
        val assets = listOf("ChimePort-android-13.apk", "SHA256SUMS.txt")
        assertNull(UpdatePolicy.candidate("v0.1.7", assets, ""))
        assertNull(UpdatePolicy.candidate("android-alpha-18", assets, ""))
        assertNull(UpdatePolicy.candidate("android-v0.9.1", assets.take(1), ""))
        assertNull(UpdatePolicy.candidate("android-v0.9.1", assets + "ChimePort-android-14.apk", ""))
        assertEquals(13L, UpdatePolicy.candidate("android-v0.9.1", assets, "notes")!!.code)
    }
    @Test fun compareNumericVersionCodeAndPreventDowngrade() {
        val releases = listOf(UpdateRelease("0.9.10", 15, ""), UpdateRelease("0.9.2", 14, ""))
        assertEquals(15L, UpdatePolicy.newer(13, releases)!!.code)
        assertNull(UpdatePolicy.newer(15, releases))
        assertNull(UpdatePolicy.newer(16, releases))
    }
    @Test fun validateChecksumAndHosts() {
        val hash = "a".repeat(64)
        val name = "ChimePort-android-13.apk"
        assertEquals(hash, UpdatePolicy.checksum("$hash  $name", name))
        assertNull(UpdatePolicy.checksum("$hash  other.apk", name))
        assertNull(UpdatePolicy.checksum("$hash  $name\n$hash  $name", name))
        assertNull(UpdatePolicy.checksum("bad $name", name))
        assertTrue(UpdatePolicy.allowedDownloadHost("release-assets.githubusercontent.com"))
        assertFalse(UpdatePolicy.allowedDownloadHost("github.com.evil.example"))
    }
}
