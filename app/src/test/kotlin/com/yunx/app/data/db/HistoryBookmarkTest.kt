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

package com.yunx.app.data.db

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 收藏状态与写入去重必须遵守同一资源身份规则，无需 Android 或数据库。 */
class HistoryBookmarkTest {

    @Test
    fun driveMatchesShareIdentityAcrossAliasAndPasswordChanges() {
        // 旧收藏的平台字段可能为空；仍能从链接提取平台与资源身份。
        val bookmark = BookmarkEntity(
            link = "分享 https://www.123pan.com/s/2785Vv-T4Ded?pwd=old1 提取码：old1"
        )
        val history = entry(
            "https://www.123865.com/s/2785Vv-T4Ded?pwd=new2&from=share",
            platform = "PAN123"
        )
        assertTrue(bookmark.matchesHistory(history))
    }

    @Test
    fun driveDistinguishesPlatformAndCaseSensitiveShareId() {
        val bookmark = BookmarkEntity(link = "https://pan.quark.cn/s/Abc123")
        assertFalse(bookmark.matchesHistory(entry("https://drive.uc.cn/s/Abc123", platform = "UC")))
        assertFalse(bookmark.matchesHistory(entry("https://pan.quark.cn/s/abc123")))
    }

    @Test
    fun videoMatchesByPlatformKindAndCaseSensitiveWorkId() {
        val bookmark = BookmarkEntity(link = "https://www.bilibili.com/video/BV1xx411c7mD?from=share")
        val history = entry(
            "https://m.bilibili.com/video/BV1xx411c7mD?share_source=copy",
            source = HistoryEntity.SOURCE_VIDEO,
            platform = "BILIBILI"
        )
        assertTrue(bookmark.matchesHistory(history))
        assertFalse(bookmark.matchesHistory(history.copy(link = "https://www.bilibili.com/video/BV1xx411c7md")))

        val tv = BookmarkEntity(link = "https://weibo.com/tv/show/1034:123456?mid=7654321")
        assertFalse(
            tv.matchesHistory(
                entry("https://weibo.cn/status/7654321", HistoryEntity.SOURCE_VIDEO, "WEIBO")
            )
        )
    }

    @Test
    fun shortAndUnknownLinksOnlyMatchTrimmedOriginalText() {
        val short = BookmarkEntity(link = "  https://b23.tv/AbC123  ")
        val history = entry("https://b23.tv/AbC123", HistoryEntity.SOURCE_VIDEO, "BILIBILI")
        assertTrue(short.matchesHistory(history))
        assertFalse(short.matchesHistory(history.copy(link = "https://b23.tv/AbC124")))
        assertFalse(short.matchesHistory(history.copy(link = "https://b23.tv/abc123")))
        assertFalse(short.matchesHistory(history.copy(link = "https://www.bilibili.com/video/BV1xx411c7mD")))

        val unknown = BookmarkEntity(link = " https://example.com/file?key=one ")
        assertTrue(unknown.matchesHistory(entry("https://example.com/file?key=one")))
        assertFalse(unknown.matchesHistory(entry("https://example.com/file?key=two")))
        assertFalse(BookmarkEntity(link = " ").matchesHistory(entry(" ")))
    }

    @Test
    fun gitHubRepositoryAndAccountIgnoreNameCaseButKeepResourceType() {
        val repository = BookmarkEntity(link = "https://github.com/CYQawa/YunX/tree/master")
        val history = entry("https://github.com/cyqawa/yunx", HistoryEntity.SOURCE_GITHUB, "GITHUB")
        assertTrue(repository.matchesHistory(history))
        assertFalse(repository.matchesHistory(history.copy(link = "https://github.com/CYQawa")))
        assertFalse(repository.matchesHistory(history.copy(link = "https://github.com/CYQawa/Other")))

        val account = BookmarkEntity(link = "https://github.com/CYQawa/")
        assertTrue(account.matchesHistory(history.copy(link = "https://github.com/cyqawa")))
    }

    @Test
    fun gitHubRawAliasesMatchWhileRefAndFileNamesRemainCaseSensitive() {
        val bookmark = BookmarkEntity(link = "https://github.com/CYQawa/YunX/raw/master/README.md")
        val history = entry(
            "https://raw.githubusercontent.com/cyqawa/yunx/master/README.md?download=1",
            HistoryEntity.SOURCE_GITHUB,
            "GITHUB"
        )
        assertTrue(bookmark.matchesHistory(history))
        assertFalse(bookmark.matchesHistory(history.copy(link = "https://raw.githubusercontent.com/cyqawa/yunx/master/readme.md")))
        assertFalse(bookmark.matchesHistory(history.copy(link = "https://raw.githubusercontent.com/cyqawa/yunx/Master/README.md")))
        assertFalse(bookmark.matchesHistory(history.copy(link = "https://github.com/cyqawa/yunx/blob/master/README.md")))
    }

    @Test
    fun gitHubReleaseFilesKeepTagAndFileIdentity() {
        val bookmark = BookmarkEntity(link = "https://github.com/CYQawa/YunX/releases/download/v1/Client.apk")
        val history = entry(
            "https://github.com/cyqawa/yunx/releases/download/v1/Client.apk",
            HistoryEntity.SOURCE_GITHUB,
            "GITHUB"
        )
        assertTrue(bookmark.matchesHistory(history))
        assertFalse(bookmark.matchesHistory(history.copy(link = "https://github.com/cyqawa/yunx/releases/download/v2/Client.apk")))
        assertFalse(bookmark.matchesHistory(history.copy(link = "https://github.com/cyqawa/yunx/releases/download/v1/client.apk")))
    }

    private fun entry(
        link: String,
        source: String = HistoryEntity.SOURCE_DRIVE,
        platform: String = "QUARK"
    ) = HistoryEntity(
        id = "history-test",
        sourceType = source,
        platform = platform,
        link = link,
        lastResolvedAt = 1L
    )
}
