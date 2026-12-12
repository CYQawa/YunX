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

import com.yunx.app.data.network.GitHubLinkParser
import com.yunx.app.data.network.GitHubLinkType
import com.yunx.app.data.network.ShareLinkParser
import com.yunx.app.data.network.video.VideoLinkParser
import java.net.URI
import java.util.Locale

/** 历史页状态与收藏去重共用资源判等，兼容旧收藏未保存平台标签的情况。 */
internal fun BookmarkEntity.matchesHistory(entry: HistoryEntity): Boolean {
    val bookmarkLink = link.trim()
    val historyLink = entry.link.trim()
    if (bookmarkLink.isBlank() || historyLink.isBlank()) return false
    val bookmarkIdentity = historyBookmarkIdentity(bookmarkLink, entry.sourceType)
    val historyIdentity = historyBookmarkIdentity(historyLink, entry.sourceType)
    return if (bookmarkIdentity != null && historyIdentity != null) {
        bookmarkIdentity == historyIdentity
    } else {
        // 短链尚未展开或链接未知时，仅比较原文，不能把两个没有作品 ID 的短链视作相同资源。
        bookmarkLink == historyLink
    }
}

private data class HistoryBookmarkIdentity(
    val platform: String,
    val kind: String,
    val resource: List<String>
)

private fun historyBookmarkIdentity(link: String, sourceType: String): HistoryBookmarkIdentity? =
    when (sourceType) {
        HistoryEntity.SOURCE_DRIVE -> ShareLinkParser.parse(link)?.let {
            HistoryBookmarkIdentity(it.platform.name, "share", listOf(it.shareId))
        }
        HistoryEntity.SOURCE_VIDEO -> VideoLinkParser.parse(link)
            ?.takeUnless { it.isShortLink || it.id.isBlank() }
            ?.let { HistoryBookmarkIdentity(it.platform.name, it.kind, listOf(it.id)) }
        HistoryEntity.SOURCE_GITHUB -> when (val parsed = GitHubLinkParser.parse(link)) {
            is GitHubLinkType.Repository -> HistoryBookmarkIdentity(
                "GITHUB", "repository", listOf(parsed.owner.lowercase(Locale.ROOT), parsed.repo.lowercase(Locale.ROOT))
            )
            is GitHubLinkType.Account -> HistoryBookmarkIdentity(
                "GITHUB", "account", listOf(parsed.owner.lowercase(Locale.ROOT))
            )
            is GitHubLinkType.DirectFile -> gitHubFileIdentity(parsed.url)
            null -> null
        }
        else -> null
    }

/** 文件按 owner/repo 与 ref/tag/路径匹配；只有账号和仓库名忽略大小写，文件路径保持原样。 */
private fun gitHubFileIdentity(url: String): HistoryBookmarkIdentity? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    val segments = uri.rawPath.orEmpty().removePrefix("/").split('/')
    if (segments.size < 4) return null
    val owner = segments[0].lowercase(Locale.ROOT)
    val repo = segments[1].lowercase(Locale.ROOT)
    val (kind, path) = when {
        host == "raw.githubusercontent.com" -> "raw" to segments.drop(2)
        host == "github.com" && segments[2].equals("raw", ignoreCase = true) ->
            "raw" to segments.drop(3)
        host == "github.com" && segments[2].equals("releases", ignoreCase = true) &&
            segments.getOrNull(3).equals("download", ignoreCase = true) ->
            "release" to segments.drop(4)
        else -> return null
    }
    return HistoryBookmarkIdentity("GITHUB", kind, listOf(owner, repo) + path)
}
