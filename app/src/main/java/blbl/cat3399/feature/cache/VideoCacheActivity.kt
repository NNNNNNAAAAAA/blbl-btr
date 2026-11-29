package blbl.cat3399.feature.cache

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import blbl.cat3399.R
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.api.video.*
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.ui.BaseActivity
import blbl.cat3399.core.ui.Immersive
import blbl.cat3399.core.ui.AppToast
import blbl.cat3399.core.ui.popup.AppPopup
import blbl.cat3399.feature.player.PlayerActivity
import kotlinx.coroutines.*
import java.util.UUID

class VideoCacheActivity : BaseActivity() {
    private lateinit var store: VideoCacheStore
    private lateinit var hint: TextView
    private val adapter = CacheAdapter { showActions(it) }
    private var selecting = false
    private val shownSpaceErrors = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20); setPadding(pad, pad, pad, pad)
        }
        panel.addView(Button(this).apply { text = "返回"; setOnClickListener { finish() } },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        panel.addView(TextView(this).apply {
            text = "视频缓存"; textSize = 24f
            setTextColor(ContextCompat.getColor(this@VideoCacheActivity, R.color.blbl_text))
        })
        hint = TextView(this).apply {
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@VideoCacheActivity, R.color.blbl_text_secondary))
        }
        panel.addView(hint)
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@VideoCacheActivity)
            adapter = this@VideoCacheActivity.adapter
            itemAnimator = null
        }
        panel.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(panel)
        Immersive.apply(this, BiliClient.prefs.fullscreenEnabled)
        lifecycleScope.launch {
            try {
                store = withContext(Dispatchers.IO) { VideoCacheStore.get(this@VideoCacheActivity) }
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    if (store.entries.value.any { it.owner == VideoCacheStore.currentOwner() && it.status == CacheStatus.QUEUED }) {
                        VideoCacheService.send(this@VideoCacheActivity)
                    }
                    store.entries.collect { rows ->
                        val owned = rows.filter { it.owner == VideoCacheStore.currentOwner() }
                        adapter.submitList(owned)
                        shownSpaceErrors.removeAll { id -> owned.none { it.id == id && it.status == CacheStatus.PAUSED && it.error.startsWith("空间不足") } }
                        owned.firstOrNull { it.status == CacheStatus.PAUSED && it.error.startsWith("空间不足") && it.id !in shownSpaceErrors }?.let {
                            shownSpaceErrors += it.id
                            AppPopup.message(this@VideoCacheActivity, "请清理存储空间", it.error + "。可在此列表删除不需要的视频，或在系统中清理；部分缓存会保留，清理后选择继续缓存。")
                        }
                        hint.text = "长按视频卡片的 OK 键添加缓存；选择任务可播放、暂停、继续或删除。\n" +
                            "可用空间：${Formatter.formatFileSize(this@VideoCacheActivity, store.root.usableSpace)} · 缓存保留在本机，卸载会删除"
                    }
                }
            } catch (t: CancellationException) { throw t
            } catch (_: Exception) { hint.text = "无法读取缓存记录，请检查存储空间。原缓存文件已保留。" }
        }
        if (savedInstanceState == null && intent.getBooleanExtra(ADD, false)) {
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { VideoCacheStore.get(this@VideoCacheActivity) }
                    chooseVideo()
                } catch (t: CancellationException) { throw t
                } catch (_: Exception) { AppToast.show(this@VideoCacheActivity, "无法读取视频，请稍后重试") }
            }
        }
    }
    private suspend fun chooseVideo() {
        val bvid = intent.getStringExtra("bvid").orEmpty()
        val aid = intent.getLongExtra("aid", 0).takeIf { it > 0 }
        val epId = intent.getLongExtra("epId", 0).takeIf { it > 0 }
        val seasonId = intent.getLongExtra("seasonId", 0).takeIf { it > 0 }
        val cid = intent.getLongExtra("cid", 0).takeIf { it > 0 }
        if (epId != null || seasonId != null) {
            hint.text = "正在读取剧集…"
            val detail = withContext(Dispatchers.IO) {
                if (epId != null) BiliApi.bangumiSeasonDetailByEpId(epId) else BiliApi.bangumiSeasonDetail(seasonId!!)
            }
            val episodes = (detail.episodes + detail.extraSections.flatMap { it.episodes }).distinctBy { it.epId }
            val selected = episodes.firstOrNull { it.epId == epId }
            fun load(index: Int) {
                val ep = episodes[index]
                val request = VideoPlayRequest(VideoPlayKind.PGC, ep.bvid, ep.aid, ep.cid, ep.epId, qn = 127, fnval = 4048)
                loadChoices(request, "${detail.title} · ${ep.title} ${ep.longTitle}")
            }
            if (selected != null) load(episodes.indexOf(selected))
            else if (episodes.isNotEmpty()) AppPopup.singleChoice(this, "选择缓存剧集", episodes.map { "${it.title} ${it.longTitle}" }, 0) { i, _ ->
                window.decorView.post { load(i) }
            } else AppToast.show(this, "没有可缓存的剧集")
            return
        }
        if (bvid.isBlank() && aid == null) { AppToast.show(this, "此条目没有视频信息"); return }
        hint.text = "正在读取视频分 P…"
        val detail = withContext(Dispatchers.IO) { if (bvid.isNotBlank()) BiliApi.videoDetail(bvid) else BiliApi.videoDetail(aid!!) }
        val parts = detail.pages
        fun load(partCid: Long, partTitle: String?) = loadChoices(
            VideoPlayRequest(VideoPlayKind.UGC, detail.bvid, detail.aid, partCid, qn = 127, fnval = 4048),
            listOfNotNull(detail.title, partTitle?.takeIf { parts.size > 1 }).joinToString(" · "))
        if (parts.size > 1) {
            AppPopup.singleChoice(this, "选择缓存分 P", parts.map { "P${it.page} ${it.title.orEmpty()}" },
                parts.indexOfFirst { it.cid == cid }.coerceAtLeast(0)) { i, _ ->
                window.decorView.post { load(parts[i].cid, parts[i].title) }
            }
        } else load(cid ?: detail.cid ?: parts.firstOrNull()?.cid ?: error("cid missing"), parts.firstOrNull()?.title)
    }
    private fun loadChoices(request: VideoPlayRequest, title: String) {
        if (selecting) return
        selecting = true
        val owner = VideoCacheStore.currentOwner()
        lifecycleScope.launch {
            try {
                hint.text = "正在获取可缓存清晰度…"
                val stream = withContext(Dispatchers.IO) { BiliApi.playUrl(request) }
                val dash = stream.dash ?: error("此视频未提供可缓存的 DASH 音视频")
                val codec = when (BiliClient.prefs.playerPreferredCodec) { "HEVC" -> 12; "AV1" -> 13; else -> 7 }
                val choices = dash.videos.filter { it.urls.isNotEmpty() && !it.isDolbyVision }
                    .groupBy { it.qn }.map { (_, tracks) ->
                        tracks.firstOrNull { it.codecid == codec } ?: tracks.firstOrNull { it.codecid == 7 } ?: tracks.first()
                    }.sortedByDescending { it.qn }
                val audio = dash.audios.filter { it.kind == VideoAudioKind.NORMAL && it.urls.isNotEmpty() }
                    .maxByOrNull { it.info.bandwidth ?: 0 } ?: error("没有可缓存的普通音轨")
                if (choices.isEmpty()) error("没有可缓存的清晰度")
                val labels = choices.map { video ->
                    val label = stream.supportFormats.firstOrNull { it.quality == video.qn }?.label ?: blbl.cat3399.feature.settings.SettingsText.qnText(video.qn)
                    val estimated = ((video.info.bandwidth ?: 0) + (audio.info.bandwidth ?: 0)) * (stream.durationMs ?: 0) / 8000
                    "$label · ${when (video.codecid) { 12 -> "HEVC"; 13 -> "AV1"; else -> "AVC" }} · 约${Formatter.formatFileSize(this@VideoCacheActivity, estimated)}"
                }
                AppPopup.singleChoice(this@VideoCacheActivity, "缓存清晰度（含音轨）", labels, 0) { index, _ ->
                    val v = choices[index]
                    lifecycleScope.launch addCache@ {
                        try {
                            if (owner != VideoCacheStore.currentOwner()) error("登录账号已切换，请重新选择")
                            store = withContext(Dispatchers.IO) { VideoCacheStore.get(this@VideoCacheActivity) }
                            val duplicate = store.entries.value.firstOrNull { it.owner == owner && it.cid == request.cid && it.qn == v.qn && it.codecid == v.codecid }
                            if (duplicate != null) {
                                AppToast.show(this@VideoCacheActivity, "该清晰度已在缓存列表中")
                                return@addCache
                            }
                            val item = CachedVideo(UUID.randomUUID().toString(), owner, request.bvid.orEmpty(), request.aid,
                                request.cid ?: error("缺少分 P 信息"), request.epId, title, v.qn, v.codecid, audio.id,
                                stream.durationMs ?: dash.durationMs ?: 0, v.info, audio.info)
                            withContext(Dispatchers.IO) { store.put(item) }
                            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 81)
                            }
                            VideoCacheService.send(this@VideoCacheActivity)
                            AppToast.show(this@VideoCacheActivity, "已加入后台缓存，可离开此页面")
                        } catch (t: CancellationException) { throw t
                        } catch (_: Exception) { AppToast.show(this@VideoCacheActivity, "未能添加缓存，请检查账号及存储空间") }
                    }
                }
            } catch (t: CancellationException) { throw t
            } catch (_: Exception) {
                AppToast.show(this@VideoCacheActivity, "无法获取可缓存的音视频，请确认登录权限和网络后重试")
            } finally { selecting = false }
        }
    }
    private fun showActions(row: CachedVideo) {
        val item = store.find(row.id) ?: return
        val ready = item.ready(store.root)
        val running = item.status == CacheStatus.QUEUED || item.status == CacheStatus.DOWNLOADING
        val items = listOf(if (ready) "播放缓存" else if (running) "暂停缓存" else "继续缓存", "删除缓存")
        AppPopup.singleChoice(this, item.title, items, 0) { index, _ ->
            window.decorView.post {
                if (index == 1) AppPopup.confirm(this, "删除缓存", "删除此视频和音轨，释放本机空间？", onPositive = {
                    VideoCacheService.send(this, VideoCacheService.DELETE, item.id)
                }) else if (ready) {
                    startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                        .putExtra(PlayerActivity.EXTRA_AID, item.aid ?: 0).putExtra(PlayerActivity.EXTRA_CID, item.cid)
                        .putExtra(PlayerActivity.EXTRA_EP_ID, item.epId ?: 0).putExtra("title", item.title)
                        .putExtra(PLAY_CACHE_ID, item.id))
                } else VideoCacheService.send(this, if (running) VideoCacheService.PAUSE else VideoCacheService.RESUME, item.id)
            }
        }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private class CacheAdapter(private val click: (CachedVideo) -> Unit) : ListAdapter<CachedVideo, CacheHolder>(
        object : DiffUtil.ItemCallback<CachedVideo>() {
            override fun areItemsTheSame(a: CachedVideo, b: CachedVideo) = a.id == b.id
            override fun areContentsTheSame(a: CachedVideo, b: CachedVideo) = a == b
        }) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CacheHolder {
            val text = TextView(parent.context).apply {
                isFocusable = true; isClickable = true; textSize = 17f
                val pad = (16 * resources.displayMetrics.density).toInt(); setPadding(pad, pad, pad, pad)
                setTextColor(ContextCompat.getColor(context, R.color.blbl_text))
                setBackgroundResource(R.drawable.bg_setting_entry)
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
            return CacheHolder(text)
        }
        override fun onBindViewHolder(holder: CacheHolder, position: Int) {
            val row = getItem(position)
            val state = "${row.status.label} · ${Formatter.formatFileSize(holder.text.context, row.bytes)}" +
                if (row.total > 0) " / ${Formatter.formatFileSize(holder.text.context, row.total)}" else ""
            holder.text.text = "${row.title} · ${blbl.cat3399.feature.settings.SettingsText.qnText(row.qn)}\n$state${if (row.error.isBlank()) "" else " · ${row.error}"}"
            holder.text.setOnClickListener { click(row) }
        }
    }
    private class CacheHolder(val text: TextView) : RecyclerView.ViewHolder(text)
    companion object {
        private const val ADD = "cache.add"
        const val PLAY_CACHE_ID = "play_cache_id"
        fun add(context: Context, card: VideoCard) {
            context.startActivity(Intent(context, VideoCacheActivity::class.java).putExtra(ADD, true)
                .putExtra("bvid", card.bvid).putExtra("aid", card.aid ?: 0).putExtra("cid", card.cid ?: 0)
                .putExtra("epId", card.epId ?: 0).putExtra("seasonId", card.seasonId ?: 0))
        }
        fun add(context: Context, bvid: String, aid: Long?, cid: Long?) {
            context.startActivity(Intent(context, VideoCacheActivity::class.java).putExtra(ADD, true)
                .putExtra("bvid", bvid).putExtra("aid", aid ?: 0).putExtra("cid", cid ?: 0))
        }
    }
}
