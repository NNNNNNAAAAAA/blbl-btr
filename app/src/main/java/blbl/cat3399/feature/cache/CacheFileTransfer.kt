package blbl.cat3399.feature.cache

import blbl.cat3399.feature.player.accelerator.ParallelRangeReader
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean

/** A durable contiguous prefix; only validated BTR chunks reach disk. URLs are never persisted. */
internal class CacheFileTransfer(private val reserveBytes: Long = RESERVE_BYTES) : AutoCloseable {
    private val cancelled = AtomicBoolean()
    @Volatile private var reader: ParallelRangeReader? = null

    /** Probe real Range totals for both tracks before any large write. */
    fun remainingBytes(client: OkHttpClient, urls: List<String>, target: File, identity: String): Long {
        checkActive()
        val probe = ParallelRangeReader(client, urls, maxConnections = 1)
        reader = probe
        try {
            checkActive()
            val total = probe.open(0)
            require(total > 0)
            val saved = runCatching { JSONObject(File(target.path + ".meta").readText()) }.getOrNull()
            val key = identity + ":" + urls.first().toHttpUrl().encodedPath
            if (saved?.optString("identity") != key || saved.optLong("length") != total) return total
            if (target.isFile && target.length() == total) return 0
            val prefix = File(target.path + ".part").length()
            return if (prefix in 0..total) total - prefix else total
        } finally { probe.close(); reader = null }
    }

    fun download(client: OkHttpClient, urls: List<String>, target: File, identity: String,
                 onProgress: (Long, Long) -> Unit): Long {
        checkActive()
        require(urls.isNotEmpty())
        target.parentFile!!.mkdirs()
        val part = File(target.path + ".part")
        val meta = File(target.path + ".meta")
        // CDN host and expiring signatures may change; the media path and track identity must not.
        val key = identity + ":" + urls.first().toHttpUrl().encodedPath
        val saved = runCatching { JSONObject(meta.readText()) }.getOrNull()
        var expected = saved?.optLong("length", -1L) ?: -1L
        if (saved?.optString("identity") != key || expected <= 0L || part.length() > expected) {
            part.delete(); target.delete(); meta.delete(); expected = -1L
        }
        if (expected > 0L && target.isFile && target.length() == expected) {
            onProgress(expected, expected)
            return expected
        }
        target.delete()
        if (expected > 0L && part.isFile && part.length() == expected) {
            check(part.renameTo(target)) { "无法完成缓存文件" }
            onProgress(expected, expected)
            return expected
        }
        val position = part.length()
        val range = ParallelRangeReader(client, urls, maxConnections = 2)
        reader = range
        try {
            checkActive()
            val remaining = range.open(position)
            if (position > Long.MAX_VALUE - remaining) throw IOException("媒体长度异常")
            val total = position + remaining
            if (total <= 0L || (expected > 0L && expected != total)) {
                part.delete(); meta.delete()
                throw IOException("媒体长度已改变，请重新缓存")
            }
            if (target.parentFile!!.usableSpace < remaining + reserveBytes) {
                throw CacheStorageFullException(remaining + reserveBytes, target.parentFile!!.usableSpace)
            }
            val tmp = File(meta.path + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(JSONObject().put("identity", key).put("length", total).toString().toByteArray())
                out.fd.sync()
            }
            if (!tmp.renameTo(meta)) {
                check(meta.delete() && tmp.renameTo(meta)) { "无法保存续传信息" }
            }
            var written = position
            onProgress(written, total)
            FileOutputStream(part, true).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    val count = range.read(buffer, 0, buffer.size)
                    if (count < 0) break
                    if (target.parentFile!!.usableSpace < reserveBytes + count) throw CacheStorageFullException(reserveBytes + count, target.parentFile!!.usableSpace)
                    out.write(buffer, 0, count)
                    written += count
                    onProgress(written, total)
                }
                out.fd.sync()
            }
            checkActive()
            if (written != total) throw IOException("缓存长度校验失败")
            if (!part.renameTo(target)) throw IOException("无法完成缓存文件")
            return total
        } finally {
            range.close()
            reader = null
        }
    }

    companion object { const val RESERVE_BYTES = 256L * 1024 * 1024 }

    private fun checkActive() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("缓存已暂停")
    }
    override fun close() {
        cancelled.set(true)
        reader?.close()
    }
}

internal class CacheStorageFullException(val required: Long, val available: Long) : IOException("存储空间不足，请清理后继续缓存")
