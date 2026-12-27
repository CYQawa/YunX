/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.yunx.app.data.network.video

import com.yunx.app.R
import com.yunx.app.data.download.DownloadPathPolicy
import com.yunx.app.util.AppStrings
import com.yunx.app.util.DiagnosticLog
import org.json.JSONObject

/**
 * 哔哩哔哩视频解析：**单文件低清**（`fnval=1` 的 durl 直链）。
 *
 * 数据来源（都是公开的 web 接口，未登录也能用）：
 * 1. `x/web-interface/view` 取 bvid/aid/cid/标题/作者/封面/时长；
 * 2. `x/player/playurl?fnval=1&platform=html5&high_quality=1` 取**单文件** `durl[0]`。
 *
 * ★ 为什么刻意用 `fnval=1` 而不是默认的 DASH：DASH 是音视频**分离**的两路流，需要 ffmpeg 或
 *   自研 mux 才能合并成一个可播放文件，Android 侧没有这个能力（参考实现靠 ffmpeg）。
 *   `fnval=1` 换来的是「能直接下载播放」的单个 mp4/flv，代价是清晰度偏低（未登录尤其明显）。
 *   DASH 合并留作 TODO：等有了 Android 侧的 mux 方案再开高清。
 *
 * ★ 已知限制：
 * - 只解析**第一个分P**（多 P 视频后续可按 `pages[]` 展开）；
 * - 番剧/课程（`bangumi/play`、`cheese/play`）不在识别范围内，需要完全不同的接口与登录态；
 * - 若 B 站把 `playurl` 也改成必须 WBI 签名，此接口需要换成带签名版本（见 Agent.md 的 TODO）。
 */
object BilibiliParser : VideoParser {

    override val platform: VideoPlatform = VideoPlatform.BILIBILI

    private const val VIEW_URL = "https://api.bilibili.com/x/web-interface/view"
    private const val PLAY_URL = "https://api.bilibili.com/x/player/playurl"
    private const val NAV_URL = "https://api.bilibili.com/x/web-interface/nav"
    private const val PLAYER_V2_URL = "https://api.bilibili.com/x/player/v2"

    /** 页面/接口请求头：Referer 必须是 bilibili.com，否则会被风控挡 */
    private fun apiHeaders(cookie: String): Map<String, String> = buildMap {
        put("User-Agent", VideoHttp.UA_CHROME)
        put("Referer", "https://www.bilibili.com/")
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    /**
     * 下载直链的请求头。
     *
     * ★ 必须带 `Referer`：B 站 CDN（upos-*.bilivideo.com）会校验来源，缺了直接 403；
     *   带 Cookie 则是为了让登录用户拿到更高清晰度（未登录会退到最低档）。
     */
    private fun mediaHeaders(cookie: String): Map<String, String> = buildMap {
        put("User-Agent", VideoHttp.UA_CHROME)
        put("Referer", "https://www.bilibili.com/")
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    /**
     * 登录态校验：`nav` 接口顺带返回用户名，可以直接作为昵称存下来。
     *
     * ★ `isLogin` 是 JSON 布尔值（`"isLogin":true`），必须用 `optBoolean` 读：
     *   Android 的 org.json 不会把 Boolean 转成 int，`optInt("isLogin")` 恒得 0，
     *   会让所有合法 Cookie 都被判「校验不通过」（网页登录与手动填写一起失败）。
     */
    override suspend fun validateCookie(cookie: String): String? {
        if (cookie.isBlank()) return null
        val json = runCatching {
            VideoHttp.getJson(
                NAV_URL,
                apiHeaders(cookie),
                AppStrings.get(R.string.em_what_bili_cookie)
            )
        }.getOrNull()
            ?: return null
        val data = json.optJSONObject("data") ?: return null
        if (!data.optBoolean("isLogin")) return null
        return data.optString("uname")
    }

    override suspend fun parse(link: DetectedVideoLink, cookie: String): VideoParseResult {
        // 诊断：1080P 及以上需要登录态，先记下这次到底带没带 Cookie
        DiagnosticLog.warn(
            DiagnosticLog.NETWORK, "bili_parse",
            "id=${link.id} cookie=${cookie.length}B sessdata=${cookie.contains("SESSDATA")}"
        )
        val viewUrl = if (link.id.startsWith("BV", ignoreCase = true)) {
            "$VIEW_URL?bvid=${link.id}"
        } else {
            "$VIEW_URL?aid=${link.id.removePrefix("av")}"
        }
        val view = VideoHttp.getJson(viewUrl, apiHeaders(cookie), AppStrings.get(R.string.em_what_bili_video))
        if (view.optInt("code") != 0) {
            throw VideoParseException(
                VideoParseErrorKind.NOT_FOUND,
                AppStrings.get(
                    R.string.em_bili_api_error,
                    view.optInt("code"),
                    view.optString("message")
                )
            )
        }
        val data = view.optJSONObject("data")
            ?: throw VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                AppStrings.get(R.string.em_bili_missing_data)
            )

        val bvid = data.optString("bvid")
        if (bvid.isBlank()) {
            throw VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                AppStrings.get(R.string.em_bili_missing_ids)
            )
        }

        // 分 P（多 P 视频）：pages[] 里每一页有独立 cid，必须逐页取流；单 P 视频用顶层 cid
        val parts = ArrayList<BiliPart>()
        data.optJSONArray("pages")?.let { pages ->
            for (i in 0 until pages.length()) {
                val o = pages.optJSONObject(i) ?: continue
                val cid = o.optLong("cid")
                if (cid > 0L) parts += BiliPart(o.optInt("page", i + 1), cid, o.optString("part"))
            }
        }
        if (parts.isEmpty()) {
            val cid = data.optLong("cid")
            if (cid > 0L) parts += BiliPart(1, cid, "")
        }
        if (parts.isEmpty()) {
            throw VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                AppStrings.get(R.string.em_bili_missing_ids)
            )
        }

