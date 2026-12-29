package ooo.penguin.remote

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AppUpdateTest {
    private val manifest = """
        {
            "schemaVersion": 2,
            "tag": "android-v0.1.2",
            "versionName": "0.1.2",
            "versionCode": 3,
            "sourceCommit": "28be2c9a1f86c444f4d87d1f6db09d3010ff0733",
            "apkFile": "penguin-remote-android-0.1.2.apk",
            "apkUrl": "https://download.qying.site/releases/android/android-v0.1.2/penguin-remote-android-0.1.2.apk",
            "githubApkUrl": "https://github.com/Prism-Shadow/penguin-remote-client/releases/download/android-v0.1.2/penguin-remote-android-0.1.2.apk",
            "size": 3296589,
            "sha256": "efc03d06b0ba3130b423360486f4e003c1c48fa419f8e19fe1ab5a8c47eea4ed"
        }
    """

    @Test fun publicManifestUsesVersionNameAndIncreasingCode() {
        val release = AppUpdate.parse(manifest)
        assertEquals("0.1.2", release.version)
        assertTrue(release.isNewerThan(2))
        assertFalse(release.isNewerThan(3))
        assertFalse(release.isNewerThan(4))
    }

    @Test fun rejectsMalformedMetadataAndUntrustedLinks() {
        for ((field, invalid) in listOf(
            "schemaVersion" to 1, "versionCode" to 1.5, "versionCode" to "3", "versionName" to "0.1/2",
            "size" to 0, "size" to Long.MAX_VALUE, "sha256" to "bad", "tag" to "android-v0.1.1",
            "apkFile" to "../other.apk", "apkUrl" to "https://download.qying.site/other.apk",
            "githubApkUrl" to "https://github.com/other/app.apk"
        )) {
            assertThrows(Exception::class.java) { AppUpdate.parse(JSONObject(manifest).put(field, invalid).toString()) }
        }
    }

    @Test fun verifiesSizeAndDigestBeforeAcceptingBytes() {
        val release = AppUpdate.parse(manifest).copy(size = 3,
            digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        val file = File.createTempFile("update", ".apk")
        try {
            var progress = 0
            release.copyVerified("abc".byteInputStream(), file) { progress = it }
            assertEquals(100, progress)
            assertEquals("abc", file.readText())
            for (bad in listOf("ab", "abcd", "xyz")) {
                assertThrows(IllegalArgumentException::class.java) {
                    release.copyVerified(bad.byteInputStream(), file) {}
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test fun intervalsExpireAndHandleClockRollback() {
        for (interval in listOf(UPDATE_RETRY, UPDATE_DAY)) {
            assertFalse(withinInterval(1000, 0, interval))
            assertFalse(withinInterval(1000, 1001, interval))
            assertTrue(withinInterval(999 + interval, 1000, interval))
            assertFalse(withinInterval(1000 + interval, 1000, interval))
        }
    }
}
