package com.yunx.app.data.network.video

/**
 * 抖音清晰度阶梯（纯逻辑，不依赖 Android，便于单测）。
 *
 * ★ 为什么需要它：页面给的 `play_addr` 直链自带 `ratio=720p`，照抄就只有 720p —— 而端点是按
 *   `ratio` 实时转码的，实测同一作品改成 `ratio=1080p` 就能拿到 1936×1080（源分辨率），改 `4k`
 *   会被服务端封顶到源。所以「解析出多档清晰度」不需要额外的接口，只需要按档位把 URL 改一遍。
 *
 * ★ 为什么不用文件大小挑档：实测 1080p（79.5 MB）反而比 720p（83.3 MB）小，按体积取最大会选错
 *   （旧实现就是这么错的）。这里只按档位从高到低走，大小只用来判断「这一档真的存在」。
 */
internal object DouyinQuality {

    /** 服务端支持的 ratio 档位，从高到低。超过源分辨率的档位会被封顶，不会报错。 */
    val RATIOS: List<String> = listOf("4k", "1080p", "720p", "540p", "360p")

    /**
     * 按作品源高度决定从哪一档开始探。
     *
     * 1080 的源去问 4k 只会拿回同一个文件，白费一次请求，所以起点直接对齐源分辨率。
     * 拿不到源高（字段缺失）时从 720p 起：页面给的直链本来就是 720p，这样至少不会比改动前差，
     * 也避免把 720 的源硬标成 1080P。
     */
    fun startRatio(height: Int): String = when {
        height >= 2000 -> "4k"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height >= 500 -> "540p"
        height > 0 -> "360p"
        else -> "720p"
    }

    /** 从起点往下取 [count] 档（不足就少给），供逐个探测 */
    fun ladder(height: Int, count: Int = 3): List<String> {
        val start = RATIOS.indexOf(startRatio(height)).coerceAtLeast(0)
        return RATIOS.drop(start).take(count.coerceAtLeast(0))
    }

    /** 把 [url] 的 `ratio` 参数换成 [ratio]；本来没有这个参数就补一个（其余参数与顺序不动） */
    fun withRatio(url: String, ratio: String): String {
        val match = RATIO_PARAM.find(url)
        if (match != null) {
            val separator = match.groupValues[1]
            return url.replaceRange(match.range, "${separator}ratio=$ratio")
        }
        val separator = if (url.contains('?')) '&' else '?'
        return "$url$separator" + "ratio=$ratio"
    }

    /**
     * 这条直链能不能按 ratio 改写：只有抖音的 play 端点支持。
     * 页面偶尔直接给 CDN 上的成品 mp4（`douyinvod.com/...`），那种带不了 ratio，改了也没用。
     */
    fun supportsRatio(url: String): Boolean = url.contains("/aweme/v1/play")

    /** 界面标签：`1080p` → `1080P`，与 B 站/AcFun 解析器的写法保持一致 */
    fun label(ratio: String): String = ratio.uppercase()

    private val RATIO_PARAM = Regex("([?&])ratio=[^&#]*")
}
