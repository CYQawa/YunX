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
import com.yunx.app.data.network.HttpClients
import com.yunx.app.util.AppStrings
import com.yunx.app.util.DiagnosticLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.Collections

/**
 * 抖音解析器（视频 + 图文/图集）——**纯 HTTP，手机版解析逻辑**。
 *
 * 解析链与工作区里的手机版抖音下载器（`projects/douyin-android` 的 `DouyinParser.java`、
 * `projects/douyin-parse/douyin_parse.py`）保持一致，共四源兜底，按顺序试，第一个拿到作品就收：
 *
 * 1. **分享页**：`https://www.iesdouyin.com/share/{video|note}/{id}/`（移动端 UA）；
 * 2. **分享页（标准形态）**：同上去掉/补上尾斜杠后的规范地址（实测带尾斜杠才稳定给数据，
 *    见 2026-12-04 复核记录）；
 * 3. **桌面播放页**：`https://www.douyin.com/video/{id}`（桌面 UA）；
 * 4. **老 iteminfo 接口**：`https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids={id}`。
 *
 * 取数手法：
 * - 页面里的 `window._ROUTER_DATA` 用 **`JSONTokener`** 容错解析（只读到第一个完整 JSON 值，
 *   后面跟着 `</script>` 或别的脚本都能忍），再**深度优先搜索**整棵 JSON 树找作品对象
 *   （判据：有 `aweme_id`，且带 `video` 或 `images`）。**不再写死**
 *   `loaderData["video_(id)/page"]["videoInfoRes"]["item_list"]` 这条路径 —— 实测作品对象所在
 *   层级会随页面版本变化，写死路径正是旧实现「一直报无法识别」的根因之一。
 * - 拿不到 JSON 时先判定风控页（验证码/安全验证/访问过于频繁），再退一步**扫描页面内直链**
 *   （`douyinvod.com` / `/aweme/v1/play` / `.mp4`），仍能拿回一条可下载地址。
 * - 直链按 `play_addr` → `bit_rate[]` → `play_addr_h264` → `play_addr_265` → `download_addr`
 *   的顺序收集，`playwm` 统一换成 `play` 去水印；一条都没有时用 `play_addr.uri` 拼
 *   `aweme/v1/play?video_id=…` 兜底。
 *
 * 与旧实现的差别（除了解析链本身）：
 * - 不再依赖匿名 `ttwid` 注册（那条接口现在返回 `parse params fail`，注册了也没用）；
 * - 请求会**顺带把服务端下发的 Cookie 记进进程内 Cookie 罐**，下一次请求带上（部分页面会校验）；
 * - 媒体直链请求头换成**抖音 App UA**（`UA_APP`），与手机版下载器一致 —— CDN 对浏览器 UA
 *   常常返回 403，这是「解析出来了却下载失败」的常见原因；
 * - 隐藏 WebView 那条老路线**保留为最后兜底**（纯 HTTP 全部拿不到时才会走，耗时 40s 上下），
 *   主路线不再碰它。
 *
 * 是否需要登录：不需要，也不使用账号 Cookie（只在有账号 Cookie 时附带，不影响匿名解析）。
 *
 * 已知限制：
 * 1. `slides`（幻灯片）仍按 `video` 打开，抖音会自己 302 到真正形态；
 * 2. 文件大小靠一次 `Range: bytes=0-1` 探测拿到；探测失败时给 -1（界面显示未知大小，
 *    下载器会退化成单连接，功能不受影响）。
 */
object DouyinParser : VideoParser {

    override val platform: VideoPlatform = VideoPlatform.DOUYIN

    // ------------------------------------------------------------------ UA / 接口

    /** 移动端 WebView UA：分享页在这套 UA 下走「手机版 SSR」分支，返回带作品数据 */
    private const val UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 13; Pixel 6 Build/TQ3A.230805.001; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/126.0.0.0 Mobile Safari/537.36"

    /** 桌面 UA：`www.douyin.com/video/<id>` 这条源要桌面 UA 才给 SSR */
    private const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/126.0.0.0 Safari/537.36"

    /**
     * 抖音 App UA —— **媒体直链的请求头**。
     *
     * 手机版下载器实测：CDN 对浏览器 UA 常返回 403，换成 App UA 才能稳定拿到字节。
     * 这个字符串不是标准 UA 语法，但 OkHttp 允许任意头值，CDN 也只做子串判断。
     */
    private const val UA_APP =
        "com.ss.android.ugc.aweme/300904 (Linux; U; Android 13; zh_CN; " +
            "Pixel 6; Build/TQ3A.230805.001; Cronet/58.0.2991.0)"

    private const val API_ITEM_INFO = "https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids="
    private const val REFERER_WEB = "https://www.douyin.com/"
    private const val REFERER_IES = "https://www.iesdouyin.com/"

    /** 动图 video 节点里地址字段的优先级（H.264 兼容性最好，iOS 相册对 H.265 支持参差） */
    private val VIDEO_ADDRESS_KEYS = listOf(
        "play_addr_h264", "playAddrH264",
        "play_addr_256", "playAddr256",
        "play_addr", "playAddr",
        "play_api", "playApi",
        "download_addr", "downloadAddr"
    )

    /**
     * 音频地址的特征片段：抖音的 BGM 走 `/ies-music/` 前缀，文件本身是 mp3/m4a；录屏转出的 aac 也算。
     * 动图地址过滤与 BGM 识别共用这一份，免得两处关键字不同步。
     */
    private val AUDIO_MARKS = listOf(".mp3", ".m4a", ".aac", "ies-music")

    // ------------------------------------------------------------------ 正则

    /** 短链（仓库层一般已经展开过，这里再兜一次，防止上层没展开/展开失败） */
    private val P_SHORT = Regex("""https?://v\.douyin\.com/[A-Za-z0-9_\-]+/?""")

    /** 作品页 / 分享页里的作品 id */
    private val P_PAGE = Regex("""https?://(?:www\.)?(?:iesdouyin|douyin)\.com/(?:share/)?(?:video|note)/(\d{6,25})""")

    /** PC 版弹层分享：`…/user/self?modal_id=<id>`、`…/jingxuan?modal_id=<id>` */
    private val P_MODAL = Regex("""[?&]modal_id=(\d{6,25})""")

    private val P_ID = Regex("""(?:video|note)/(\d{6,25})""")
    private val P_BARE_ID = Regex("""^\s*(\d{15,25})\s*$""")

    /** 从原始链接里还原分享页类型（识别层把 video/note/slides 都压成了 kind=video） */
    private val TYPE_REGEX = Regex("""/(?:share/)?(video|note|slides)/""")

    /** 内嵌数据变量（`window._ROUTER_DATA = {...}`） */
    private val P_ROUTER = Regex("""window\._ROUTER_DATA\s*=\s*""")

    /** 页面内直链扫描用：HTTP(S) 地址 */
    private val P_ANY_URL = Regex("""https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""")

    /** 页面标题（直链扫描兜底时拿来当文件名） */
    private val P_TITLE = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    /** 风控页特征（命中即判定被拦，提示用户稍后重试而不是「无法识别」） */
    private val RISK_MARKERS = listOf("验证码", "captcha", "安全验证", "访问过于频繁")

    /** 内容区间 `bytes 0-1/12345` 里的总长度 */
    private val CONTENT_RANGE_TOTAL_REGEX = Regex("""/(\d+)\s*$""")

    /**
     * 进程内 Cookie 罐（`name → value`）。
     *
     * 抖音的分享页/接口会在 `Set-Cookie` 里下发匿名标识（`ttwid`、`odin_tt` 等）。手机版实现
     * 每个请求都把上次收到的 Cookie 带上，这里照做 —— 有些页面首次不给数据、带 Cookie 第二次
     * 才给。并发下同名相互覆盖最坏只是丢一枚匿名 Cookie，无副作用，故用同步包装而非加锁。
     *
     * 只存匿名值，**不落库、不上报**（账号 Cookie 每次从参数传入，用完即弃）。
     */
    private val cookieJar: MutableMap<String, String> = Collections.synchronizedMap(LinkedHashMap())

    // ------------------------------------------------------------------ 入口

    /**
     * 手机版解析链：短链跟随 → 四源依次尝试 → 拼装结果；全失败再退到隐藏 WebView。
     *
     * 纯 HTTP 全部失败时把最后一次失败原因留到兜底之后再抛，这样错误提示仍然是
     * 「被风控 / 作品不存在 / 解析失败」，而不是笼统的「无法识别」。
     */
    override suspend fun parse(link: DetectedVideoLink, cookie: String): VideoParseResult {
        // 手机版链路上的异常不上抛：短链跟随失败、页面超时都属于「纯 HTTP 这条路走不通」，
        // 此时要保住旧实现的能力，让下面的 WebView 再跑一遍；否则用户拿到的就是一句失败提示，
        // 而屏幕上的页面其实是可以播的。
        var failure: VideoParseException? = null
        try {
            val target = resolveLink(link)
            val outcome = fetchMobileWork(target, cookie)
            outcome.work?.let { return buildFromWork(target, enrichNote(link, target, it)) }
            failure = outcome.failure
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: VideoParseException) {
            failure = e
        } catch (e: Exception) {
            failure = VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                e.message ?: AppStrings.get(R.string.em_douyin_parse_failed),
                e
            )
        }

