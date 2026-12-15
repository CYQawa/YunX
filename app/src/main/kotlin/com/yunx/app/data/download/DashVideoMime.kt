package com.yunx.app.data.download

import java.util.Locale

/**
 * 把「系统封装器不认」的视频 mime 改写成等价、可封装的值。
 *
 * 起因：哔哩哔哩 4K/8K 的杜比视界（Dolby Vision）轨，`MediaExtractor` 给出的 mime 是
 * `video/dolby-vision`，而 `MediaMuxer` 底层的 MPEG4Writer 只认 `video/avc`、`video/hevc` 等标准值，
 * `addTrack` 会直接抛 `IllegalStateException`（logcat：`Unsupported mime 'video/dolby-vision'`）。
 *
 * 杜比视界本身不是独立编码：它就是 HEVC（dvhe）或 AVC（dvav）码流外加一层 RPU 元数据，
 * 所以改写成 `video/hevc` / `video/avc` 后照样能封装，样本一个字节都不用重编码；
 * 播放器不认 DV 时按普通 HDR/HEVC 播放，认 DV 的播放器仍能从码流里读到元数据。
 *
 * 判断走哪条路：看编码配置（csd-0）。avcC 的第 5 字节是 `111111xx`（lengthSizeMinusOne），
 * 第 6 字节是 `111xxxxx`（numOfSPS）；hvcC 没有这两个特征，按 HEVC 处理。
 */
internal object DashVideoMime {

    const val DOLBY_VISION = "video/dolby-vision"

    /** 各厂商/各版本可能出现的杜比视界 mime 变体 */
    private val DOLBY_VISION_VARIANTS = setOf(
        DOLBY_VISION,
        "video/dvhe",   // 杜比视界 HEVC
        "video/dvh1",   // 杜比视界 HEVC（profile 8.1 旧写法）
        "video/dvav",   // 杜比视界 AVC
        "video/dvavc"
    )

    /**
     * @param mime 轨道原始 mime
     * @param csd0 该轨的 `csd-0`（没有就传 null）
     * @return 可交给 `MediaMuxer.addTrack` 的 mime；无需改写时原样返回
     */
    fun muxable(mime: String?, csd0: ByteArray?): String? {
        if (mime == null) return null
        val lower = mime.lowercase(Locale.ROOT)
        if (lower !in DOLBY_VISION_VARIANTS) return mime
        return if (looksLikeAvc(csd0)) "video/avc" else "video/hevc"
    }

    /** avcC 的特征：byte[4] 高 6 位全 1、byte[5] 高 3 位为 111 */
    fun looksLikeAvc(csd0: ByteArray?): Boolean {
        if (csd0 == null || csd0.size < 7) return false
        if (csd0[0].toInt() != 1) return false
        val lengthSizeMinusOne = csd0[4].toInt() and 0xFF
        val numOfSps = csd0[5].toInt() and 0xFF
        return (lengthSizeMinusOne and 0xFC) == 0xFC && (numOfSps and 0xE0) == 0xE0
    }
}
