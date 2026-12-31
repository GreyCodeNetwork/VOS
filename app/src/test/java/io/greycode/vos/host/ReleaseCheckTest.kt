package io.greycode.vos.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseCheckTest {
    @Test fun parsesVersionsAndCompares() {
        val v1 = ReleaseCheck.Version.parse("v0.8.9")!!
        val v2 = ReleaseCheck.Version.parse("0.9.0-beta")!!
        val v3 = ReleaseCheck.Version.parse("1.0.0 (42)")!!
        assertTrue(v1 < v2)
        assertTrue(v2 < v3)
        assertNull(ReleaseCheck.Version.parse("nightly"))
    }

    @Test fun filtersDraftsPrereleasesAndForeignUrls() {
        val json = """
        [
          {
            "tag_name": "v0.9.0",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/GreyCodeNetwork/VOS/releases/tag/v0.9.0",
            "body": "Faster boots and new UI",
            "assets": [
              {
                "name": "VOS-0.9.0.apk",
                "size": 123456,
                "browser_download_url": "https://github.com/GreyCodeNetwork/VOS/releases/download/v0.9.0/VOS-0.9.0.apk"
              }
            ]
          },
          {
            "tag_name": "v1.0.0",
            "draft": true,
            "prerelease": false,
            "html_url": "https://github.com/GreyCodeNetwork/VOS/releases/tag/v1.0.0",
            "assets": []
          },
          {
            "tag_name": "v2.0.0",
            "draft": false,
            "prerelease": false,
            "html_url": "https://evil.example.com/releases/tag/v2.0.0",
            "assets": []
          },
          {
            "tag_name": "v0.8.0",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/GreyCodeNetwork/VOS/releases/tag/v0.8.0",
            "assets": []
          }
        ]
        """.trimIndent()

        val newer = ReleaseCheck.newerThan(json, "0.8.9")
        assertEquals(1, newer.size)
        assertEquals("0.9.0", newer[0].version.toString())
        assertEquals(123456L, newer[0].apkSizeBytes)
        assertTrue(newer[0].apkUrl!!.endsWith("VOS-0.9.0.apk"))
    }
}
