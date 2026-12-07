package com.clipdownloader.android

import com.clipdownloader.android.Links.DIRECT
import com.clipdownloader.android.Links.INSTAGRAM
import com.clipdownloader.android.Links.TIKTOK
import com.clipdownloader.android.Links.YOUTUBE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Same cases as the desktop links.rs tests.
class LinksTest {
    private fun n(s: String) = Links.normalize(s)!!

    @Test
    fun detectsSites() {
        assertEquals(YOUTUBE, Links.platform(n("youtu.be/dQw4w9WgXcQ")))
        assertEquals(YOUTUBE, Links.platform(n("https://m.youtube.com/watch?v=dQw4w9WgXcQ")))
        assertEquals(TIKTOK, Links.platform(n("https://vm.tiktok.com/ZMabc123/")))
        assertEquals(INSTAGRAM, Links.platform(n("https://www.instagram.com/reel/CqJ8fFPOZ9J/")))
        assertEquals(INSTAGRAM, Links.platform(n("https://instagr.am/p/abc/")))
        assertEquals(null, Links.platform(n("https://notyoutube.com/watch")))
        assertEquals(DIRECT, Links.platform(n("https://cdn.example.com/clips/a.MP4?token=1")))
        assertEquals(DIRECT, Links.platform(n("example.com/live/index.m3u8")))
        assertEquals(null, Links.platform(n("https://example.com/mp4")))
        assertEquals(null, Links.normalize("not a link"))
        assertEquals(null, Links.normalize("localhost"))
    }

    @Test
    fun findsIdsAndCollections() {
        assertEquals("dQw4w9WgXcQ", Links.videoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1"))
        assertEquals("dQw4w9WgXcQ", Links.videoId("https://youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", Links.videoId("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(Links.isCollection("https://www.youtube.com/playlist?list=PL123"))
        assertTrue(Links.isCollection("https://www.tiktok.com/@someone"))
        assertFalse(Links.isCollection("https://www.tiktok.com/@someone/video/7106594312292453675"))
        assertFalse(Links.isCollection("https://www.instagram.com/reel/CqJ8fFPOZ9J/"))
    }

    @Test
    fun friendlyErrors() {
        assertEquals("This video is private.", Errors.friendly("ERROR: [youtube] abc: Private video. Sign in"))
        assertEquals("Something odd", Errors.friendly("ERROR: [generic] abc: Something odd"))
        assertTrue(Errors.isFormatError("ERROR: Requested format is not available"))
    }
}
