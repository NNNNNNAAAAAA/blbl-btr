package blbl.cat3399.feature.cache

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import blbl.cat3399.R
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.api.video.VideoAudioKind
import blbl.cat3399.core.api.video.VideoMediaRequestProfile
import blbl.cat3399.core.net.BiliClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException

/** One serial queue, independent of the Activity; it never creates a player or requests audio focus. */
class VideoCacheService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private lateinit var store: VideoCacheStore
    private var active: String? = null
    @Volatile private var generation = 0L
    private var worker: Job? = null
    @Volatile private var transfer: CacheFileTransfer? = null
    private var lastStartId = 0
    private data class Command(val action: String, val id: String? = null, val generation: Long = -1)

    override fun onCreate() {
        super.onCreate()
        val manager = (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "视频后台缓存", NotificationManager.IMPORTANCE_LOW))
        val notification = notification("准备缓存…")
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION, notification)
        scope.launch {
            try {
                store = withContext(Dispatchers.IO) { VideoCacheStore.get(this@VideoCacheService) }
                for (command in commands) {
                    handle(command)
                    pump()
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
                // The old durable index and partial files remain intact on storage failure.
                stopSelf()
            }
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION + 1)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification("视频后台缓存"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION, notification("视频后台缓存"))
        commands.trySend(Command(intent?.action ?: RUN, intent?.getStringExtra(ID)))
        return START_STICKY
    }
    private suspend fun handle(command: Command) {
        val id = command.id
        if (command.action == FINISHED) {
            if (command.generation == generation) { active = null; worker = null; transfer = null }
            return
        }
        if (command.action == PAUSE_ALL) {
            cancelActive()
            store.entries.value.filter { it.status in listOf(CacheStatus.QUEUED, CacheStatus.DOWNLOADING) }
                .forEach { store.update(it.id) { row -> row.copy(status = CacheStatus.PAUSED) } }
        } else if (id != null) {
            val entry = store.find(id) ?: return
            if (entry.owner != VideoCacheStore.currentOwner()) return
            if (command.action == PAUSE || command.action == DELETE) {
                if (active == id) cancelActive()
                if (command.action == DELETE) {
                    withContext(Dispatchers.IO) {
                        // id is validated on load and generated as a UUID on creation; no caller paths are accepted.
                        check(entry.directory(store.root).canonicalFile.parentFile == store.root.canonicalFile)
                        check(!entry.directory(store.root).exists() || entry.directory(store.root).deleteRecursively())
                        store.remove(id)
                    }
                } else store.update(id) { it.copy(status = CacheStatus.PAUSED, error = "") }
            } else if (command.action == RESUME && active != id) {
                store.update(id) { it.copy(status = CacheStatus.QUEUED, error = "") }
            }
        }
    }
    private suspend fun cancelActive() {
        generation++
        transfer?.close()
        worker?.cancelAndJoin()
        active = null; worker = null; transfer = null
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun pump() {
        if (active != null) return
        val next = store.entries.value.firstOrNull { it.status == CacheStatus.QUEUED && it.owner == VideoCacheStore.currentOwner() }
        if (next == null) {
            if (!commands.isEmpty) return
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelfResult(lastStartId)
            return
        }
        active = next.id
        val token = ++generation
        store.update(next.id) { it.copy(status = CacheStatus.DOWNLOADING, error = "") }
        worker = scope.launch(Dispatchers.IO) {
            val wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:video-cache").apply { setReferenceCounted(false) }
            try {
                // Bounded lock renewed with progress, never held after pause/cancel/failure.
                wakeLock.acquire(10 * 60_000L)
                val stream = BiliApi.playUrl(next.request())
                val dash = stream.dash ?: throw IOException("此视频未提供可缓存的 DASH 音视频")
                val video = dash.videos.firstOrNull { it.qn == next.qn && it.codecid == next.codecid && it.urls.isNotEmpty() }
                    ?: throw IOException("所选清晰度已不可用，请重新选择")
                val audio = dash.audios.firstOrNull { it.id == next.audioId && it.kind == VideoAudioKind.NORMAL && it.urls.isNotEmpty() }
                    ?: throw IOException("所选音轨已不可用，请重新选择")
                if (video.info.codecs != next.videoInfo.codecs || audio.info.codecs != next.audioInfo.codecs) {
                    throw IOException("媒体编码已改变，请删除后重新缓存")
                }
                var lastUpdate = 0L
                var lastWakeRenewal = android.os.SystemClock.elapsedRealtime()
                var videoBytes = 0L
                val downloader = CacheFileTransfer()
                transfer = downloader
                fun progress(done: Long, total: Long, audioPhase: Boolean) {
                    if (next.owner != VideoCacheStore.currentOwner()) throw IOException("登录账号已切换，请切回原账号后继续")
                    ensureActive()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastUpdate >= 1000 || done == total) {
                        if (now - lastWakeRenewal >= 5 * 60_000L || !wakeLock.isHeld) {
                            wakeLock.acquire(10 * 60_000L); lastWakeRenewal = now
                        }
                        lastUpdate = now
                        store.update(next.id) { it.copy(bytes = videoBytes + done, total = videoBytes + total) }
                        val percent = if (total > 0) (done * 100 / total).toInt() else 0
                        runCatching {
                            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION,
                                notification("${next.title} · ${if (audioPhase) "音轨" else "视频"} $percent%"))
                        }
                    }
                }
                downloader.use {
                    val videoNeeded = it.remainingBytes(client(video.mediaRequestProfile), video.urls, next.videoFile(store.root),
                        "${next.cid}:${next.qn}:${next.codecid}")
                    val audioNeeded = it.remainingBytes(client(audio.mediaRequestProfile), audio.urls, next.audioFile(store.root),
                        "${next.cid}:${next.audioId}")
                    if (videoNeeded > Long.MAX_VALUE - audioNeeded - CacheFileTransfer.RESERVE_BYTES) throw IOException("媒体长度异常")
                    val required = videoNeeded + audioNeeded + CacheFileTransfer.RESERVE_BYTES
                    if (store.root.usableSpace < required) throw CacheStorageFullException(required, store.root.usableSpace)
                    videoBytes = it.download(client(video.mediaRequestProfile), video.urls, next.videoFile(store.root),
                        "${next.cid}:${next.qn}:${next.codecid}") { done, total -> progress(done, total, false) }
                    val audioBytes = it.download(client(audio.mediaRequestProfile), audio.urls, next.audioFile(store.root),
                        "${next.cid}:${next.audioId}") { done, total -> progress(done, total, true) }
                    ensureActive()
                    store.update(next.id) { row -> row.copy(status = CacheStatus.COMPLETE,
                        videoSize = videoBytes, audioSize = audioBytes, bytes = videoBytes + audioBytes,
                        total = videoBytes + audioBytes, error = "") }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                if (!isActive || token != generation) throw CancellationException("缓存已暂停", t)
                // Never persist signed URLs, cookies or raw network exceptions.
                val reason = if (t is CacheStorageFullException) {
                    "空间不足：需 ${Formatter.formatFileSize(this@VideoCacheService, t.required)}（含预留空间），可用 ${Formatter.formatFileSize(this@VideoCacheService, t.available)}，请清理后继续"
                } else when (t.message) {
                    "此视频未提供可缓存的 DASH 音视频", "所选清晰度已不可用，请重新选择", "所选音轨已不可用，请重新选择",
                    "媒体编码已改变，请删除后重新缓存", "登录账号已切换，请切回原账号后继续", "媒体长度已改变，请重新缓存" -> t.message.orEmpty()
                    else -> "网络或文件校验失败，可稍后继续"
                }
                store.update(next.id) { it.copy(status = if (t is CacheStorageFullException) CacheStatus.PAUSED else CacheStatus.FAILED, error = reason) }
                val open = PendingIntent.getActivity(this@VideoCacheService, 0, Intent(this@VideoCacheService, VideoCacheActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                runCatching { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION + 1,
                    NotificationCompat.Builder(this@VideoCacheService, CHANNEL).setSmallIcon(R.drawable.ic_video_cache)
                        .setContentTitle(if (t is CacheStorageFullException) "空间不足，缓存已暂停" else "缓存未完成")
                        .setContentText(reason).setStyle(NotificationCompat.BigTextStyle().bigText(reason))
                        .setContentIntent(open).setAutoCancel(true).setSilent(true).build()) }
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                commands.trySend(Command(FINISHED, next.id, token))
            }
        }
    }
    private fun client(profile: VideoMediaRequestProfile) =
        if (profile == VideoMediaRequestProfile.APP) BiliClient.appCdnOkHttp else BiliClient.cdnOkHttp
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, VideoCacheActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(this, 1, Intent(this, VideoCacheService::class.java).setAction(PAUSE_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_video_card_watch_later)
            .setContentTitle("视频后台缓存").setContentText(text).setContentIntent(open).setOngoing(true)
            .setOnlyAlertOnce(true).setSilent(true).addAction(0, "全部暂停", pause).build()
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        generation++
        transfer?.close()
        if (::store.isInitialized) store.entries.value.filter { it.status in listOf(CacheStatus.QUEUED, CacheStatus.DOWNLOADING) }
            .forEach { entry -> store.update(entry.id) { it.copy(status = CacheStatus.PAUSED, error = "后台时限已到，可手动继续") } }
        stopSelf()
    }
    override fun onDestroy() {
        generation++
        transfer?.close()
        scope.cancel()
        if (::store.isInitialized) active?.let { id ->
            store.update(id) { if (it.status == CacheStatus.DOWNLOADING) it.copy(status = CacheStatus.QUEUED) else it }
        }
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "video-cache"
        private const val NOTIFICATION = 3201
        private const val ID = "cache_id"
        private const val RUN = "cache.run"
        const val PAUSE = "cache.pause"
        const val RESUME = "cache.resume"
        const val DELETE = "cache.delete"
        private const val PAUSE_ALL = "cache.pause_all"
        private const val FINISHED = "cache.finished"
        fun send(context: Context, action: String = RUN, id: String? = null) {
            ContextCompat.startForegroundService(context,
                Intent(context, VideoCacheService::class.java).setAction(action).putExtra(ID, id))
        }
    }
}