        // 兜底（保留旧实现）：隐藏 WebView 把页面真跑一遍，从 DOM/详情响应里取直链。
        // 只有纯 HTTP 全线失败时才会走到这里，正常路径不会付这份 40s 的时间成本。
        fetchViaWebView(link)?.let { return buildFromWebView(link, it) }

        throw failure ?: VideoParseException(
            VideoParseErrorKind.UNKNOWN,
            AppStrings.get(R.string.em_douyin_parse_failed)
        )
    }

    // ------------------------------------------------------------------ 手机版解析链

    /** 已解析出的目标：作品 id、作品类型、跳转后的最终地址 */
    private data class Target(val id: String, val isNote: Boolean, val finalUrl: String)

    /** 一条可下载的直链候选（[label] 仅用于诊断与清晰度展示） */
    private data class Candidate(val url: String, val label: String)

    /** 从页面里取回的作品事实（视频/图文二选一，与手机版 `VideoInfo` 对应） */
    private data class Work(
        val id: String,
        val title: String,
        val author: String = "",
        /** 作者 uid（纯数字，取不到为空；用于详细命名的 @ID 段） */
        val authorId: String = "",
        val avatar: String = "",
        val cover: String = "",
        val desc: String = "",
        val createTime: Long = 0L,
        val images: List<String> = emptyList(),
        /** 与 [images] 一一对应的动图资源（Live Photo）；没有动图时是等长的空串 */
        val motions: List<String> = emptyList(),
        /** 图文作品的背景音乐（BGM）；视频作品的音轨就在视频里，不走这个字段 */
        val musicUrl: String = "",
        val videos: List<Candidate> = emptyList(),
        /** 源视频宽高：决定清晰度阶梯从哪一档开始（1080 的源就别去问 4k） */
        val width: Int = 0,
        val height: Int = 0
    )

    /** 一次解析链的结果：要么拿到作品，要么带上最后一次失败原因 */
    private data class MobileOutcome(val work: Work?, val failure: VideoParseException?)

    /** 一个待尝试的源：地址 + UA + Referer，与手机版的 `Source` 三元组一致 */
    /**
     * 一个待尝试的源：地址 + UA + Referer，与手机版的 `Source` 三元组一致。
     *
     * [attempts] 是该地址最多请求几次：分享页首次返回的往往是不带作品的壳页面（参考
     * [fetchMobileWork] 的说明），所以要允许重复请求，用首响下发的 Cookie 换到真正的数据。
     */
    private data class Source(
        val label: String,
        val url: String,
        val ua: String,
        val referer: String,
        val attempts: Int = 1
    )

    /** 页面响应（需要读最终地址：短链跟随后要从中抠作品 id） */
    private data class PageBody(val status: Int, val body: String, val finalUrl: String)

    /**
     * 把识别结果补齐成 [Target]：短链先跟一次跳转，从最终地址（或页面正文）里抠作品 id。
     *
     * 仓库层 `VideoParseRepository` 通常已经展开过短链；这里再兜一次是为了让解析器单独可用
     * （诊断日志里手工复现、以后别处直接复用它时不用另外接线）。
     */
    private suspend fun resolveLink(link: DetectedVideoLink): Target {
        var id = link.id
        var url = link.url
        if (id.isBlank() || P_SHORT.containsMatchIn(url)) {
            val page = runCatching { openPage(url, UA_MOBILE, REFERER_WEB, "") }.getOrNull()
            if (page != null) {
                url = page.finalUrl.ifBlank { url }
                id = firstId(page.finalUrl) ?: firstId(page.body) ?: id
            }
        }
        val finalId = id.ifBlank { firstId(url).orEmpty() }
        if (finalId.isBlank()) {
            throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(R.string.em_douyin_parse_failed)
            )
        }
        // `/slides/` 是图集/实况作品的分享路由：按 note 处理才能少撞一次分享页的壳页面
        // （实测 slides 路由首响只是 acrawler 挑战页，note 路由带上前一次的 Cookie 就能拿到作品）
        val isNote = url.contains("/note/") || url.contains("/slides/") ||
            link.url.contains("/note/") || link.url.contains("/slides/")
        return Target(finalId, isNote, url)
    }

    /**
     * 四源依次尝试，第一个拿到作品就返回；全部失败时返回带失败原因的 [MobileOutcome]。
     *
     * ★ 只在**数据不对**时换下一个源；被风控（403/验证码页）时也继续试（桌面页/接口可能放行），
     *   但会把它记成最终失败原因，这样四个源全被拦时用户看到的是「请稍后重试」。
     *
     * ★ 分享页要**重试**（见 [Source.attempts]）：实测同一地址首次返回的是不带 SSR 数据的
     *   壳页面（≈65 KB，正文里搜不到 aweme_id），它会顺手下发一个匿名 Cookie；带上这个 Cookie
     *   再请求，返回的才是带作品的页面（≈71 KB）。只打一次永远拿不到数据 —— 这正是旧实现
     *   「抖音解析没反应」的原因之一，所以这里按源允许重试，而不是换源。
     */
    private suspend fun fetchMobileWork(target: Target, cookie: String): MobileOutcome {
        var failure: VideoParseException? = null
        for (source in sourcesFor(target)) {
            for (attempt in 1..source.attempts) {
                try {
                    val page = openPage(source.url, source.ua, source.referer, cookie)
                    val body = page.body
                    val trimmed = body.trimStart()
                    val work = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                        fromJsonBody(trimmed)
                    } else {
                        fromHtml(body, target.id)
                    }
                    if (work != null) {
                        DiagnosticLog.warn(
                            DiagnosticLog.NETWORK,
                            "douyin_mobile_source",
                            "src=${source.label} attempt=$attempt bytes=${body.length} " +
                                "videos=${work.videos.size} images=${work.images.size}"
                        )
                        return MobileOutcome(work, null)
                    }
                    DiagnosticLog.warn(
                        DiagnosticLog.NETWORK,
                        "douyin_mobile_empty",
                        "src=${source.label} attempt=$attempt bytes=${body.length} final=${page.finalUrl}"
                    )
                } catch (e: VideoParseException) {
                    // 风控优先记：四个源全失败时它比「格式变了」更贴近用户能采取的动作
                    if (failure == null || e.kind == VideoParseErrorKind.BLOCKED) failure = e
                    DiagnosticLog.warn(
                        DiagnosticLog.NETWORK,
                        "douyin_mobile_failed",
                        "src=${source.label} attempt=$attempt kind=${e.kind} msg=${e.message}"
                    )
                    // 被拦/连不上时重试同一个地址没有意义，直接换下一个源
                    break
                }
                // 空页面才有必要再来一次：给 Cookie 生效留一点时间
                if (attempt < source.attempts) delay(400)
            }
        }
        return MobileOutcome(
            null,
            failure ?: VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                AppStrings.get(R.string.em_douyin_parse_failed)
            )
        )
    }

    /**
     * 源的顺序（与手机版 `parse()` 一致：分享页 → 分享页标准形态 → 桌面播放页 → iteminfo 接口）。
     *
     * 分享页优先是因为它给的是**无水印**的 `aweme/v1/play` 形态；桌面页/接口作为兜底。
     */
    private fun sourcesFor(target: Target): List<Source> {
        val type = if (target.isNote) "note" else "video"
        val canonical = "https://www.iesdouyin.com/share/$type/${target.id}/"
        val share = target.finalUrl.takeIf { it.contains("/share/") && firstId(it) != null } ?: canonical
        val sources = mutableListOf(Source("分享页", share, UA_MOBILE, REFERER_WEB, attempts = 3))
        if (canonical != share) {
            sources += Source("分享页(标准)", canonical, UA_MOBILE, REFERER_WEB, attempts = 3)
        }
        sources += Source("桌面播放页", "https://www.douyin.com/video/${target.id}", UA_DESKTOP, REFERER_WEB)
        sources += Source("iteminfo 接口", API_ITEM_INFO + target.id, UA_MOBILE, REFERER_IES)
        return sources
    }

    /**
     * 图文作品补一次「电脑界面」：分享页通常只给静图与配乐，**会动的那一半**（3 秒视频）只在
     * PC 版详情页里挂得出来（实测同一条作品在 douyin.com 上是「图片 + 视频 + 音乐」三份资源）。
     *
     * 命中条件刻意收窄：只有图文、且动图或配乐缺一项时才跑 —— 这一跑是个桌面 UA 的隐藏 WebView，
     * 冷启动 25–40 秒，绝不能落到普通视频作品的常规路径上。
     * 图片按顺序对齐：两张图片列表长度一致才采用页面给的动图，否则宁可保持「没有动图」，
     * 免得把别的图的视频配到这张上（多图轮播最容易出错）。
     */
    private suspend fun enrichNote(link: DetectedVideoLink, target: Target, work: Work): Work {
        if (work.images.isEmpty()) return work
        val hasMotion = work.motions.any { it.isNotBlank() }
        if (hasMotion && work.musicUrl.isNotBlank()) return work
        // 只补「明显没解析全」的情况：HTTP 只拿到一张图（就是反馈里的「只有封面 + 音频」）。
        // 正常的 30 张图图集缺动图是数据源本身就没有，再开一次 WebView 只会白等 25–40 秒。
        if (work.images.size > 1) return work
        val payload = fetchViaWebView(link) ?: return work
        val motions = when {
            hasMotion -> work.motions
            payload.images.size == work.images.size && payload.motions.size == work.images.size ->
                payload.motions
            else -> work.motions
        }
        val music = work.musicUrl.ifBlank { payload.music }
        DiagnosticLog.warn(
            DiagnosticLog.NETWORK,
            "douyin_note_enrich",
            "电脑界面补全：id=${target.id} images=${work.images.size} " +
                "motions=${motions.count { it.isNotBlank() }} music=${music.isNotBlank()}"
        )
        return work.copy(motions = motions, musicUrl = music)
    }

    /** JSON 形态的源（iteminfo 接口 / 某些重定向后的分享页会直接回 JSON） */
    private fun fromJsonBody(body: String): Work? {
        val value = runCatching { JSONTokener(body).nextValue() }.getOrNull() ?: return null
        val item = findItem(value, 0) ?: return null
        return buildWork(item)
    }

    /**
     * HTML 形态的源：`window._ROUTER_DATA` 容错解析 → 深度找作品；找不到再看风控页、最后扫直链。
     */
    private fun fromHtml(html: String, expectedId: String): Work? {
        val router = P_ROUTER.find(html)
        if (router != null) {
            val value = runCatching { JSONTokener(html.substring(router.range.last + 1)).nextValue() }.getOrNull()
            val item = value?.let { findItem(it, 0) }
            if (item != null) return buildWork(item)
        }
        if (looksRisky(html)) {
            throw VideoParseException(
                VideoParseErrorKind.BLOCKED,
                AppStrings.get(R.string.em_parse_blocked)
            )
        }
        // 页面里没给结构化数据、但不是风控页：退一步直接扫直链（旧实现只认固定 JSON 路径，
        // 页面结构一变就彻底失败；手机版这条兜底能救回一部分）。
        return scanDirectUrl(html, expectedId)
    }

    /**
     * 深度优先找作品对象：**不依赖固定层级**。
     *
     * 判据与手机版一致：节点带 `aweme_id`（或同时带 `video` 与 `desc`），且带 `video` 或 `images`。
     * 深度上限 14、数组最多看前 200 项 —— 抖音的 `_ROUTER_DATA` 页面已知最深 12 层左右，
     * 留两层的余量；设上限是为了防止异常页面把遍历炸成指数级（递归里每层都可能遇到大数组）。
     */
    private fun findItem(node: Any?, depth: Int): JSONObject? {
        if (node == null || depth > 14) return null
        when (node) {
            is JSONObject -> {
                val video = node.optJSONObject("video")
                val images = node.optJSONArray("images")
                val hasId = !node.isNull("aweme_id") || !node.isNull("awemeId")
                val hasDesc = !node.isNull("desc") || !node.isNull("preview_title")
                if ((hasId || (video != null && hasDesc)) && (video != null || images != null)) return node
                val keys = node.keys()
                while (keys.hasNext()) {
                    val child = node.opt(keys.next())
                    if (child is JSONObject || child is JSONArray) {
                        findItem(child, depth + 1)?.let { return it }
                    }
                }
            }

            is JSONArray -> {
                val count = minOf(node.length(), 200)
                for (i in 0 until count) {
                    val child = node.opt(i)
                    if (child is JSONObject || child is JSONArray) {
                        findItem(child, depth + 1)?.let { return it }
                    }
                }
            }
        }
        return null
    }

    /**
     * 把作品 JSON 拼成 [Work]：视频按清晰度收集直链，图文收集原图与动图。
     *
     * 直链顺序即优先级（第一个会作为默认下载地址），与手机版 `buildInfo` 一致。
     */
    private fun buildWork(item: JSONObject): Work? {
        val video = item.optJSONObject("video")
        val images = imagesOf(item)
        val candidates = LinkedHashMap<String, Candidate>()

        if (video != null) {
            addAddr(candidates, video.optObjectAny("play_addr", "playAddr"), "默认")
            val bitRates = video.optArrayAny("bit_rate", "bitRate")
            if (bitRates != null) {
                for (i in 0 until bitRates.length()) {
                    val rate = bitRates.optJSONObject(i) ?: continue
                    val label = rate.optStringAny("gear_name", "gearName").ifBlank { "清晰度${i + 1}" }
                    addAddr(candidates, rate.optObjectAny("play_addr", "playAddr"), label)
                }
            }
            addAddr(candidates, video.optObjectAny("play_addr_h264", "playAddrH264"), "H.264")
            addAddr(candidates, video.optObjectAny("play_addr_265", "playAddr265"), "H.265")
            addAddr(candidates, video.optObjectAny("download_addr", "downloadAddr"), "下载地址")
            // 一条直链都没有、但有 uri：自己拼 play 端点（手机版同样的兜底）
            if (candidates.isEmpty()) {
                val uri = video.optObjectAny("play_addr", "playAddr")?.optStringAny("uri").orEmpty()
                if (uri.isNotBlank()) {
                    candidates[uri] = Candidate(
                        "https://aweme.snssdk.com/aweme/v1/play/?video_id=$uri&ratio=1080p&line=0",
                        "默认"
                    )
                }
            }
        }

        val imageUrls = mutableListOf<String>()
        val motions = mutableListOf<String>()
        if (images != null) {
            for (i in 0 until images.length()) {
                val image = images.optJSONObject(i) ?: continue
                val url = firstUrl(image) ?: continue
                imageUrls += url
                // 动图（实况图）的「会动的那一半」：各端点字段位置不一致，统一走 motionUrlOf
                motions += motionUrlOf(image).orEmpty()
            }
        }

        if (candidates.isEmpty() && imageUrls.isEmpty()) return null

        val author = item.optObjectAny("author")
        val desc = item.optStringAny("desc", "preview_title", "previewTitle")
        // 标题：优先 desc，没有再退页面给的 preview_title（两者都空时用 id 兜底，由文件名层处理）
        val title = desc.ifBlank { "douyin_" + item.optStringAny("aweme_id", "awemeId") }
        return Work(
            id = item.optStringAny("aweme_id", "awemeId"),
            title = title,
            author = author?.optStringAny("nickname").orEmpty(),
            // ★ 只用 uid（纯数字）。sec_uid 是 `MS4wLjABAAAA…` 这种长串，不是用户 ID，
            //   填进文件名只会得到一串看不懂的字符 —— 没有 uid 就整段省略。
            authorId = author?.optStringAny("uid").orEmpty(),
            // 参考实现优先 avatar_thumb，退化到 avatar_medium
            avatar = firstUrl(author?.optObjectAny("avatar_thumb", "avatar_medium")).orEmpty(),
            cover = pickCover(item, video),
            desc = desc,
            createTime = item.optLongAny("create_time", "createTime"),
            images = imageUrls,
            motions = motions,
            musicUrl = musicUrlOf(item, imageUrls, motions),
            videos = candidates.values.toList(),
            width = video?.optInt("width", 0) ?: 0,
            height = video?.optInt("height", 0) ?: 0
        )
    }

    /**
     * 取图文作品的背景音乐（BGM）直链。视频作品返回空串。
     *
     * ★ 只在**图文**上取：视频作品的音轨已经在视频里，再单列一条音乐只会让用户多下一份。
     * ★ 顶层 `video.play_addr` 在图文作品里常常就是这段 BGM（实测 uri 落在 ies-music-hj 目录下、后缀 mp3），
     *   所以优先 `music.play_url`，取不到再回看 `video` 里那条音频地址。
     * ★ 与动图同一条地址时丢弃：那条是「会动的那一半」，不是配乐。
     */
    private fun musicUrlOf(item: JSONObject, images: List<String>, motions: List<String>): String {
        if (images.isEmpty()) return ""
        val music = item.optObjectAny("music")
        val direct = firstUrl(music?.optObjectAny("play_url", "playUrl")).orEmpty()
        // 回看 video 里的音频地址：这里不能用 videoAddress（它专门**排除**音频），按同一组键自己挑一遍
        val fallback = if (direct.isBlank()) {
            item.optObjectAny("video")?.let { video ->
                VIDEO_ADDRESS_KEYS.firstNotNullOfOrNull { key ->
                    (firstUrl(video.optJSONObject(key)) ?: arraySrc(video.optJSONArray(key)))
                        ?.takeIf { isAudioAddress(it) }
                }
            }.orEmpty()
        } else {
            ""
        }
        val url = direct.ifBlank { fallback }
        if (url.isBlank() || motions.any { it == url }) return ""
        return url
    }

    /**
     * 找图片列表：绝大多数端点是 `item.images`；少数形态把整组图包在 `image_post_info` 里
     * （`item.image_post_info.images`）。返回 null 表示这条作品不是图文。
     */
    private fun imagesOf(item: JSONObject): JSONArray? =
        item.optArrayAny("images", "imageList")
            ?: item.optObjectAny("image_post_info", "imagePostInfo")
                ?.optArrayAny("images", "image_list", "imageList")

    /**
     * 取一张图对应的动图（实况图）直链；这张图不是实况图时返回 null。
     *
     * 字段位置在各端点上并不统一（实测遇到的形态 + 用户反馈过的形态都列在下面），所以逐个试：
     * 1. 网页/分享页接口：`images[].video.play_addr.url_list`（上游 PR #202 也是取这一处）；
     * 2. SSR 形态：`images[].video.playAddr` 是 `[{src: "..."}]` 数组，没有 `url_list`；
     * 3. 旧版本字段：地址直接挂在图片项上（`video_play_addr` / `video_download_addr`）；
     * 4. 嵌套形态：`images[].image_post_info.images[].video`、`images[].image_list[].video`。
     *
     * ★ 先在图片项这一层找，再下钻一层嵌套 —— 顺序不能反：有些作品两种形态同时存在，
     *   图片项上的 `video` 才是这张图自己的。
     */
    private fun motionUrlOf(image: JSONObject): String? {
        videoAddress(image.optObjectAny("video", "videoInfo"))?.let { return it }
        videoAddress(
            image.optObjectAny(
                "video_play_addr", "videoPlayAddr", "video_download_addr", "videoDownloadAddr"
            )
        )?.let { return it }
        for (entry in nestedImageEntries(image)) {
            videoAddress(entry.optObjectAny("video", "videoInfo"))?.let { return it }
            videoAddress(
                entry.optObjectAny(
                    "video_play_addr", "videoPlayAddr", "video_download_addr", "videoDownloadAddr"
                )
            )?.let { return it }
        }
        return null
    }

    /** 嵌套形态里的图片项（`image_post_info.images` / `image_list`），取不到时是空列表 */
    private fun nestedImageEntries(image: JSONObject): List<JSONObject> {
        val entries = mutableListOf<JSONObject>()
        val holders = listOfNotNull(
            image.optJSONObject("image_post_info"),
            image.optJSONObject("imagePostInfo")
        )
        for (holder in holders) {
            val list = holder.optArrayAny("images", "image_list", "imageList") ?: continue
            for (i in 0 until list.length()) list.optJSONObject(i)?.let(entries::add)
        }
        for (key in listOf("image_list", "imageList")) {
            val list = image.optJSONArray(key) ?: continue
            for (i in 0 until list.length()) list.optJSONObject(i)?.let(entries::add)
        }
        return entries
    }

    /**
     * 从一个 video 节点里挑一条直链，按兼容性排序：H.264 → 256 档 → 默认 → 下载地址。
     *
     * 兼容两种形态：`{url_list: [...]}`（接口）与 `[{src: "..."}]`（网页 SSR）。
     * ★ 音频地址一律跳过：图文作品的顶层 `video` 是 BGM 的 mp3，混进来会下出一段音乐。
     */
    private fun videoAddress(node: JSONObject?): String? {
        if (node == null) return null
        for (key in VIDEO_ADDRESS_KEYS) {
            firstUrl(node.optJSONObject(key))?.let { if (isVideoAddress(it)) return it }
            arraySrc(node.optJSONArray(key))?.let { if (isVideoAddress(it)) return it }
        }
        return null
    }

    /** SSR 的 `playAddr: [{src: "..."}]` 形态 */
    private fun arraySrc(list: JSONArray?): String? {
        if (list == null) return null
        for (i in 0 until list.length()) {
            val entry = list.optJSONObject(i) ?: continue
            val src = entry.optStringAny("src", "url")
            if (src.isNotBlank()) return src
        }
        return null
    }

    /** 动图地址得是视频：BGM 的 mp3/m4a 和 `/ies-music/` 路径都不算 */
    private fun isVideoAddress(url: String): Boolean {
        if (url.lowercase().startsWith("http").not()) return false
        return isAudioAddress(url).not()
    }

    /** 音频地址：BGM 的 mp3/m4a/aac 与 `/ies-music/` 路径（抖音的音乐 CDN 全走这个前缀） */
    private fun isAudioAddress(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("http").not()) return false
        return AUDIO_MARKS.any { lower.contains(it) }
    }

    /** 把 `{url_list: [...]}` 形态的地址节点收进候选表（去重，保留第一次出现的顺序） */
    private fun addAddr(target: MutableMap<String, Candidate>, node: JSONObject?, label: String) {
        val urlList = node?.optArrayAny("url_list", "urlList") ?: return
        for (i in 0 until urlList.length()) {
            val raw = urlList.optString(i)
            if (raw.isBlank()) continue
            // playwm → play：抖音的水印版与无水印版只差这一处路径
            val url = raw.replace("playwm", "play")
            if (!target.containsKey(url)) target[url] = Candidate(url, label)
        }
    }

    /** 封面：cover → origin_cover → dynamic_cover（抖音三套字段不同端点上不一定都给） */
    private fun pickCover(item: JSONObject, video: JSONObject?): String {
        firstUrl(video?.optObjectAny("cover"))?.let { return it }
        firstUrl(video?.optObjectAny("origin_cover", "originCover"))?.let { return it }
        firstUrl(video?.optObjectAny("dynamic_cover", "dynamicCover"))?.let { return it }
        return firstUrl(item.optObjectAny("cover")).orEmpty()
    }

    /** 风控页判定：命中任一特征词即认为被拦（提示稍后重试，而不是「无法识别」） */
    private fun looksRisky(html: String): Boolean =
        RISK_MARKERS.any { html.contains(it, ignoreCase = true) }

    /**
     * 页面内直链扫描（最后一道兜底）。
     *
     * 抖音的 SSR 页面有时把直链写在别的脚本变量里，结构解析不到但地址是明文。做法与手机版
     * `scanDirectUrl` 一致：先反转义（`\/`、`\u002F`、`&amp;`），再挑「命中特征最多」的一条。
     */
    private fun scanDirectUrl(html: String, expectedId: String): Work? {
        val unescaped = html
            .replace("\\/", "/")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        var best: String? = null
        var bestScore = 0
        for (match in P_ANY_URL.findAll(unescaped)) {
            val url = match.value
            if (!looksLikeMedia(url)) continue
            val score = (if (url.contains("douyinvod.com")) 3 else 0) +
                (if (url.contains("/aweme/v1/play")) 2 else 0) +
                (if (url.contains(".mp4")) 1 else 0)
            if (score > bestScore) {
                bestScore = score
                best = url
            }
        }
        val url = best ?: return null
        val title = P_TITLE.find(html)?.groupValues?.getOrNull(1)?.trim()
            ?.replace("- 抖音", "")
            ?.replace("_抖音", "")
            ?.trim()
            .orEmpty()
        return Work(
            id = expectedId,
            title = title.ifBlank { "douyin_$expectedId" },
            videos = listOf(Candidate(url, "页面直链"))
        )
    }

    /** 直链特征：抖音视频域名 / play 端点 / mp4 文件；排除脚本、样式、图片与小切片的 m3u8 */
    private fun looksLikeMedia(url: String): Boolean {
        val lower = url.lowercase()
        val hit = lower.contains("douyinvod.com") || lower.contains("/aweme/v1/play") || lower.contains(".mp4")
        if (!hit) return false
        val excluded = listOf(".m3u8", ".blob", ".js", ".css", ".png", ".jpg", ".jpeg", ".webp", ".gif", "/obj/", "/static/")
        return excluded.none { lower.contains(it) }
    }

    /** 拼装解析结果：图文优先（有 images 就是图文，与手机版的互斥判断一致） */
    private suspend fun buildFromWork(target: Target, work: Work): VideoParseResult {
        val mediaHeaders = buildMediaHeaders()
        val base = safeTitle(work.title, "douyin_${target.id}")
        val medias = mutableListOf<VideoMedia>()
        if (work.images.isNotEmpty()) {
            work.images.forEachIndexed { index, url ->
                val motion = work.motions.getOrNull(index).orEmpty()
                val isMotion = motion.isNotBlank()
                medias += VideoMedia(
                    url = url,
                    kind = VideoMediaKind.IMAGE,
                    // 动图下载后是「动态照片」JPEG，扩展名要按产物给，否则相册里多一层后缀
                    fileName = "${base}_${index + 1}${if (isMotion) ".jpg" else imageExtension(url)}",
                    headers = mediaHeaders,
                    quality = if (isMotion) AppStrings.get(R.string.em_quality_motion) else "",
                    motionUrl = motion
                )
            }
            // 图文作品的配乐：单独列一行（视频作品不列，音轨本来就在视频里）
            appendMusicMedia(medias, work.musicUrl, base, mediaHeaders)
        } else {
            medias += buildQualityMedias(work, mediaHeaders, base)
        }
        if (medias.isEmpty()) {
            throw VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                AppStrings.get(R.string.em_douyin_parse_failed)
            )
        }
        return VideoParseResult(
            platform = platform,
            title = work.title,
            author = work.author,
            authorId = work.authorId,
            avatar = work.avatar,
            cover = work.cover,
            // 抖音的「文案」就是 desc（标题也取它），单独落到 text 供结果页展示/复制
            text = work.desc,
            timestampSeconds = work.createTime,
            url = target.finalUrl,
            medias = medias
        )
    }

    /**
     * 视频作品的清晰度条目：方案 B（按 ratio 阶梯探测）+ 方案 D（探到的档位都列出来让用户挑）。
     *
     * 流程：页面直链 → 按源高度定起点 → 从高到低逐档改写 `ratio=` 后各探一次 `Range: bytes=0-1`。
     * 探到真实大小就收一条；**第一条（最高档）就是「用户没选清晰度」时的默认档**。用大小去重：
     * 超过源分辨率的档位会被服务端封顶到同一份转码（实测 `4k` 与 `1080p` 字节数完全相同），
     * 重复的只留高一档，免得列表里出现两条一模一样的。
     *
     * 一档都没探成功（CDN 不通，或直链是成品 mp4 而不是 play 端点）时退回页面给的直链，
     * 与加阶梯之前的行为一致 —— 让探测失败拖垮整个解析是不划算的。
     */
    private suspend fun buildQualityMedias(
        work: Work,
        headers: Map<String, String>,
        base: String
    ): List<VideoMedia> {
        val playUrl = work.videos.firstOrNull()?.url ?: return emptyList()
        val medias = mutableListOf<VideoMedia>()
        if (DouyinQuality.supportsRatio(playUrl)) {
            val seenSizes = mutableSetOf<Long>()
            for (ratio in DouyinQuality.ladder(work.height)) {
                val url = DouyinQuality.withRatio(playUrl, ratio)
                val size = probeSize(url, headers)
                if (size <= 0L) continue
                if (!seenSizes.add(size)) continue
                val label = DouyinQuality.label(ratio)
                medias += VideoMedia(
                    url = url,
                    kind = VideoMediaKind.VIDEO,
                    // 多档一起下载时文件名不能撞：默认档沿用标题，其余档带清晰度后缀
                    fileName = if (medias.isEmpty()) "$base.mp4" else "${base}_$label.mp4",
                    size = size,
                    headers = headers,
                    quality = label
                )
            }
        }
        if (medias.isEmpty()) {
            medias += VideoMedia(
                url = playUrl,
                kind = VideoMediaKind.VIDEO,
                fileName = "$base.mp4",
                size = probeSize(playUrl, headers),
                headers = headers
            )
        }
        return medias
    }

    /**
     * 图文作品的 BGM 行（音频类条目）。
     *
     * ★ 放在图片之后：结果页顺序是「图片 → 会动的那一半（跟图片走）→ 配乐」，
     *   用户一眼能对上这三份资源，也不至于把音乐误当成第二个视频。
     * ★ 扩展名按真实音频给（mp3/m4a），否则下载器会按播放地址猜成 mp4。
     */
    private fun appendMusicMedia(
        medias: MutableList<VideoMedia>,
        musicUrl: String,
        base: String,
        headers: Map<String, String>
    ) {
        if (musicUrl.isBlank()) return
        val ext = if (musicUrl.contains(".m4a")) "m4a" else "mp3"
        medias += VideoMedia(
            url = musicUrl,
            kind = VideoMediaKind.AUDIO,
            fileName = "${base}_音乐.$ext",
            headers = headers,
            quality = AppStrings.get(R.string.em_quality_music)
        )
    }

    /** 媒体直链请求头：**抖音 App UA** + 抖音 Referer（与手机版下载器一致，浏览器 UA 常被 CDN 403） */
    private fun buildMediaHeaders(referer: String = REFERER_WEB): Map<String, String> = mapOf(
        "User-Agent" to UA_APP,
        "Referer" to referer,
        "Accept" to "*/*"
    )

    /**
     * 用 `Range: bytes=0-1` 探一次真实文件大小（顺带拿到 CDN 最终地址）。
     *
     * 探测失败只影响界面上的「大小」显示，不影响下载（下载器会退化成单连接），所以这里吞掉异常
     * 返回 -1 —— 让一条探测失败把整个解析打挂是不划算的。
     */
    private suspend fun probeSize(url: String, headers: Map<String, String>): Long {
        val response = try {
            VideoHttp.request(url, headers = headers + ("Range" to "bytes=0-1"))
        } catch (e: VideoParseException) {
            return -1L
        }
        if (response.status !in 200..299) return -1L
        return extractResponseSize(response.headers)
    }

    private fun extractResponseSize(headers: Map<String, String>): Long {
        headerIgnoreCase(headers, "Content-Range")?.let { contentRange ->
            CONTENT_RANGE_TOTAL_REGEX.find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
        }
        return headerIgnoreCase(headers, "Content-Length")?.trim()?.toLongOrNull() ?: -1L
    }

    private fun headerIgnoreCase(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    // ------------------------------------------------------------------ 网络

    /**
     * 发一次页面请求（**直接用 OkHttp**，因为要读 `Set-Cookie` 多值与最终地址）。
     *
     * 走 `HttpClients.apiClient()`：统一超时与代理设置；`Set-Cookie` 里下发的匿名 Cookie
     * 记进 [cookieJar]，下一次请求自动带上。
     */
    private suspend fun openPage(
        url: String,
        ua: String,
        referer: String,
        cookie: String
    ): PageBody = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,application/json;q=0.8,*/*;q=0.7"
            )
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Referer", referer)
            .apply {
                val merged = buildCookieHeader(cookie)
                if (merged.isNotBlank()) header("Cookie", merged)
            }
            .get()
            .build()
        val response = try {
            HttpClients.apiClient().newCall(request).execute()
        } catch (e: IOException) {
            throw VideoParseException(
                VideoParseErrorKind.NETWORK,
                AppStrings.get(R.string.em_http_request_failed, url),
                e
            )
        }
        response.use {
            rememberCookies(it.headers.values("Set-Cookie"))
            val status = it.code
            if (status !in 200..299) throw statusException(status)
            PageBody(
                status = status,
                body = runCatching { it.body?.string().orEmpty() }.getOrDefault(""),
                finalUrl = it.request.url.toString()
            )
        }
    }

    /** 把 Cookie 罐 + 本次传入的账号 Cookie 拼成一个头 */
    private fun buildCookieHeader(cookie: String): String {
        val jar = synchronized(cookieJar) { cookieJar.entries.joinToString("; ") { "${it.key}=${it.value}" } }
        return listOf(jar, cookie).filter { it.isNotBlank() }.joinToString("; ")
    }

    /** 记住 `Set-Cookie`（只取 `name=value`，属性丢弃 —— 这里不需要过期/域信息） */
    private fun rememberCookies(setCookies: List<String>) {
        for (raw in setCookies) {
            val pair = raw.substringBefore(';').trim()
            val index = pair.indexOf('=')
            if (index <= 0) continue
            val name = pair.substring(0, index).trim()
            val value = pair.substring(index + 1).trim()
            if (name.isNotBlank() && value.isNotBlank()) cookieJar[name] = value
        }
    }

    /** HTTP 状态码 → 解析异常（与 `VideoHttp.requireSuccess` 同口径） */
    private fun statusException(status: Int): VideoParseException = when (status) {
        403, 418, 429 -> VideoParseException(
            VideoParseErrorKind.BLOCKED,
            AppStrings.get(R.string.em_http_blocked, AppStrings.get(R.string.em_what_parse), status)
        )

        404, 410 -> VideoParseException(
            VideoParseErrorKind.NOT_FOUND,
            AppStrings.get(R.string.em_http_not_found, AppStrings.get(R.string.em_what_parse), status)
        )

        else -> VideoParseException(
            VideoParseErrorKind.UNKNOWN,
            AppStrings.get(R.string.em_http_failed, AppStrings.get(R.string.em_what_parse), status)
        )
    }

    /** 从任意文本里抠作品 id（最终地址 / 页面正文都可能含） */
    private fun firstId(text: String): String? {
        for (pattern in listOf(P_PAGE, P_ID, P_MODAL, P_BARE_ID)) {
            pattern.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------ 隐藏 WebView 路线

    /** 隐藏 WebView 从**页面自己的详情响应**里取回的作品事实 */
    private data class WebPayload(
        val title: String,
        val author: String,
        /** 作者 uid（纯数字，取不到为空；用于详细命名的 @ID 段） */
        val authorId: String = "",
        /** 发布时间（秒，取不到为 0；用于详细命名的时间段） */
        val timestampSeconds: Long = 0L,
        val images: List<String>,
        val video: String,
        val cover: String,
        /** 与 [images] 一一对应的**动图资源**（Live Photo 的短视频）；没有动图时是等长的空串 */
        val motions: List<String> = emptyList(),
        /** 图文作品的配乐（BGM）直链；页面没给时为空 */
        val music: String = "",
        /** 详情接口里的文案原文（`desc`）；页面没给时为空，上层退回 [title] */
        val text: String = ""
    )

    /**
     * 用隐藏 WebView 打开作品页并取回事实；拿不到（超时 / 页面没渲染出东西 / 没有前台 Activity）返回 null。
     *
     * ★ 走 `www.douyin.com/{note|video}/{id}`：分享域 `iesdouyin.com/share/...` 只是 302 到这里，
     *   直接打开终点域名可省一次跳转。
     * ★ 用桌面 UA（`UA_CHROME`）：站点是 PC 版详情页，桌面 UA 才走那条渲染分支。
     */
    /**
     * 桌面页兜底：老路线（`www.douyin.com/{note|video}/{id}` + Chrome UA）。
     *
     * ★ 为什么手机页优先：桌面页在没有 Cookie 时经常直接返回反爬壳（实测 72KB 的 `_$jsvmprt`
     *   虚拟机页面，连 `_ROUTER_DATA` 都没有），而手机分享页至少会把页面跑起来再补一次签名 XHR。
     */
    private suspend fun fetchViaDesktopWebView(link: DetectedVideoLink, type: String): String? =
        HeadlessWebView.loadAndExtract(
            url = "https://www.douyin.com/$type/${link.id}",
            userAgent = VideoHttp.UA_CHROME,
            readyCheckJs = readyCheckJs(),
            extractJs = EXTRACT_JS,
            timeoutMs = 40_000L,
            extraDocumentStartJs = listOf(XHR_DETAIL_HOOK_JS),
            warmUpUrl = "https://www.douyin.com/",
            warmUpWaitMs = 2_500L
        )

    private suspend fun fetchViaWebView(link: DetectedVideoLink): WebPayload? {
        val type = pathType(link)
        // ① 先按「手机分享页」跑：页面自己的脚本会用 a_bogus 签名去请求 aweme/detail，
        //    文档开始前挂的钩子（XHR_DETAIL_HOOK_JS）会把响应原样存下来。
        //    手机页的 SSR 在 window._ROUTER_DATA，抽取脚本里也会读它。
        val json = HeadlessWebView.loadAndExtract(
            url = "https://www.iesdouyin.com/share/$type/${link.id}/?region=CN&from=web_code_link",
            userAgent = UA_MOBILE,
            readyCheckJs = readyCheckJs(),
            extractJs = EXTRACT_JS,
            timeoutMs = 25_000L,
            extraDocumentStartJs = listOf(XHR_DETAIL_HOOK_JS),
            // 先逛一次首页：CookieManager 拿到 ttwid / msToken 之后，作品页的脚本才肯签名取数
            warmUpUrl = "https://www.douyin.com/",
            warmUpWaitMs = 3_500L
        )?.takeIf { it.length > 32 }
            ?: fetchViaDesktopWebView(link, type)
            ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        obj.optString("error").takeIf { it.isNotBlank() && it != "null" }?.let { err ->
            DiagnosticLog.warn(DiagnosticLog.NETWORK, "douyin_webview_extract_failed", err)
            return null
        }
        // 图片与动图资源由脚本**成对**产出（同一个数据源、下标一致）
        val images = obj.optJSONArray("images")?.toStringList().orEmpty()
        val rawMotions = obj.optJSONArray("motions")?.toRawStringList().orEmpty()
        val domMotions = obj.optJSONArray("domMotions")?.toStringList().orEmpty()
        // 数据源里没有动图、但页面里正好挂着一个 <video> 时用它兜底（多图轮播不配，见 DouyinMotionRules）
        val motions = DouyinMotionRules.mergeDomMotions(images.size, rawMotions, domMotions)
        if (rawMotions.none { it.isNotBlank() } && motions.any { it.isNotBlank() }) {
            DiagnosticLog.warn(
                DiagnosticLog.NETWORK, "douyin_webview_dom_motion",
                "数据源没有动图地址，用页面 <video> 的 currentSrc 兜底：images=${images.size}"
            )
        }
        // 诊断：用了哪个数据源、拿到几张图/几张动图、SSR 状态、首项字段名 —— 排查「为什么没有动图」全靠这一行
        DiagnosticLog.warn(
            DiagnosticLog.NETWORK, "douyin_webview_media",
            "src=${obj.optString("src")} images=${images.size} motions=${obj.optString("motionCount")} " +
                "domMotions=${domMotions.size} ssr=${obj.optString("ssr")} timeline=${obj.optString("domTimeline")} " +
                "imgKeys=${obj.optString("imgKeys")} " +
                "videoKeys=${obj.optString("videoKeys")}"
        )
        val video = obj.optString("video").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        if (images.isEmpty() && video.isBlank()) {
            DiagnosticLog.warn(DiagnosticLog.NETWORK, "douyin_webview_no_media", "页面没有给出可用的图/视频直链")
            return null
        }
        return WebPayload(
            title = obj.optString("title").takeIf { it != "null" }.orEmpty(),
            author = obj.optString("author").takeIf { it != "null" }.orEmpty(),
            authorId = obj.optString("uid").takeIf { it != "null" }.orEmpty(),
            timestampSeconds = obj.optLong("createTime", 0L)
                .let { if (it > 10_000_000_000L) it / 1000L else it },
            images = images,
            video = video,
            cover = obj.optString("cover").takeIf { it != "null" }.orEmpty(),
            motions = motions,
            music = obj.optString("music").takeIf { it.isNotBlank() && it != "null" }.orEmpty(),
            text = obj.optString("desc").takeIf { it != "null" }.orEmpty()
        )
    }

    /** `JSONArray` → `List<String>`（丢掉空值；解析脚本给的字段都是字符串） */
    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }

    /** 动图必须保留空串占位，否则后面的 Live Photo 会错配到前面的静图。 */
    private fun JSONArray.toRawStringList(): List<String> =
        (0 until length()).map { optString(it).orEmpty() }

    /** 把 WebView 取回的事实拼成解析结果（图文优先：详情里 `images` 有值就是图文） */
    private fun buildFromWebView(link: DetectedVideoLink, payload: WebPayload): VideoParseResult {
        val mediaHeaders = buildMediaHeaders("https://www.douyin.com/")
        val base = safeTitle(payload.title, "douyin_${link.id}")
        val medias = mutableListOf<VideoMedia>()
        if (payload.images.isNotEmpty()) {
            payload.images.forEachIndexed { index, url ->
                val motionUrl = payload.motions.getOrNull(index).orEmpty()
                val isMotion = motionUrl.isNotBlank()
                medias += VideoMedia(
                    url = url,
                    kind = VideoMediaKind.IMAGE,
                    // 动图下载后是「动态照片」JPEG（静图会由 MotionPhotoWriter 转码），扩展名要按产物给，
                    // 否则会存成 `xxx_1.webp` 再被 MediaStore 补一个扩展名，看着很别扭
                    fileName = "${base}_${index + 1}${if (isMotion) ".jpg" else imageExtension(url)}",
                    headers = mediaHeaders,
                    // 动图（Live Photo）：带上「会动的那一半」，下载时合成动态照片
                    quality = if (isMotion) AppStrings.get(R.string.em_quality_motion) else "",
                    motionUrl = motionUrl
                )
            }
            // 图文作品的配乐同样单列（桌面详情页给的三份资源里就有它）
            appendMusicMedia(medias, payload.music, base, mediaHeaders)
        } else {
            medias += VideoMedia(
                url = payload.video,
                kind = VideoMediaKind.VIDEO,
                fileName = "$base.mp4",
                headers = mediaHeaders
            )
        }
        return VideoParseResult(
            platform = platform,
            title = payload.title,
            author = payload.author,
            authorId = payload.authorId,
            timestampSeconds = payload.timestampSeconds,
            // 详情里给了封面就用它，没给（图文）退回首图
            cover = payload.cover.ifBlank { payload.images.firstOrNull().orEmpty() },
            // 文案原文（完整 desc）：页面没给 desc 时退回标题（标题也是从同一份详情取的，只是可能被截过）
            text = payload.text.ifBlank { payload.title },
            url = link.url,
            medias = medias
        )
    }

    /** 从直链里猜图片扩展名（抖音图集是 `~tplv-dy-aweme-images:q75.webp` 这类，不能一律当 jpg） */
    private fun imageExtension(url: String): String = when {
        url.contains(".webp") -> ".webp"
        url.contains(".png") -> ".png"
        url.contains(".jpeg") || url.contains(".jpg") -> ".jpg"
        else -> ".jpg"
    }

    /**
     * 「文档开始前」注入的 XHR 钩子：把页面**自己发出的**作品详情响应原文存到 `window.__yunxAwemeDetail`。
     *
     * ★ 为什么不再抓 DOM（实测 2026-10 的教训）：详情接口的响应才是干净的结构化数据 ——
     *   图文页 `body.innerText` 只有 186 字（8 张图全在轮播里，`<img>` 上抓不到），
     *   视频页播放器还可能走 MSE（`blob:`）拿不到直链。钩住这个响应后，图文与视频都能从**同一条 JSON**
     *   取数，而且认的一定是**本条作品**（不会是「相关推荐」里的别人）。
     * ★ 必须挂在文档开始前：挂晚了页面自己的请求已经发完了。
     * ★ 只认 `aweme/v1/web/aweme/detail`（CDP 抓包实测页面就是请求这个接口拿详情的），且只收 200 且响应体非空。
     */
    private const val XHR_DETAIL_HOOK_JS = """
(function () {
  try {
    if (window.__yunxDetailHookInstalled) return;
    window.__yunxDetailHookInstalled = true;
    var rawOpen = XMLHttpRequest.prototype.open;
    var rawSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      try { this.__yunxUrl = String(url || ''); } catch (e) { this.__yunxUrl = ''; }
      return rawOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      var xhr = this;
      try {
        xhr.addEventListener('load', function () {
          try {
            var url = xhr.__yunxUrl || '';
            if (url.indexOf('aweme/v1/web/aweme/detail') < 0) return;
            if (xhr.status !== 200) return;
            // ★ 不能只读 responseText：页面若把 responseType 设成 'json'，读 responseText 会抛
            //   InvalidStateError（被 try 吞掉 → 钩子永远拿不到值，表现就是「一直不就绪」）。
            var text = '';
            try { text = xhr.responseText || ''; } catch (e) { text = ''; }
            if (!text) {
              try {
                var r = xhr.response;
                if (r) text = (typeof r === 'string') ? r : JSON.stringify(r);
              } catch (e) { text = ''; }
            }
            if (text) window.__yunxAwemeDetail = text;
          } catch (e) {}
        });
      } catch (e) {}
      return rawSend.apply(this, arguments);
    };
  } catch (e) {}
})()
"""

    /**
     * 就绪判断：优先等页面详情；DOM 图集则等唯一作品图数量稳定 1.5 秒后再提取。
     *
     * 实测抖音轮播会先挂载 1～19 张，随后约 1.4 秒内补齐；旧逻辑见首图就返回，会截断图集。
     * 8 秒上限避免页面持续变动时无限等待。
     */
    private fun readyCheckJs(): String = """
(function () {
  var raw = window.__yunxAwemeDetail;
  if (typeof raw === 'string' && raw.length > 0) return 'true';
  var now = Date.now();
  var unique = [];
  var imgs = document.querySelectorAll('img');
  for (var i = 0; i < imgs.length; i++) {
    var src = imgs[i].src || '';
    if (!isWorkImage(src)) continue;
    if (unique.indexOf(src) < 0) unique.push(src);
  }
  if (unique.length > 0) {
    if (!window.__yunxDomFirstSeenAt) {
      window.__yunxDomFirstSeenAt = now;
      window.__yunxDomLastCount = unique.length;
      window.__yunxDomStableSince = now;
      window.__yunxDomTimeline = [];
    } else if (unique.length !== window.__yunxDomLastCount) {
      window.__yunxDomLastCount = unique.length;
      window.__yunxDomStableSince = now;
    }
    window.__yunxDomTimeline.push((now - window.__yunxDomFirstSeenAt) + ':' + unique.length);
    if (now - window.__yunxDomStableSince >= 1500 || now - window.__yunxDomFirstSeenAt >= 8000) {
      return 'true';
    }
  }
  return 'false';
  function isWorkImage(s) {
    if (!s || s.indexOf('douyinpic.com') < 0) return false;
    if (s.indexOf('WEBPC_RELATED') >= 0) return false;
    return s.indexOf('biz_tag=aweme_images') >= 0 || s.indexOf('tplv-dy-aweme-images') >= 0;
  }
})()
"""

    /**
     * 取数：**多条数据源都试**，返回一个**小对象**（`evaluateJavascript` 会把它序列化成 JSON）。
     *
     * ★ 关键取舍（2026-10-22 修：动图资源一直取不到）：**图片与动图资源必须成对、来自同一个源**，
     *   否则下标会错位。优先级：
     *   1. **SSR**（`<script id="RENDER_DATA">` 里 URL 编码的 `app.videoDetail`）—— 图文/动图的
     *      完整清单与每张的动图资源（`images[].video.playAddr[].src`）都在这里，**动图只有这条路能拿到**；
     *   2. **XHR 钩子**（`window.__yunxAwemeDetail`）—— 视频页的详情，视频直链在这里；
     *   3. **DOM** 里的作品图 —— 最后兜底，**拿不到动图资源**（所以动图会退化成静态图）。
     *
     * ★ 不把整份详情（100KB+）回传：`evaluateJavascript` 传大字符串又慢又容易出问题，只回传必要字段；
     *   同时回传用了哪个源（`src`）与动图条数，排查「为什么没动图」时一眼可见。
     */
    private const val EXTRACT_JS = """
(function () {
  try {
    function firstUrl(node) {
      if (!node) return '';
      var list = node.url_list || node.urlList || null;
      if (list && list.length) return String(list[0] || '');
      return '';
    }

    function keysOf(node) {
      if (!node || typeof node !== 'object') return '';
      var keys = [];
      for (var p in node) keys.push(p);
      return keys.join(',');
    }

    // 动图资源：每张图各自的短视频（实况图的「会动的那一半」）。字段位置各端点不一样：
    // - 网页 SSR：`video.playAddr` 是 [{src: '...'}]
    // - 接口 JSON（XHR 钩子）：`video.play_addr` 是 {uri, url_list: [...]}（snake_case）
    // - 旧字段：地址直接挂在图片项上（video_play_addr / video_download_addr）
    // - 嵌套：image_post_info.images[].video、image_list[].video
    function firstSrc(node) {
      if (!node) return '';
      var direct = firstUrl(node);
      if (direct) return direct;
      if (node.length) {
        for (var i = 0; i < node.length; i++) {
          var e = node[i];
          if (e && (e.src || e.url)) return String(e.src || e.url);
        }
      }
      return '';
    }

    // 音频不算动图：图文作品的 BGM 也是 mp3，混进来会下出一段音乐
    function videoSrc(v) {
      if (!v || typeof v !== 'object') return '';
      var keys = ['play_addr_h264', 'playAddrH264', 'play_addr_256', 'playAddr256',
                  'play_addr', 'playAddr', 'play_api', 'playApi',
                  'download_addr', 'downloadAddr'];
      for (var k = 0; k < keys.length; k++) {
        var url = firstSrc(v[keys[k]]);
        if (!url) continue;
        var low = url.toLowerCase();
        if (low.indexOf('ies-music') >= 0) continue;
        if (low.indexOf('.mp3') >= 0 || low.indexOf('.m4a') >= 0 || low.indexOf('.aac') >= 0) continue;
        return url;
      }
      return '';
    }

    function nestedImages(item) {
      var out = [];
      var holders = [item.image_post_info, item.imagePostInfo];
      for (var h = 0; h < holders.length; h++) {
        var holder = holders[h];
        if (!holder) continue;
        var list = holder.images || holder.image_list || holder.imageList;
        if (list && list.length) {
          for (var i = 0; i < list.length; i++) if (list[i]) out.push(list[i]);
        }
      }
      return out;
    }

    function motionUrl(item) {
      if (!item) return '';
      var direct = videoSrc(item.video) || videoSrc(item.videoInfo)
          || videoSrc(item.video_play_addr) || videoSrc(item.videoPlayAddr)
          || videoSrc(item.video_download_addr) || videoSrc(item.videoDownloadAddr);
      if (direct) return direct;
      var nested = nestedImages(item);
      for (var i = 0; i < nested.length; i++) {
        var url = videoSrc(nested[i].video) || videoSrc(nested[i].videoInfo)
            || videoSrc(nested[i].video_play_addr) || videoSrc(nested[i].videoDownloadAddr);
        if (url) return url;
      }
      return '';
    }

    // DOM 兜底：页面里的 <video> 播放器。实况图「接口里没有地址、播放器初始化后才挂上」
    // 这种情况只有这里拿得到；blob: 是 MSE 的假地址，跳过。
    function domMotions() {
      var out = [];
      var videos = document.querySelectorAll('video');
      for (var i = 0; i < videos.length; i++) {
        var src = videos[i].currentSrc || videos[i].src || '';
        if (!src || src.indexOf('blob:') === 0) continue;
        if (src.indexOf('douyinvod') < 0 && src.indexOf('/video/tos/') < 0) continue;
        if (out.indexOf(src) < 0) out.push(src);
      }
      return out;
    }

    // 钩子那份详情（视频/图文页页面自己会请求 aweme/v1/web/aweme/detail）
    function hookDetail() {
      var raw = window.__yunxAwemeDetail || '';
      if (!raw) return null;
      try {
        var root = JSON.parse(raw);
        return root.aweme_detail || root.awemeDetail || (root.data && root.data.aweme_detail) || null;
      } catch (e) { return null; }
    }

    // SSR 详情：抖音把作品详情 URL 编码后塞在 <script id="RENDER_DATA"> 里（app.videoDetail）。
    // 记录失败原因（ssrNote），下次「为什么没走到 SSR」直接看日志即可。
    var ssrNote = 'none';
    function readSsrDetail() {
      var node = document.querySelector('#RENDER_DATA');
      if (node && node.textContent) {
        try {
          var app = JSON.parse(decodeURIComponent(node.textContent)).app;
          if (app && app.videoDetail) { ssrNote = 'rd-ok'; return app.videoDetail; }
          ssrNote = 'rd-no-videoDetail';
        } catch (e) {
          ssrNote = 'rd-' + (e && e.name ? e.name : 'parse-fail');
        }
      } else {
        ssrNote = 'rd-missing';
      }
      try {
        var ssr = window.SSR_RENDER_DATA;
        if (ssr && ssr.app && ssr.app.videoDetail) { ssrNote += '+global-ok'; return ssr.app.videoDetail; }
        ssrNote += '+global-' + (typeof ssr);
      } catch (e) {}
      // 手机分享页：SSR 数据在 window._ROUTER_DATA 里（视频页/图文页/图集页结构各不相同，深搜一次）
      try {
        var router = window._ROUTER_DATA;
        if (router) {
          var hit = findAwemeNode(router, 0);
          if (hit) { ssrNote += '+router-ok'; return hit; }
          ssrNote += '+router-miss';
        } else {
          ssrNote += '+router-none';
        }
      } catch (e) { ssrNote += '+router-err'; }
      return null;
    }

    // 在 _ROUTER_DATA 里找作品节点：带 aweme_id、并且带 images 或 video 的对象
    function findAwemeNode(node, depth) {
      if (!node || depth > 12) return null;
      if (typeof node !== 'object') return null;
      if (node.aweme_id && (node.images || node.video)) return node;
      var keys = Object.keys(node);
      for (var i = 0; i < keys.length; i++) {
        var v = node[keys[i]];
        if (!v || typeof v !== 'object') continue;
        var found = findAwemeNode(v, depth + 1);
        if (found) return found;
      }
      return null;
    }

    // 图片 + 动图资源**成对**抽取（保证下标一致）；同时带上首项的字段名，便于排查字段改版
    function imagesFrom(node) {
      if (!node || !node.length) return null;
      var list = [];
      var mlist = [];
      for (var i = 0; i < node.length; i++) {
        var item = node[i];
        var u = firstUrl(item);
        if (!u && item.display_image) u = firstUrl(item.display_image);
        if (!u && item.owner_watermark_image) u = firstUrl(item.owner_watermark_image);
        if (u) {
          list.push(u);
          mlist.push(motionUrl(item));
        }
      }
      if (!list.length) return null;
      return {
        images: list,
        motions: mlist,
        imgKeys: keysOf(node[0]),
        videoKeys: keysOf(node[0] && node[0].video)
      };
    }

    // DOM 里的作品图兜底（只认 aweme_images / tplv-dy-aweme-images，排除封面与「相关推荐」）
    function videoSrcOf(video) {
      if (!video) return '';
      var src = video.currentSrc || video.src || '';
      if (!src) src = video.getAttribute('src') || '';
      if (!src) {
        var source = video.querySelector('source');
        if (source) src = source.src || source.getAttribute('src') || '';
      }
      return src;
    }

    // 动图视频必须从该静图所在的 Swiper slide 内取，外层容器可能混入别的作品/推荐视频。
    function domMotionUrl(img) {
      var slide = img.closest ? img.closest('[class*="dySwiperSlide"], [class*="swiper-slide"]') : null;
      if (!slide) return '';
      var videos = slide.querySelectorAll('video');
      var fallback = '';
      for (var i = 0; i < videos.length; i++) {
        var src = videoSrcOf(videos[i]);
        if (!src) continue;
        if (src.indexOf('douyinvod.com') >= 0 && src.indexOf('/video/tos/') >= 0) return src;
        if (!fallback && src.indexOf('douyinstatic.com') < 0) fallback = src;
      }
      return fallback;
    }

    function domWorkImages() {
      var seen = [];
      var images = [];
      var motions = [];
      var all = document.querySelectorAll('img');
      for (var i = 0; i < all.length; i++) {
        var src = all[i].src || '';
        if (src.indexOf('douyinpic') < 0) continue;
        if (src.indexOf('WEBPC_RELATED') >= 0) continue;
        var isWork = src.indexOf('biz_tag=aweme_images') >= 0 || src.indexOf('tplv-dy-aweme-images') >= 0;
        if (!isWork || seen.indexOf(src) >= 0) continue;
        seen.push(src);
        images.push(src);
        motions.push(domMotionUrl(all[i]));
      }
      return images.length ? { images: images, motions: motions } : null;
    }

    var hooked = hookDetail();
    var ssr = readSsrDetail();

    var images = [];
    var motions = [];
    var src = '';
    var picked = imagesFrom(ssr && ssr.images);
    if (picked) { src = 'ssr'; }
    if (!picked) {
      picked = imagesFrom(hooked && hooked.images);
      if (picked) { src = 'hook'; }
    }
    if (!picked) {
      picked = imagesFrom(hooked && hooked.image_post_info && hooked.image_post_info.images);
      if (picked) { src = 'hook'; }
    }
    if (picked) {
      images = picked.images;
      motions = picked.motions;
    } else {
      var domPicked = domWorkImages();
      if (domPicked) {
        images = domPicked.images;
        motions = domPicked.motions;
        src = 'dom';
      } else {
        src = 'none';
      }
    }

    // 视频直链：钩子优先（视频页的详情在这里），其次 SSR
    var v = (hooked && hooked.video) || (ssr && ssr.video) || null;
    var video = '';
    if (v) {
      video = firstUrl(v.play_addr) || firstUrl(v.playAddr) || firstUrl(v.play_addr_h264);
      if (!video && v.bit_rate && v.bit_rate.length) {
        for (var i = 0; i < v.bit_rate.length; i++) {
          var candidate = firstUrl(v.bit_rate[i].play_addr);
          if (candidate) { video = candidate; break; }
        }
      }
      video = video.replace('/playwm/', '/play/');
    }

    var d = hooked || ssr;
    // 图文作品的配乐：详情里是 `music.play_url.url_list`；图片作品的 `video.play_addr`
    // 常常就是这段 BGM，所以那条要过一遍音频特征判断，别把视频地址当音乐
    var music = '';
    if (d) {
      var m = d.music || {};
      music = firstSrc(m.play_url) || firstSrc(m.playUrl) || firstSrc(m.play_url_h264);
      if (!music && d.video) {
        var maybeAudio = firstSrc(d.video.play_addr) || firstSrc(d.video.playAddr) || '';
        if (/ies-music|\.mp3|\.m4a|\.aac/i.test(maybeAudio)) music = maybeAudio;
      }
    }
    var author = '';
    if (d && d.author) author = d.author.nickname || d.author.unique_id || '';
    if (!author && d && d.authorInfo) author = d.authorInfo.nickname || d.authorInfo.nickName || '';
    // 作者 ID 与发布时间（命名要用）：uid 是纯数字；createTime 多数是秒，个别来源给毫秒，交给 Kotlin 侧判断
    var uid = '';
    if (d && d.author && d.author.uid) uid = String(d.author.uid);
    if (!uid && d && d.authorInfo && d.authorInfo.uid) uid = String(d.authorInfo.uid);
    var createTime = 0;
    if (d) createTime = d.createTime || d.create_time || 0;

    // 标题：优先详情里的 desc；没有就退到 document.title —— 抖音详情页标题就是「<文案> - 抖音」，
    // 去掉尾巴即可，实测与 desc 等价。
    var title = (d && d.desc) || '';
    if (!title) {
      var pageTitle = document.title || '';
      var tail = pageTitle.lastIndexOf(' - 抖音');
      if (tail > 0) pageTitle = pageTitle.substring(0, tail);
      title = pageTitle;
    }

    var motionCount = 0;
    for (var m = 0; m < motions.length; m++) {
      if (motions[m]) motionCount++;
    }

    return {
      title: title,
      // 文案原文：title 可能退到 document.title（只是「<文案> - 抖音」剥尾巴的近似值），
      // desc 才是详情接口里的原始文案，两者不再混用
      desc: (d && d.desc) || '',
      author: author,
      uid: uid,
      createTime: createTime,
      video: video,
      images: images,
      motions: motions,
      // DOM 里 <video> 播放器的地址：数据源里没有动图时才用（只敢配单图，见 DouyinMotionRules）
      domMotions: domMotions(),
      music: music,
      src: src,
      motionCount: motionCount,
      // 诊断字段：没取到动图时靠它们定位（数据源、SSR 状态、图片项与 video 节点的字段名）
      ssr: ssrNote,
      domTimeline: (window.__yunxDomTimeline || []).join(','),
      imgKeys: picked ? picked.imgKeys : '',
      videoKeys: picked ? picked.videoKeys : '',
      cover: (v && (firstUrl(v.cover) || firstUrl(v.origin_cover))) || ''
    };
  } catch (e) {
    return { error: 'js: ' + e };
  }
})()
"""

    /** 作品页类型（`note` = 图文 / `video` = 视频）：其它形态（slides/弹层 id）都先按 `video` 打开 —— */
    /** 抖音会自己 302 到真正的作品页（图文/动图落到 `/note/<id>`），详情统一从 SSR 取数。 */
    private fun pathType(link: DetectedVideoLink): String =
        when (TYPE_REGEX.find(link.url)?.groupValues?.getOrNull(1)) {
            // 图集/实况作品的分享路由是 /slides/，它和 /note/ 一样要按图文打开
            "note", "slides" -> "note"
            else -> "video"
        }

    /** 老的分享页地址（仅回退路线用；主路线直接打开 `www.douyin.com/{type}/{id}`） */
    private fun buildShareUrl(link: DetectedVideoLink): String =
        "https://www.iesdouyin.com/share/${pathType(link)}/${link.id}/"

    // ------------------------------------------------------------------ 工具

    /** 直链节点 `url_list` 里第一条非空地址（图文原图、封面、头像都用它） */
    private fun firstUrl(node: JSONObject?): String? {
        val urlList = node?.optArrayAny("url_list", "urlList") ?: return null
        for (i in 0 until urlList.length()) {
            val url = urlList.optString(i)
            if (url.isNotBlank()) return url
        }
        return null
    }

    /** 清洗标题里的非法文件名字符并截断（清洗交给共享的 [DownloadPathPolicy]） */
    private fun safeTitle(title: String, fallback: String): String =
        DownloadPathPolicy.sanitizeName(title).take(80).ifBlank { fallback }
}

// ---------------------------------------------------------------------- JSON 取值
// 抖音分享页同一字段在不同端点上 casing 不一致（snake_case / camelCase 混用），
// 这里统一按「候选键」取值，避免因改版把整条解析打挂。

private fun JSONObject.optStringAny(vararg keys: String): String {
    for (key in keys) {
        if (isNull(key)) continue
        val value = optString(key, "")
        if (value.isNotBlank()) return value
    }
    return ""
}

private fun JSONObject.optLongAny(vararg keys: String): Long {
    for (key in keys) {
        if (!isNull(key)) return optLong(key, 0L)
    }
    return 0L
}

private fun JSONObject.optObjectAny(vararg keys: String): JSONObject? {
    for (key in keys) {
        if (isNull(key)) continue
        optJSONObject(key)?.let { return it }
    }
    return null
}

private fun JSONObject.optArrayAny(vararg keys: String): JSONArray? {
    for (key in keys) {
        if (isNull(key)) continue
        optJSONArray(key)?.let { return it }
    }
    return null
}
