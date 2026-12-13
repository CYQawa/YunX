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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoLinkParserTest {

    @Test
    fun parsesBilibiliVideoWithLocalePath() {
        // #288 的短链展开后带 zh-Hant，BV 号必须与普通链接一致。
        for (locale in listOf("zh-Hant", "zh-Hans", "zh-TW", "en")) {
            val url = "https://www.bilibili.com/$locale/video/BV1BD4h6XEbG?p=1"
            val parsed = VideoLinkParser.parse("分享视频：$url。")!!
            assertEquals(url, parsed.url)
            assertEquals(VideoPlatform.BILIBILI, parsed.platform)
            assertEquals("video", parsed.kind)
            assertEquals("BV1BD4h6XEbG", parsed.id)
            assertFalse(parsed.isShortLink)
            assertTrue(VideoLinkParser.looksLikeVideoLink(url))
        }
    }

    @Test
    fun preservesBilibiliVideoIdsWithoutLocale() {
        for (id in listOf("BV1BD4h6XEbG", "av170001")) {
            val parsed = VideoLinkParser.parse("https://www.bilibili.com/video/$id")!!
            assertEquals(VideoPlatform.BILIBILI, parsed.platform)
            assertEquals(id, parsed.id)
            assertFalse(parsed.isShortLink)
        }
    }

    @Test
    fun parsesBilibiliAvIdWithLocalePath() {
        val parsed = VideoLinkParser.parse("https://www.bilibili.com/zh-Hant/video/av170001")!!
        assertEquals("av170001", parsed.id)
    }

    @Test
    fun keepsBilibiliShortLinksForRedirectExpansion() {
        for (url in listOf("https://b23.tv/EtxEUnB", "https://b23.tv/WHaBZKe")) {
            val parsed = VideoLinkParser.parse(url)!!
            assertEquals(VideoPlatform.BILIBILI, parsed.platform)
            assertEquals("", parsed.id)
            assertTrue(parsed.isShortLink)
        }
    }

    @Test
    fun doesNotTreatUnrelatedPathsAsBilibiliVideos() {
        assertNull(VideoLinkParser.parse("https://www.bilibili.com/watchlater/video/BV1BD4h6XEbG"))
        assertNull(VideoLinkParser.parse("https://www.bilibili.tv/en/video/123456"))
        assertNull(VideoLinkParser.parse("https://example.com/zh-Hant/video/BV1BD4h6XEbG"))
    }
}