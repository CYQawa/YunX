package com.yunx.app.data.network.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 抖音清晰度阶梯的纯逻辑单测（不联网、不碰 Android）。
 *
 * 这些用例覆盖的是「改写直链」这一步最容易出错的地方：起点档位、参数替换、以及
 * 成品 mp4 直链不能被当成 play 端点改写。
 */
class DouyinQualityTest {

    @Test
    fun startRatioFollowsSourceHeight() {
        assertEquals("4k", DouyinQuality.startRatio(2160))
        assertEquals("4k", DouyinQuality.startRatio(2000))
        assertEquals("1080p", DouyinQuality.startRatio(1936))
        assertEquals("1080p", DouyinQuality.startRatio(1080))
        assertEquals("720p", DouyinQuality.startRatio(720))
        assertEquals("540p", DouyinQuality.startRatio(540))
        assertEquals("360p", DouyinQuality.startRatio(360))
        // 拿不到源高（字段缺失）时从 720p 起：不比改动前（页面直链就是 720p）差，也不会误标档位
        assertEquals("720p", DouyinQuality.startRatio(0))
    }

    @Test
    fun ladderStartsAtSourceAndGoesDown() {
        assertEquals(listOf("1080p", "720p", "540p"), DouyinQuality.ladder(1080))
        assertEquals(listOf("4k", "1080p", "720p"), DouyinQuality.ladder(2160))
        assertEquals(listOf("360p"), DouyinQuality.ladder(360))
    }

    @Test
    fun ladderStopsAtLowestTierAndHonoursCount() {
        // count 只是上限：1080 起点往下只剩 4 档（含 360p），不能凭空造档
        assertEquals(4, DouyinQuality.ladder(1080, count = 10).size)
        assertEquals(3, DouyinQuality.ladder(1080).size)
        assertTrue(DouyinQuality.ladder(1080, count = 0).isEmpty())
    }

    @Test
    fun withRatioRewritesExistingParameter() {
        val url = "https://aweme.snssdk.com/aweme/v1/play/?line=0&ratio=720p&video_id=v0300fg"
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?line=0&ratio=1080p&video_id=v0300fg",
            DouyinQuality.withRatio(url, "1080p")
        )
        // ratio 在第一参数位置（?ratio=…）也要能换掉
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?ratio=4k&video_id=abc",
            DouyinQuality.withRatio(
                "https://aweme.snssdk.com/aweme/v1/play/?ratio=720p&video_id=abc",
                "4k"
            )
        )
    }

    @Test
    fun withRatioAppendsWhenMissing() {
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?video_id=abc&ratio=4k",
            DouyinQuality.withRatio("https://aweme.snssdk.com/aweme/v1/play/?video_id=abc", "4k")
        )
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?ratio=720p",
            DouyinQuality.withRatio("https://aweme.snssdk.com/aweme/v1/play/", "720p")
        )
    }

    @Test
    fun supportsRatioOnlyForPlayEndpoint() {
        assertTrue(DouyinQuality.supportsRatio("https://aweme.snssdk.com/aweme/v1/play/?video_id=a"))
        assertFalse(DouyinQuality.supportsRatio("https://v3-dy-o.douyinvod.com/abc/video.mp4"))
    }

    @Test
    fun labelIsUpperCased() {
        assertEquals("1080P", DouyinQuality.label("1080p"))
        assertEquals("4K", DouyinQuality.label("4k"))
    }
}
