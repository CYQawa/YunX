package com.yunx.app.data.network.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B 站 DASH 分轨挑选规则的单测。
 *
 * 覆盖两个真实踩过的坑：4K 杜比视界视频轨、杜比全景声/FLAC 音轨 —— 它们能被下载，
 * 但系统 `MediaMuxer` 封不进 MP4，表现出来就是「下完 20 分钟，合轨失败」。
 */
class BilibiliDashRulesTest {

    private fun video(id: Int, codecs: String, mime: String = "video/mp4") =
        DashTrack(id = id, codecs = codecs, mime = mime, url = "https://example.com/v$id.m4s")

    private fun audio(id: Int, codecs: String, mime: String = "audio/mp4") =
        DashTrack(id = id, codecs = codecs, mime = mime, url = "https://example.com/a$id.m4s")

    @Test
    fun picksHighestIdAmongMuxableVideoTracks() {
        val tracks = listOf(
            video(120, "avc1.640032"),
            video(80, "hev1.1.6.L150.90"),
            video(64, "avc1.640028")
        )
        assertEquals(120, BilibiliDashRules.pickVideo(tracks)?.id)
    }

    @Test
    fun skipsDolbyVisionVideoEvenIfItHasHighestId() {
        val tracks = listOf(
            video(126, "dvh1.08.07", mime = "video/dolby-vision"),
            video(120, "hev1.1.6.L150.90")
        )
        assertEquals(120, BilibiliDashRules.pickVideo(tracks)?.id)
    }

    @Test
    fun returnsNullWhenOnlyDolbyVisionTracksExist() {
        val tracks = listOf(
            video(126, "dvh1.08.07", mime = "video/dolby-vision"),
            video(127, "dva1.08.07", mime = "video/dolby-vision")
        )
        // 全杜比视界时返回 null：调用方要退回单文件低清，而不是硬合一个注定失败的轨
        assertNull(BilibiliDashRules.pickVideo(tracks))
    }

    @Test
    fun treatsMissingCodecsAsMuxable() {
        val tracks = listOf(video(80, codecs = "", mime = ""))
        assertEquals(80, BilibiliDashRules.pickVideo(tracks)?.id)
    }

    @Test
    fun prefersMuxableAudioOverHigherIdDolbyAudio() {
        val tracks = listOf(
            audio(30250, "ec-3"),
            audio(30280, "mp4a.40.2")
        )
        assertEquals(30280, BilibiliDashRules.pickAudio(tracks)?.id)
    }

    @Test
    fun fallsBackToHighestAudioWhenAllUnmuxable() {
        val tracks = listOf(
            audio(30250, "ec-3"),
            audio(30251, "ac-4")
        )
        // 全都封不进时退回 id 最大的一路，交给合轨阶段给出明确提示，而不是直接没有音轨
        assertEquals(30251, BilibiliDashRules.pickAudio(tracks)?.id)
    }

    @Test
    fun detectsDolbyVisionByCodecAndMime() {
        assertTrue(BilibiliDashRules.isDolbyVision("dvh1.08.07", ""))
        assertTrue(BilibiliDashRules.isDolbyVision("DVHE.05.06", ""))
        assertTrue(BilibiliDashRules.isDolbyVision("", "video/dolby-vision"))
        assertFalse(BilibiliDashRules.isDolbyVision("hev1.1.6.L150.90", "video/mp4"))
        assertFalse(BilibiliDashRules.isDolbyVision("avc1.640032", ""))
    }

    @Test
    fun rejectsFlacOpusAndDolbyAudio() {
        assertFalse(BilibiliDashRules.isMuxableAudio("fLaC", ""))
        assertFalse(BilibiliDashRules.isMuxableAudio("opus", ""))
        assertFalse(BilibiliDashRules.isMuxableAudio("ac-4", ""))
        assertTrue(BilibiliDashRules.isMuxableAudio("mp4a.40.2", ""))
        assertTrue(BilibiliDashRules.isMuxableAudio("", "audio/mp4"))
    }
}
