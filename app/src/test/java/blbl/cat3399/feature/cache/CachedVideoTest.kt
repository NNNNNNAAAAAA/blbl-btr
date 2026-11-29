package blbl.cat3399.feature.cache

import blbl.cat3399.core.api.video.VideoTrackInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.json.JSONObject

class CachedVideoTest {
    @get:Rule val temporary = TemporaryFolder()
    private val info = VideoTrackInfo("video/mp4", "avc1.640028", 2000000, 1920, 1080, "30", null)
    private fun item() = CachedVideo("12345678-1234-1234-1234-123456789abc", 123L, "BVtest", 42L, 99L,
        null, "测试视频", 80, 7, 30280, 123000L, info, info.copy(mimeType = "audio/mp4", codecs = "mp4a.40.2"))
    @Test fun persistenceRoundTripContainsNoMediaUrls() {
        val item = item().copy(status = CacheStatus.PAUSED, bytes = 5000L, total = 10000L)
        val json = item.json().toString()
        assertEquals(item, CachedVideo.fromJson(JSONObject(json)))
        assertFalse(json.contains("urls"))
    }
    @Test fun bothTracksAndCompletedStatusAreRequired() {
        val root = temporary.root
        val row = item().copy(status = CacheStatus.COMPLETE, videoSize = 3L, audioSize = 2L)
        row.directory(root).mkdirs()
        row.videoFile(root).writeBytes(byteArrayOf(1, 2, 3))
        assertFalse(row.ready(root))
        row.audioFile(root).writeBytes(byteArrayOf(4, 5))
        assertTrue(row.ready(root))
        assertFalse(row.copy(status = CacheStatus.DOWNLOADING).ready(root))
        row.audioFile(root).appendBytes(byteArrayOf(6))
        assertFalse(row.ready(root))
    }
    @Test fun playbackReferencesOnlyLocalVideoAndAudio() {
        val stream = item().stream(temporary.root)
        assertTrue(stream.dash!!.videos.single().urls.single().startsWith("file:"))
        assertTrue(stream.dash!!.audios.single().urls.single().startsWith("file:"))
        assertEquals(99L, item().detail().cid)
        assertEquals(80, stream.dash!!.videos.single().qn)
    }
    @Test fun corruptIdsCannotEscapeCacheDirectory() {
        val json = item().json().put("id", "../../keystore")
        assertThrows(IllegalArgumentException::class.java) { CachedVideo.fromJson(json) }
    }
}
