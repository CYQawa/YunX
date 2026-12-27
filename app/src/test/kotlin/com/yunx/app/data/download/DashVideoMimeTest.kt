package com.yunx.app.data.download

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 杜比视界 mime 改写的单元测试。
 *
 * 背景：哔哩哔哩 4K/8K 的杜比视界轨 mime 是 `video/dolby-vision`，`MediaMuxer.addTrack` 不认，
 * 合轨直接抛异常（真机 logcat：`Unsupported mime 'video/dolby-vision'`），用户侧表现为
 * 「下载完成 → 合轨失败 → 自动重试 → 文件从头再下一遍」。这里锁住改写规则，防止回归。
 */
class DashVideoMimeTest {

    /** avcC：byte[4] = 0xFF（lengthSizeMinusOne 高 6 位全 1）、byte[5] = 0xE1（numOfSPS 高 3 位 111） */
    private val avcConfig = byteArrayOf(0x01, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(), 0x00, 0x08)

    /** hvcC：没有 avcC 的那两个特征字节 */
    private val hevcConfig = byteArrayOf(
        0x01, 0x02, 0x20, 0x00, 0x00, 0x00, 0x5A,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    @Test
    fun dolbyVisionWithAvcConfigBecomesAvc() {
        assertEquals("video/avc", DashVideoMime.muxable(DashVideoMime.DOLBY_VISION, avcConfig))
    }

    @Test
    fun dolbyVisionWithHevcConfigBecomesHevc() {
        assertEquals("video/hevc", DashVideoMime.muxable(DashVideoMime.DOLBY_VISION, hevcConfig))
    }

    @Test
    fun dolbyVisionWithoutConfigFallsBackToHevc() {
        // 没有 csd-0 时按 HEVC 处理：B 站的杜比视界基本是 dvhe（HEVC 加 RPU 元数据）
        assertEquals("video/hevc", DashVideoMime.muxable(DashVideoMime.DOLBY_VISION, null))
    }

    @Test
    fun otherDolbyVisionVariantsAreMappedToo() {
        assertEquals("video/hevc", DashVideoMime.muxable("video/dvhe", hevcConfig))
        assertEquals("video/hevc", DashVideoMime.muxable("video/dvh1", hevcConfig))
        assertEquals("video/avc", DashVideoMime.muxable("video/dvav", avcConfig))
        // 大小写不敏感
        assertEquals("video/hevc", DashVideoMime.muxable("VIDEO/DOLBY-VISION", hevcConfig))
    }

    @Test
    fun standardMimePassesThrough() {
        assertEquals("video/avc", DashVideoMime.muxable("video/avc", avcConfig))
        assertEquals("video/hevc", DashVideoMime.muxable("video/hevc", hevcConfig))
        assertEquals("audio/mp4a-latm", DashVideoMime.muxable("audio/mp4a-latm", null))
        assertNull(DashVideoMime.muxable(null, hevcConfig))
    }

    @Test
    fun avcConfigSniffingRejectsShortOrForeignBuffers() {
        assertFalse(DashVideoMime.looksLikeAvc(null))
        assertFalse(DashVideoMime.looksLikeAvc(byteArrayOf(0x01, 0x64, 0x00)))
        assertFalse(DashVideoMime.looksLikeAvc(hevcConfig))
        assertTrue(DashVideoMime.looksLikeAvc(avcConfig))
    }

    @Test
    fun dolbyVisionDetectionIsCaseInsensitive() {
        assertTrue(DashVideoMime.isDolbyVision("video/dolby-vision"))
        assertTrue(DashVideoMime.isDolbyVision("VIDEO/DVHE"))
        assertTrue(DashVideoMime.isDolbyVision("video/dvav"))
        assertFalse(DashVideoMime.isDolbyVision("video/avc"))
        assertFalse(DashVideoMime.isDolbyVision("audio/mp4a-latm"))
        assertFalse(DashVideoMime.isDolbyVision(null))
    }

    @Test
    fun readingCsdBytesDoesNotConsumeTheMuxerBuffer() {
        // 回归：applyMuxableMime 曾直接 get() 掉 csd-0 的 position，
        // 之后 MediaMuxer.addTrack 读到的 csd-0 剩 0 字节 → csd0 too small → 合轨失败。
        val buffer = ByteBuffer.wrap(byteArrayOf(0x01, 0x02, 0x03, 0x04).clone())
        val bytes = DashVideoMime.csdBytes(buffer)
        assertEquals(4, bytes.size)
        assertEquals(0, buffer.position())
        assertEquals(4, buffer.remaining())
        assertEquals(0x01.toByte(), buffer.get(0))
    }
}
