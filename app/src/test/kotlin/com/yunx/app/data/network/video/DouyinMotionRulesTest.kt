package com.yunx.app.data.network.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 动图资源与图片的配对规则（纯 Kotlin，不依赖 Android）。
 *
 * 背景：抖音图集的每张图都可能带一段「会动的那一半」（实况图）。数据里没有时，
 * 解析器会用页面里 `<video>` 的 `currentSrc` 兜底 —— 兜底规则一旦放宽，就会出现
 * 「多图作品全被配上同一段视频」这种错配，下出来的动态照片一打开就是别人的画面。
 */
class DouyinMotionRulesTest {

    @Test
    fun attachesDomVideoWhenSingleImageAndSingleVideo() {
        val merged = DouyinMotionRules.mergeDomMotions(
            images = 1,
            motions = listOf(""),
            domMotions = listOf("https://v3-dy.douyinvod.com/abc/video.mp4")
        )
        assertEquals(listOf("https://v3-dy.douyinvod.com/abc/video.mp4"), merged)
    }

    @Test
    fun doesNotBorrowDomVideoForMultiImageWork() {
        val merged = DouyinMotionRules.mergeDomMotions(
            images = 3,
            motions = emptyList(),
            domMotions = listOf("https://v3-dy.douyinvod.com/abc/video.mp4")
        )
        assertEquals(listOf("", "", ""), merged)
    }

    @Test
    fun keepsDataSourceMotionInsteadOfDomFallback() {
        val merged = DouyinMotionRules.mergeDomMotions(
            images = 1,
            motions = listOf("https://data-source/motion.mp4"),
            domMotions = listOf("https://v3-dy.douyinvod.com/abc/video.mp4")
        )
        assertEquals(listOf("https://data-source/motion.mp4"), merged)
    }

    @Test
    fun padsShortMotionListToImageCount() {
        val merged = DouyinMotionRules.mergeDomMotions(
            images = 3,
            motions = listOf("https://data-source/motion.mp4"),
            domMotions = emptyList()
        )
        assertEquals(listOf("https://data-source/motion.mp4", "", ""), merged)
    }

    @Test
    fun ignoresBlankDomEntries() {
        val merged = DouyinMotionRules.mergeDomMotions(
            images = 1,
            motions = listOf(""),
            domMotions = listOf("", "   ")
        )
        assertEquals(listOf(""), merged)
    }

    @Test
    fun returnsEmptyListWhenWorkHasNoImage() {
        assertTrue(
            DouyinMotionRules.mergeDomMotions(
                images = 0,
                motions = listOf("https://data-source/motion.mp4"),
                domMotions = listOf("https://v3-dy.douyinvod.com/abc/video.mp4")
            ).isEmpty()
        )
    }

    @Test
    fun truncatesMotionListLongerThanImageCount() {
        val merged = DouyinMotionRules.mergeDomMotions(
            images = 1,
            motions = listOf("https://data-source/1.mp4", "https://data-source/2.mp4"),
            domMotions = emptyList()
        )
        assertEquals(listOf("https://data-source/1.mp4"), merged)
    }
}
