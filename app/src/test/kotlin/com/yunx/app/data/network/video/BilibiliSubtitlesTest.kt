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
import org.junit.Test

class BilibiliSubtitlesTest {

    @Test
    fun timestamp_formatsHoursMinutesSecondsAndMillis() {
        assertEquals("00:00:00,000", BilibiliSubtitles.timestamp(0.0))
        assertEquals("00:00:02,500", BilibiliSubtitles.timestamp(2.5))
        assertEquals("01:02:03,456", BilibiliSubtitles.timestamp(3600.0 + 123.456))
    }

    @Test
    fun timestamp_roundsToNearestMillisecond() {
        // 浮点秒转毫秒要四舍五入，截断会普遍早 0–1 ms，长字幕会累积播放不同步
        assertEquals("00:00:01,005", BilibiliSubtitles.timestamp(1.0049))
        assertEquals("00:00:00,000", BilibiliSubtitles.timestamp(-1.0))
    }

    @Test
    fun toSrt_numbersCuesStartingAtOneWithBlankLineBetween() {
        val srt = BilibiliSubtitles.toSrt(
            listOf(
                BilibiliSubtitles.Cue(0.0, 2.5, "你好"),
                BilibiliSubtitles.Cue(2.5, 4.0, "世界")
            )
        )
        assertEquals(
            "1\n00:00:00,000 --> 00:00:02,500\n你好\n\n" +
                "2\n00:00:02,500 --> 00:00:04,000\n世界\n\n",
            srt
        )
    }

    @Test
    fun toSrt_emptyCuesProducesEmptyText() {
        assertEquals("", BilibiliSubtitles.toSrt(emptyList()))
    }
}
