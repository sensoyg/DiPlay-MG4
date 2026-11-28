package com.shilapi.xcertplay

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class OtaUpdaterTest {
    @Test
    fun selectsNewerSensoygReleaseAndStopsOnceInstalled() {
        val digest = "a".repeat(64)
        val releases = JSONArray(
            """
            [
              {
                "tag_name": "v0.2.9-mg4.63",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {
                    "name": "MG4CPlay-v0.2.9-mg4.63-platform.apk",
                    "browser_download_url": "https://github.com/sensoyg/DiPlay-MG4/releases/download/v0.2.9-mg4.63/MG4CPlay-v0.2.9-mg4.63-platform.apk",
                    "digest": "sha256:$digest"
                  }
                ]
              }
            ]
            """.trimIndent(),
        )

        val update = OtaUpdater.select(releases, "0.2.9-mg4.62-hud-test")
        assertNotNull(update)
        assertEquals("0.2.9-mg4.63", update!!.version)
        assertEquals(digest, update.sha256)

        assertNull(OtaUpdater.select(releases, "0.2.9-mg4.63-hud-test"))
        assertTrue(OtaUpdater.compare("0.2.9-mg4.63", "0.2.9-mg4.62-hud-test") > 0)
        assertEquals(0, OtaUpdater.compare("0.2.9-mg4.63", "0.2.9-mg4.63-hud-test"))
    }
}