        val title = data.optString("title")
        val fileBase = fileNameBase(title, "bilibili_$bvid")
        val medias = ArrayList<VideoMedia>(parts.size)
        val failedParts = ArrayList<String>()
        var firstError: String? = null

        for (part in parts) {
            val suffix = if (parts.size > 1) {
                val partName = com.yunx.app.data.download.DownloadPathPolicy
                    .sanitizeName(part.part).take(24)
                "_P" + part.page + (if (partName.isNotBlank()) "_" + partName else "")
            } else ""
            val media: VideoMedia? = try {
                // ① 已登录才试 DASH 高清（匿名 DASH 往往也是最低清，不值得多一条合轨链路）
                val dash = if (cookie.isNotBlank()) dashQuality(bvid, part.cid, cookie) else null
                if (dash != null) {
                    VideoMedia(
                        url = dash.videoUrl,
                        kind = VideoMediaKind.VIDEO,
                        fileName = fileBase + suffix + ".mp4",
                        headers = mediaHeaders(cookie),
                        quality = AppStrings.get(R.string.em_quality_dash, qualityLabel(dash.quality)),
                        audioUrl = dash.audioUrl,
                        audioHeaders = mediaHeaders(cookie)
                    )
                } else {
                    // ② 退回单文件 durl（未登录 / DASH 不可用）
                    durlMedia(bvid, part.cid, cookie, fileBase + suffix)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 某一 P 失败不拖垮整条：记录原因，继续解析其余 P；全失败时把第一个原因报给用户
                if (firstError == null) firstError = e.message?.takeIf { it.isNotBlank() }
                    ?: e.javaClass.simpleName
                null
            }
            if (media != null) {
                // 字幕只在登录态下才有（匿名 player/v2 返回空列表），和 DASH 一样不必白跑一次请求
                val subtitles = if (cookie.isNotBlank()) fetchSubtitles(bvid, part.cid, cookie) else emptyList()
                medias += if (subtitles.isEmpty()) media else media.copy(subtitles = subtitles)
            } else {
                failedParts += "P" + part.page
            }
        }

        if (medias.isEmpty()) {
            throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(
                    R.string.em_bili_no_stream,
                    0,
                    firstError ?: failedParts.joinToString(",")
                )
            )
        }

