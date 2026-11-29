package blbl.cat3399.feature.cache

import blbl.cat3399.core.api.BiliApiSource
import blbl.cat3399.core.api.video.*
import org.json.JSONObject
import java.io.File

internal enum class CacheStatus(val label: String) {
    QUEUED("等待缓存"), DOWNLOADING("缓存中"), PAUSED("已暂停"), FAILED("未完成"), COMPLETE("已完成")
}

internal data class CachedVideo(
    val id: String, val owner: Long, val bvid: String, val aid: Long?, val cid: Long, val epId: Long?,
    val title: String, val qn: Int, val codecid: Int, val audioId: Int, val durationMs: Long,
    val videoInfo: VideoTrackInfo, val audioInfo: VideoTrackInfo,
    val status: CacheStatus = CacheStatus.QUEUED, val bytes: Long = 0, val total: Long = 0,
    val videoSize: Long = 0, val audioSize: Long = 0, val error: String = "",
) {
    fun directory(root: File) = File(root, id)
    fun videoFile(root: File) = File(directory(root), "video.m4s")
    fun audioFile(root: File) = File(directory(root), "audio.m4s")
    fun ready(root: File): Boolean = status == CacheStatus.COMPLETE && videoSize > 0 && audioSize > 0 &&
        videoFile(root).length() == videoSize && audioFile(root).length() == audioSize
    fun request() = VideoPlayRequest(kind = if (epId != null) VideoPlayKind.PGC else VideoPlayKind.UGC,
        bvid = bvid.takeIf { it.isNotBlank() }, aid = aid, cid = cid, epId = epId, qn = qn, fnval = 4048)
    fun stream(root: File) = VideoPlayStream(
        source = BiliApiSource.WEB, request = request(), durationMs = durationMs,
        dash = VideoDashStream(durationMs,
            listOf(VideoTrack(qn, codecid, listOf(videoFile(root).toURI().toString()), videoInfo, false)),
            listOf(AudioTrack(audioId, VideoAudioKind.NORMAL, listOf(audioFile(root).toURI().toString()), audioInfo))),
        progressive = emptyList(), supportFormats = listOf(VideoSupportFormat(qn, "本地缓存")),
        clipSegments = emptyList(), resume = null, vVoucher = null)
    fun detail() = VideoDetail(
        source = BiliApiSource.WEB, request = VideoDetailRequest(bvid, aid), aid = aid, bvid = bvid, cid = cid,
        title = title, description = "本地缓存", coverUrl = null, tabId = null, tabName = null, redirectUrl = null,
        owner = null, stat = VideoDetailStat(null, null, null, null, null, null), pubDateSec = null,
        durationSec = durationMs / 1000, dimension = null,
        pages = listOf(VideoDetailPage(cid, 1, title, (durationMs / 1000).toInt(), null)),
        ugcSeason = null, subtitles = emptyList(), upFollowed = null)

    fun json() = JSONObject().put("id", id).put("owner", owner).put("bvid", bvid).put("aid", aid)
        .put("cid", cid).put("epId", epId).put("title", title).put("qn", qn).put("codecid", codecid)
        .put("audioId", audioId).put("durationMs", durationMs).put("videoInfo", infoJson(videoInfo))
        .put("audioInfo", infoJson(audioInfo)).put("status", status.name).put("bytes", bytes).put("total", total)
        .put("videoSize", videoSize).put("audioSize", audioSize).put("error", error)

    companion object {
        fun fromJson(j: JSONObject): CachedVideo {
            val id = j.getString("id")
            require(id.matches(Regex("[a-f0-9-]{36}")))
            return CachedVideo(id, j.getLong("owner"), j.getString("bvid"), j.optLong("aid").takeIf { it > 0 },
                j.getLong("cid"), j.optLong("epId").takeIf { it > 0 }, j.getString("title"), j.getInt("qn"),
                j.getInt("codecid"), j.getInt("audioId"), j.getLong("durationMs"),
                parseInfo(j.getJSONObject("videoInfo")), parseInfo(j.getJSONObject("audioInfo")),
                CacheStatus.valueOf(j.getString("status")), j.optLong("bytes"), j.optLong("total"),
                j.optLong("videoSize"), j.optLong("audioSize"), j.optString("error"))
        }
        private fun infoJson(i: VideoTrackInfo) = JSONObject().put("mimeType", i.mimeType).put("codecs", i.codecs)
            .put("bandwidth", i.bandwidth).put("width", i.width).put("height", i.height).put("frameRate", i.frameRate)
        private fun parseInfo(j: JSONObject) = VideoTrackInfo(
            j.optString("mimeType").takeIf { it.isNotBlank() }, j.optString("codecs").takeIf { it.isNotBlank() },
            j.optLong("bandwidth").takeIf { it > 0 }, j.optInt("width").takeIf { it > 0 },
            j.optInt("height").takeIf { it > 0 }, j.optString("frameRate").takeIf { it.isNotBlank() }, null)
    }
}
