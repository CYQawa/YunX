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

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 成功解析的链接摘要；临时直链、请求头和分享会话令牌不写入历史。 */
@Entity(tableName = "resolve_history", indices = [Index(value = ["lastResolvedAt"])])
data class HistoryEntity(
    /** 平台与资源身份组成的稳定标识，重复解析更新原记录。 */
    @PrimaryKey
    val id: String,
    /** [SOURCE_DRIVE] / [SOURCE_VIDEO] / [SOURCE_GITHUB]，不随界面语言变化。 */
    val sourceType: String,
    /** 对应平台枚举的 name；展示名和图标由 UI 层映射。 */
    val platform: String,
    /** 能再次交给解析入口的分享链接或作品页，保留必要的查询参数。 */
    val link: String,
    val pwd: String = "",
    val title: String = "",
    val author: String = "",
    /** 视频封面快照；网盘/GitHub 为空。仅保存展示地址，不保存直链或请求头。 */
    val cover: String = "",
    /** 轻量摘要（如「3 个视频 · 2 张图片」「12 项文件」），旧记录为空。 */
    val detail: String = "",
    /** 最近一次成功解析时间（Unix 毫秒）。 */
    val lastResolvedAt: Long
) {
    companion object {
        const val SOURCE_DRIVE = "DRIVE"
        const val SOURCE_VIDEO = "VIDEO"
        const val SOURCE_GITHUB = "GITHUB"
        /** 与 Flutter 解析历史保持一致，避免两端保留策略不同。 */
        const val MAX_ENTRIES = 200
    }
}