        return buildResult(data = data, bvid = bvid, medias = medias)
    }

    /** 单文件 durl 兜底：取第一段直链；取不到时抛带原因的异常（多 P 时由调用方跳过该 P） */
    private suspend fun durlMedia(
        bvid: String,
        cid: Long,
        cookie: String,
        fileBase: String
    ): VideoMedia {
        val play = VideoHttp.getJson(
            "$PLAY_URL?bvid=$bvid&cid=$cid&qn=80&fnval=1&fnver=0&fourk=1&platform=html5&high_quality=1",
            apiHeaders(cookie),
            AppStrings.get(R.string.em_what_bili_playurl)
        )
        val playData = play.optJSONObject("data")
            ?: throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(R.string.em_bili_no_stream, play.optInt("code"), play.optString("message"))
            )
        val durl = playData.optJSONArray("durl")
        if (durl == null || durl.length() == 0) {
            throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(R.string.em_bili_no_stream, play.optInt("code"), play.optString("message"))
            )
        }
        val first = durl.optJSONObject(0)
            ?: throw VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                AppStrings.get(R.string.em_bili_durl_empty)
            )
        val url = first.optString("url")
        if (url.isBlank()) {
            throw VideoParseException(
                VideoParseErrorKind.BLOCKED,
                AppStrings.get(R.string.em_bili_url_empty)
            )
        }
        return VideoMedia(
            url = httpsUrl(url),
            kind = VideoMediaKind.VIDEO,
            fileName = fileBase + ".mp4",
            size = first.optLong("size", -1L),
            headers = mediaHeaders(cookie),
            quality = qualityLabel(playData.optInt("quality"))
        )
    }

    /**
     * 取某个分 P 的可下载字幕列表（B 站 `player/v2` 接口）。
     *
     * ★ 必须携带登录态 Cookie：B 站的 CC 字幕与 AI 字幕都只对登录用户下发，匿名请求返回空数组。
     *   这里任何失败（超时、风控、字段缺失）都**静默降级为空列表**——字幕只是附加资源，
     *   不能因为字幕接口挂了就把整个视频解析判死。
     * ★ `subtitle_url` 常是协议相对地址（`//i0.hdslb.com/...`），用 [httpsUrl] 补全。
     */
    private suspend fun fetchSubtitles(bvid: String, cid: Long, cookie: String): List<VideoSubtitle> {
        val json = runCatching {
            VideoHttp.getJson(
                "$PLAYER_V2_URL?bvid=$bvid&cid=$cid",
                apiHeaders(cookie),
                AppStrings.get(R.string.em_what_bili_subtitle)
            )
        }.getOrNull() ?: return emptyList()
        val list = json.optJSONObject("data")
            ?.optJSONObject("subtitle")
            ?.optJSONArray("subtitles")
            ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val item = list.optJSONObject(i) ?: return@mapNotNull null
            val url = httpsUrl(item.optString("subtitle_url"))
            if (url.isBlank()) return@mapNotNull null
            val language = item.optString("lan").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            val label = item.optString("lan_doc").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            VideoSubtitle(
                language = language,
                label = label.ifBlank { language },
                url = url
            )
        }
    }

    /** 组装解析结果（DASH 与单文件两条路径共用，避免字段各写一遍） */
    private fun buildResult(data: JSONObject, bvid: String, medias: List<VideoMedia>): VideoParseResult =
        VideoParseResult(
            platform = platform,
            title = data.optString("title"),
            author = data.optJSONObject("owner")?.optString("name").orEmpty(),
            authorId = data.optJSONObject("owner")?.optLong("mid", 0L)?.takeIf { it > 0L }?.toString().orEmpty(),
            avatar = data.optJSONObject("owner")?.optString("face").orEmpty(),
            cover = httpsUrl(data.optString("pic")),
            text = data.optString("desc"),
            timestampSeconds = data.optLong("pubdate"),
            url = "https://www.bilibili.com/video/$bvid",
            medias = medias
        )

    /** 一个分 P：页码 / cid / 分 P 标题 */
    private data class BiliPart(val page: Int, val cid: Long, val part: String)

    /** DASH 分轨直链（视频轨 + 音轨 + 清晰度编号） */
    private data class DashStream(val videoUrl: String, val audioUrl: String, val quality: Int)

    /**
     * 取 DASH 分轨直链：视频轨取清晰度最高的一路、音轨取码率最高的一路。
     *
     * ★ `fnval=4048` 是「DASH + HDR + 4K + 杜比」的组合位；`qn=120` 表示「能给多高给多高」，
     *   实际返回哪几档由账号权限与版权决定。任何一步不对（没有 dash 字段、两轨缺一）
     *   都返回 null，由调用方退回单文件路径 —— 宁可低清可用，也不要在这里抛错。
     */
    private suspend fun dashQuality(bvid: String, cid: Long, cookie: String): DashStream? {
        val json = runCatching {
            VideoHttp.getJson(
                "$PLAY_URL?bvid=$bvid&cid=$cid&qn=120&fnval=4048&fnver=0&fourk=1",
                apiHeaders(cookie),
                AppStrings.get(R.string.em_what_bili_dash)
            )
        }.getOrNull() ?: run {
            // 诊断：DASH 请求本身失败（超时/风控）时用户只会看到 720P，日志里要能看出是这一步没成
            DiagnosticLog.warn(
                DiagnosticLog.NETWORK,
                "bili_dash_unavailable",
                "DASH 请求失败，退回单文件：bvid=$bvid cid=$cid"
            )
            return null
        }
        val dash = json.optJSONObject("data")?.optJSONObject("dash") ?: run {
            DiagnosticLog.warn(
                DiagnosticLog.NETWORK,
                "bili_dash_unavailable",
                "DASH 响应没有 dash 字段：code=${json.optInt("code")} message=${json.optString("message")}"
            )
            return null
        }
        val videos = dash.optJSONArray("video") ?: return null
        val audios = dash.optJSONArray("audio") ?: return null

        // 数组通常已按清晰度降序，但显式比较更稳（不同端返回顺序不一致过）
        val videoTracks = (0 until videos.length()).mapNotNull { videos.optJSONObject(it)?.toDashTrack() }
        val audioTracks = (0 until audios.length()).mapNotNull { audios.optJSONObject(it)?.toDashTrack() }

        // ★ 杜比视界的视频轨封不进 MP4（mime `video/dolby-vision`，写轨阶段 `csd0 too small`），
        //   杜比全景声 / FLAC 音轨同样不行。解析层直接跳过，宁可降一档，也别下完再失败。
        val bestVideo = BilibiliDashRules.pickVideo(videoTracks)
        if (bestVideo == null) {
            DiagnosticLog.warn(
                DiagnosticLog.NETWORK,
                "bili_dash_dolby_only",
                "DASH 只有杜比视界视频轨（id=${videoTracks.joinToString(",") { it.id.toString() }}），" +
                    "系统封装器封不进 MP4，退回单文件路径"
            )
            return null
        }
        val bestAudio = BilibiliDashRules.pickAudio(audioTracks) ?: return null
        // 诊断：登录态下最高档不足 1080P（id 80）时把全部轨道打出来 —— 「原版能 1080P、这里只有 720P」
        // 到底是账号权限、还是接口没给，看这一行就知道
        if (bestVideo.id < 80) {
            DiagnosticLog.warn(
                DiagnosticLog.NETWORK,
                "bili_dash_low",
                "最高只拿到 id=${bestVideo.id}，全部视频轨=" +
                    videoTracks.joinToString("|") { "${it.id}:${it.codecs.ifBlank { "?" }}" } +
                    "，音频轨=" + audioTracks.joinToString("|") { "${it.id}:${it.codecs.ifBlank { "?" }}" }
            )
        }
        DiagnosticLog.warn(
            DiagnosticLog.NETWORK,
            "bili_dash_pick",
            "video id=${bestVideo.id} codecs=${bestVideo.codecs.ifBlank { "unknown" }} " +
                "audio id=${bestAudio.id} codecs=${bestAudio.codecs.ifBlank { "unknown" }} " +
                "（可选 ${videoTracks.size} 路视频 / ${audioTracks.size} 路音频）"
        )

        val videoUrl = bestVideo.url.takeIf { it.isNotBlank() } ?: return null
        val audioUrl = bestAudio.url.takeIf { it.isNotBlank() } ?: return null
        return DashStream(videoUrl = videoUrl, audioUrl = audioUrl, quality = bestVideo.id)
    }

    /** DASH 单路流 → 挑选规则用的纯数据（地址已在 [dashUrl] 里取过 https） */
    private fun JSONObject.toDashTrack(): DashTrack? {
        val url = dashUrl() ?: return null
        val codecs = optString("codecs").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val mime = (optString("mimeType").takeIf { it.isNotBlank() && it != "null" }
            ?: optString("mime_type").takeIf { it.isNotBlank() && it != "null" }).orEmpty()
        return DashTrack(id = optInt("id"), codecs = codecs, mime = mime, url = url)
    }

    private fun JSONObject.dashUrl(): String? =
        (optString("baseUrl").takeIf { it.isNotBlank() } ?: optString("base_url"))
            .takeIf { it.isNotBlank() && it != "null" }
            ?.let { httpsUrl(it) }

    /** B站清晰度编号 → 展示文案（只列常见的几档，其余原样显示编号） */
    private fun qualityLabel(qn: Int): String = when (qn) {
        6, 7 -> "240P"
        16 -> "360P"
        32 -> "480P"
        64 -> "720P"
        74 -> "720P60"
        80 -> "1080P"
        112 -> "1080P+"
        116 -> "1080P60"
        120 -> "4K"
        else -> if (qn > 0) AppStrings.get(R.string.em_quality_number, qn) else ""
    }

    /** 接口偶尔给 `//` 开头的协议相对地址 */
    private fun httpsUrl(url: String): String = when {
        url.isBlank() -> ""
        url.startsWith("//") -> "https:$url"
        else -> url
    }

    /** 文件名：标题清洗后截断，标题为空时用兜底名 */
    private fun fileNameBase(title: String, fallback: String): String {
        val cleaned = DownloadPathPolicy.sanitizeName(title).take(80)
        return cleaned.ifBlank { fallback }
    }
}
