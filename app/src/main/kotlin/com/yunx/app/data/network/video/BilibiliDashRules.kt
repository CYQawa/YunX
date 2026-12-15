package com.yunx.app.data.network.video

/**
 * B 站 DASH 分轨的挑选规则（纯函数，方便单测）。
 *
 * 为什么单独抽一层：`dashQuality` 原来"取 id 最大的一路"，在杜比视界 / 杜比全景声上会踩坑 ——
 * - 杜比视界的视频轨 mime 是 `video/dolby-vision`，系统 `MediaMuxer` 不认，写轨阶段直接失败
 *   （日志特征：`csd0 too small` → `Missing codec specific data` → `stop() err: -1007`）；
 * - 杜比全景声（ec-3 / ac-4）、FLAC 音轨同样封不进 MP4。
 * 所以在解析层就把这些轨挑掉：宁可降一档清晰度，也不要把 4K 下完再合轨失败。
 */
internal data class DashTrack(
    val id: Int,
    val codecs: String,
    val mime: String,
    val url: String
)

internal object BilibiliDashRules {

    private const val DOLBY_VISION_MIME = "video/dolby-vision"

    /** 杜比视界的 codecs 前缀（B 站下发 `dvh1.08.07` 这类串） */
    private val DOLBY_VISION_CODECS = listOf("dvh", "dva", "dolby")

    /** 系统封装器封不进 MP4 的音轨编码 */
    private val UNMUXABLE_AUDIO = listOf("ec-3", "eac3", "ac-3", "ac3", "ac-4", "ac4", "flac", "opus")

    fun isDolbyVision(codecs: String, mime: String): Boolean {
        val codec = codecs.lowercase().trim()
        val type = mime.lowercase().trim()
        if (type == DOLBY_VISION_MIME) return true
        return DOLBY_VISION_CODECS.any { codec.startsWith(it) || codec.contains(it) }
    }

    fun isMuxableAudio(codecs: String, mime: String): Boolean {
        val codec = codecs.lowercase()
        val type = mime.lowercase()
        return UNMUXABLE_AUDIO.none { codec.contains(it) || type.contains(it) }
    }

    /**
     * 选视频轨：非杜比视界里 id 最大的一路。
     * 全是杜比视界时返回 null —— 调用方应退回单文件低清，而不是硬合一个注定失败的轨。
     */
    fun pickVideo(tracks: List<DashTrack>): DashTrack? =
        tracks.filterNot { isDolbyVision(it.codecs, it.mime) }.maxByOrNull { it.id }

    /**
     * 选音轨：能封进 MP4 的里 id 最大的一路；全都封不进时退回 id 最大的一路（尽力而为，
     * 由 [com.yunx.app.data.download.DashMuxer] 在合轨失败时给出明确提示）。
     */
    fun pickAudio(tracks: List<DashTrack>): DashTrack? =
        tracks.filter { isMuxableAudio(it.codecs, it.mime) }.maxByOrNull { it.id }
            ?: tracks.maxByOrNull { it.id }
}
