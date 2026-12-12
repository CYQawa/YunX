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
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface HistoryDao {

    @Query("SELECT * FROM resolve_history ORDER BY lastResolvedAt DESC, id DESC")
    fun observeAll(): Flow<List<HistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: HistoryEntity)

    /** 写入和裁剪共享事务，避免并发解析让记录数超过上限。 */
    @Transaction
    suspend fun record(entry: HistoryEntity) {
        insert(entry)
        prune(HistoryEntity.MAX_ENTRIES)
    }

    @Query(
        "DELETE FROM resolve_history WHERE id NOT IN " +
            "(SELECT id FROM resolve_history ORDER BY lastResolvedAt DESC, id DESC LIMIT :limit)"
    )
    suspend fun prune(limit: Int)

    @Query("DELETE FROM resolve_history WHERE id = :id")
    suspend fun delete(id: String)

    /** 单条语句原子删除选中的历史；空列表不删除任何记录，返回实际删除条数。 */
    @Query("DELETE FROM resolve_history WHERE id IN (:ids)")
    suspend fun deleteMany(ids: List<String>): Int

    @Query("DELETE FROM resolve_history")
    suspend fun clear()
}
