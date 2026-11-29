package blbl.cat3399.feature.cache

import android.content.Context
import android.util.AtomicFile
import blbl.cat3399.core.net.BiliClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File

internal class VideoCacheStore private constructor(context: Context) {
    val root = File(context.noBackupFilesDir, "video-cache").apply { mkdirs() }
    private val index = AtomicFile(File(root, "index.json"))
    private val mutable = MutableStateFlow(load())
    val entries = mutable.asStateFlow()
    @Synchronized fun find(id: String) = mutable.value.firstOrNull { it.id == id }
    @Synchronized fun put(entry: CachedVideo) {
        val updated = if (mutable.value.any { it.id == entry.id })
            mutable.value.map { if (it.id == entry.id) entry else it } else mutable.value + entry
        save(updated)
    }
    @Synchronized fun remove(id: String) = save(mutable.value.filterNot { it.id == id })
    @Synchronized fun update(id: String, transform: (CachedVideo) -> CachedVideo) {
        val current = find(id) ?: return
        put(transform(current))
    }
    private fun load(): List<CachedVideo> {
        if (!index.baseFile.exists() && !File(index.baseFile.path + ".bak").exists()) return emptyList()
        // A damaged index is never overwritten silently; media remains available for recovery.
        return index.openRead().bufferedReader().use { reader ->
            val json = JSONArray(reader.readText())
            List(json.length()) { i -> CachedVideo.fromJson(json.getJSONObject(i)).let {
                if (it.status == CacheStatus.DOWNLOADING) it.copy(status = CacheStatus.QUEUED) else it
            } }
        }
    }
    private fun save(entries: List<CachedVideo>) {
        val out = index.startWrite()
        try {
            val json = JSONArray()
            entries.forEach { json.put(it.json()) }
            out.write(json.toString().toByteArray(Charsets.UTF_8))
            index.finishWrite(out)
            mutable.value = entries
        } catch (t: Throwable) {
            index.failWrite(out)
            throw t
        }
    }
    fun completed(id: String?, cid: Long? = null): CachedVideo? = id?.let { find(it) }?.takeIf {
        it.owner == currentOwner() && (cid == null || cid == it.cid) && it.ready(root)
    }
    companion object {
        @Volatile private var instance: VideoCacheStore? = null
        fun get(context: Context): VideoCacheStore = instance ?: synchronized(this) {
            instance ?: VideoCacheStore(context.applicationContext).also { instance = it }
        }
        fun currentOwner(): Long = BiliClient.prefs.appAuthSession?.mid
            ?: BiliClient.cookies.getCookieValue("DedeUserID")?.toLongOrNull() ?: 0L
    }
}
