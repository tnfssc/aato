package page.sharath.aato.core

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class UpdateCheckerTest {

    @Test
    fun `versionCode ordering matches Obtainium SemVer + nightly ladder`() {
        val v110 = UpdateChecker.parseVersionCode("1.1.0")!!
        val v111Dev = UpdateChecker.parseVersionCode("1.1.1-dev")!!
        val v111N1 = UpdateChecker.parseVersionCode("v1.1.1-nightly1")!!
        val v111N2 = UpdateChecker.parseVersionCode("v1.1.1-nightly2")!!
        val v111Stable = UpdateChecker.parseVersionCode("v1.1.1")!!

        assertEquals(1_010_100_999L, v110)
        assertEquals(1_010_101_001L, v111Dev)
        assertEquals(1_010_101_001L, v111N1)
        assertEquals(1_010_101_002L, v111N2)
        assertEquals(1_010_101_999L, v111Stable)

        assertTrue(UpdateChecker.isNewer("v1.1.1-nightly1", "1.1.0"))
        assertTrue(UpdateChecker.isNewer("v1.1.1-nightly2", "1.1.1-nightly1"))
        assertTrue(UpdateChecker.isNewer("v1.1.1", "1.1.1-nightly2"))
        assertFalse(UpdateChecker.isNewer("v1.1.0", "1.1.0"))
        assertFalse(UpdateChecker.isNewer("v1.1.0", "1.1.1-nightly1"))
    }

    @Test
    fun `stable channel ignores prereleases while nightly picks newest overall`() {
        val json = """
            [
              {
                "tag_name": "v1.1.1-nightly2",
                "draft": false,
                "prerelease": true,
                "published_at": "2026-12-24T08:00:00Z",
                "html_url": "https://github.com/tnfssc/aato/releases/tag/v1.1.1-nightly2",
                "body": "Nightly build 2",
                "assets": [
                  {"name": "aato-v1.1.1-nightly2.apk", "size": 3100000, "browser_download_url": "https://example.com/n2.apk"},
                  {"name": "SHA256SUMS.txt", "size": 88, "browser_download_url": "https://example.com/SHA256SUMS.txt"}
                ]
              },
              {
                "tag_name": "v1.1.0",
                "draft": false,
                "prerelease": false,
                "published_at": "2026-12-24T07:00:00Z",
                "html_url": "https://github.com/tnfssc/aato/releases/tag/v1.1.0",
                "body": "Stable release",
                "assets": [
                  {"name": "aato-v1.1.0.apk", "size": 3000000, "browser_download_url": "https://example.com/110.apk"}
                ]
              },
              {
                "tag_name": "v1.2.0",
                "draft": true,
                "prerelease": false,
                "assets": [
                  {"name": "aato-v1.2.0.apk", "size": 3200000, "browser_download_url": "https://example.com/draft.apk"}
                ]
              }
            ]
        """.trimIndent()

        val stableRes = UpdateChecker.selectLatestFromJson(json, UpdateChecker.CHANNEL_STABLE, "1.1.0")
        assertFalse(stableRes.updateAvailable)
        assertEquals("v1.1.0", stableRes.latest?.tagName)

        val nightlyRes = UpdateChecker.selectLatestFromJson(json, UpdateChecker.CHANNEL_NIGHTLY, "1.1.0")
        assertTrue(nightlyRes.updateAvailable)
        assertEquals("v1.1.1-nightly2", nightlyRes.latest?.tagName)
        assertEquals("https://example.com/n2.apk", nightlyRes.latest?.apkUrl)
        assertEquals("https://example.com/SHA256SUMS.txt", nightlyRes.latest?.checksumsUrl)
    }

    @Test
    fun `parses SHA256SUMS and fetches from HTTP endpoint`() {
        val sampleHash = "a".repeat(64)
        val parsed = UpdateChecker.parseSha256ForAsset("$sampleHash  aato-v1.1.1-nightly1.apk\n", "aato-v1.1.1-nightly1.apk")
        assertEquals(sampleHash, parsed)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/releases") { ex ->
                val payload = """
                    [{"tag_name":"v1.2.0","draft":false,"prerelease":false,"body":"New features","assets":[
                      {"name":"aato-v1.2.0.apk","size":2950000,"browser_download_url":"http://127.0.0.1:${server.address.port}/apk"}
                    ]}]
                """.trimIndent().toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.start()
            val res = UpdateChecker.checkForUpdate(
                channel = UpdateChecker.CHANNEL_STABLE,
                currentVersionName = "1.1.0",
                apiUrl = "http://127.0.0.1:${server.address.port}/releases",
            )
            assertTrue(res.updateAvailable)
            assertNotNull(res.latest)
            assertEquals("1.2.0", res.latest!!.versionName)
        } finally {
            server.stop(0)
        }
    }
}
