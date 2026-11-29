package blbl.cat3399.feature.cache

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class CacheFileTransferTest {
    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private var payload = ByteArray(900_123) { (it % 251).toByte() }
    private val starts = CopyOnWriteArrayList<Long>()
    private val refreshedStarts = CopyOnWriteArrayList<Long>()
    private var wrongRange = false
    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")!!.removePrefix("bytes=").split('-')
                val start = range[0].toLong(); val end = minOf(range[1].toLong(), payload.lastIndex.toLong())
                starts += start
                if (request.requestUrl?.queryParameter("token") == "new") refreshedStarts += start
                if (start >= payload.size) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${payload.size}")
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes ${if (wrongRange) start + 1 else start}-$end/${payload.size}")
                    .setBody(Buffer().write(payload, start.toInt(), (end - start + 1).toInt()))
            }
        }
        server.start()
    }
    @After fun shutdown() {
        server.shutdown(); client.connectionPool.evictAll(); client.dispatcher.executorService.shutdownNow()
    }
    private fun download(target: File, identity: String = "cid:80:7", query: String = "?token=secret") =
        CacheFileTransfer(0).use { it.download(client, listOf(server.url("/media$query").toString()), target, identity) { _, _ -> } }

    @Test fun completeFileIsExactAndDoesNotPersistSignedUrl() {
        val target = File(temporary.root, "video")
        assertEquals(payload.size.toLong(), download(target))
        assertArrayEquals(payload, target.readBytes())
        assertFalse(File(target.path + ".part").exists())
        val meta = File(target.path + ".meta").readText()
        assertFalse(meta.contains("secret")); assertFalse(meta.contains("localhost"))
        starts.clear()
        download(target, query = "?token=renewed")
        assertTrue(starts.isEmpty())
    }
    @Test fun pauseRetainsPrefixAndResumeUsesNewUrlWithoutDuplicatingBytes() {
        val target = File(temporary.root, "video")
        val transfer = CacheFileTransfer(0)
        assertThrows(IOException::class.java) {
            transfer.use {
                it.download(client, listOf(server.url("/media?token=old").toString()), target, "same-track") { done, _ ->
                    if (done >= 320_000) transfer.close()
                }
            }
        }
        assertFalse(target.exists())
        val length = File(target.path + ".part").length()
        assertTrue(length in 1 until payload.size.toLong())
        starts.clear()
        download(target, "same-track", "?token=new")
        assertEquals(length, refreshedStarts.first())
        assertArrayEquals(payload, target.readBytes())
    }
    @Test fun changedMediaIdentityDiscardsOldPrefix() {
        val target = File(temporary.root, "video")
        download(target, "old")
        payload = ByteArray(payload.size) { 17 }
        starts.clear()
        download(target, "new")
        assertEquals(0L, starts.first())
        assertArrayEquals(payload, target.readBytes())
    }
    @Test fun changedTotalDoesNotJoinIncompatibleFiles() {
        val target = File(temporary.root, "video")
        File(target.path + ".part").writeBytes(payload.copyOf(100_000))
        File(target.path + ".meta").writeText(JSONObject().put("identity", "track:/media")
            .put("length", payload.size + 100).toString())
        assertThrows(IOException::class.java) { download(target, "track") }
        assertFalse(target.exists()); assertFalse(File(target.path + ".part").exists())
        download(target, "track")
        assertArrayEquals(payload, target.readBytes())
    }
    @Test fun invalidRangeNeverBecomesPlayableFile() {
        val target = File(temporary.root, "video")
        wrongRange = true
        assertThrows(IOException::class.java) { download(target) }
        assertFalse(target.exists())
        assertEquals(0L, File(target.path + ".part").length())
    }
    @Test fun preflightCountsBothTracksAndOnlyReusesMatchingPrefixes() {
        val target = File(temporary.root, "video")
        val audio = File(temporary.root, "audio")
        File(target.path + ".part").writeBytes(payload.copyOf(100_000))
        File(target.path + ".meta").writeText(JSONObject().put("identity", "track:/media")
            .put("length", payload.size).toString())
        CacheFileTransfer(0).use {
            val urls = listOf(server.url("/media?signature=renewed").toString())
            assertEquals(payload.size - 100_000L, it.remainingBytes(client, urls, target, "track"))
            assertEquals(payload.size.toLong(), it.remainingBytes(client, urls, audio, "audio"))
            assertEquals(payload.size.toLong(), it.remainingBytes(client, urls, target, "different-track"))
        }
        assertFalse(target.exists()); assertFalse(audio.exists())
        assertEquals(100_000L, File(target.path + ".part").length())
    }
    @Test fun insufficientSpaceKeepsTaskIncomplete() {
        val target = File(temporary.root, "video")
        assertThrows(IOException::class.java) {
            CacheFileTransfer(Long.MAX_VALUE / 2).use { it.download(client,
                listOf(server.url("/media").toString()), target, "track") { _, _ -> } }
        }
        assertFalse(target.exists())
    }
}
