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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface BookmarkDao {

    @Query("SELECT * FROM bookmark ORDER BY createTime DESC")
    fun observeAll(): Flow<List<BookmarkEntity>>

    /** 已添加到主页快捷方式的收藏 */
    @Query("SELECT * FROM bookmark WHERE homePinned = 1 ORDER BY createTime DESC")
    fun observeHomePinned(): Flow<List<BookmarkEntity>>

    /** 已出现的分类（去重），用于与预置分类合并展示 */
    @Query("SELECT DISTINCT category FROM bookmark ORDER BY category")
    fun observeCategories(): Flow<List<String>>

    @Insert
    suspend fun insert(bookmark: BookmarkEntity): Long

    /** 历史收藏去重用的事务内快照，不依赖界面订阅尚未刷新的状态。 */
    @Query("SELECT * FROM bookmark ORDER BY createTime DESC")
    suspend fun getAllForHistory(): List<BookmarkEntity>

    /** 查询与插入共享事务：连点只新增一次，已有分类和主页快捷方式配置保持原样。 */
    @Transaction
    suspend fun insertHistoryIfMissing(entry: HistoryEntity, title: String, category: String): Long {
        val existing = getAllForHistory().firstOrNull { it.matchesHistory(entry) }
        if (existing != null) return existing.id
        return insert(
            BookmarkEntity(
                link = entry.link.trim(),
                title = title.trim(),
                platform = entry.platform,
                pwd = entry.pwd,
                category = category.ifBlank { BookmarkEntity.DEFAULT_CATEGORY }
            )
        )
    }

    @Query("UPDATE bookmark SET category = :category WHERE id = :id")
    suspend fun updateCategory(id: Long, category: String)

    /** 添加 / 移除主页快捷方式 */
    @Query("UPDATE bookmark SET homePinned = :pinned WHERE id = :id")
    suspend fun updateHomePinned(id: Long, pinned: Boolean)

    /** 主页快捷方式色块的自定义文字（空串 = 自动取标题前几个字） */
    @Query("UPDATE bookmark SET homeLabel = :label WHERE id = :id")
    suspend fun updateHomeLabel(id: Long, label: String)

    @Query("DELETE FROM bookmark WHERE id = :id")
    suspend fun delete(id: Long)
}
