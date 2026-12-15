package com.smartmanager.installments.core

import com.smartmanager.installments.core.update.*
import kotlin.test.*

class UpdateTests {
    private val sha = "a".repeat(64)
    private fun feed(url: String = "https://github.com/SmartManagerCRM/Installments/raw/ci-release/SmartManager-Installments.apk", code: Long = 200, sha: String = this.sha) =
        """{"versionCode":$code,"versionName":"1.2.0","apkUrl":"$url","sha256":"$sha","sizeBytes":2300000,"notes":"New assistant"}"""

    @Test fun parsesAValidFeed() {
        val i = assertNotNull(UpdateParser.parse(feed()))
        assertEquals(200, i.versionCode); assertEquals("1.2.0", i.versionName); assertEquals("New assistant", i.notes)
    }

    @Test fun rejectsUnsafeOrBrokenFeeds() {
        assertNull(UpdateParser.parse(feed(url = "http://github.com/x.apk")))            // not HTTPS
        assertNull(UpdateParser.parse(feed(url = "https://evil.example/app.apk")))        // host not allowed
        assertNull(UpdateParser.parse(feed(url = "https://github.com.evil.example/a.apk")))
        assertNull(UpdateParser.parse(feed(sha = "xyz")))
        assertNull(UpdateParser.parse(feed(code = 0)))
        assertNull(UpdateParser.parse("not json")); assertNull(UpdateParser.parse("{}"))
    }

    @Test fun offersOnlyNewerAndRemindsAfterThreeDays() {
        val i = UpdateParser.parse(feed(code = 200))!!
        val now = 1_000_000_000_000L
        assertFalse(UpdatePolicy.shouldOffer(200, i, null, null, now)); assertFalse(UpdatePolicy.shouldOffer(300, i, null, null, now))
        assertTrue(UpdatePolicy.shouldOffer(199, i, null, null, now))
        assertFalse(UpdatePolicy.shouldOffer(199, i, 200, now - 86_400_000L, now))           // "Later" yesterday
        assertTrue(UpdatePolicy.shouldOffer(199, i, 200, now - 4 * 86_400_000L, now))        // 4 days ago -> ask again
        assertTrue(UpdatePolicy.shouldOffer(199, i, 150, now - 1000, now))                   // dismissed an OLDER version
    }
}
