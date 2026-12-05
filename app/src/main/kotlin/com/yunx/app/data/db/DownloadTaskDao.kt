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
import kotlinx.coroutines.flow.Flow

/**
 * 下载页列表的**轻量投影**：不含 [DownloadTaskEntity] 里的 5 个大字段
 * （`requestHeadersJson` / `altSourcesJson` / `mergeAudioUrl` / `mergeAudioHeadersJson` / `motionUrl`）。
 *
 * ★ 为什么需要它（issue #306）：下载页用 `SELECT *` 一次性拉全部任务时，这些 JSON/直链字段
 *   单行就有数 KB（Cookie 头、多源直链、音轨头）。历史任务累积到几百条后，SQLite 的
 *   CursorWindow（默认 2MB）扩容失败会抛
 *   `IllegalStateException: Couldn't read row N, col 1 from CursorWindow`，直接把主进程打崩。
 *   列表只展示进度/状态/文件名，大字段在真正需要时按 id 单独取（[DownloadTaskDao.get]）。
 */
data class DownloadTaskSummary(
    val id: Long,
    val url: String,
    val fileName: String,
    val totalSize: Long,
    val downloadedSize: Long,
    val status: Int,
    val errorMsg: String,
    val savePath: String,
    val chunkCount: Int,
    val plannedTotalSize: Long,
    val cleanupId: String,
    val platform: String,
    val engineTaskId: String,
    val audioOnly: Boolean,
    val avgSpeed: Long,
    val createTime: Long
) {
    /**
     * 还原成 UI 使用的 [DownloadTaskEntity]。
     *
     * 大字段一律留空：下载执行链路只从 [DownloadTaskDao.get] 读完整行，不会消费这里的结果。
     * 界面需要的 `url` 仍保留（复制直链、磁力任务识别）。
     */
    fun toUiEntity(): DownloadTaskEntity = DownloadTaskEntity(
        id = id,
        url = url,
        fileName = fileName,
        totalSize = totalSize,
        downloadedSize = downloadedSize,
        status = status,
        errorMsg = errorMsg,
        savePath = savePath,
        chunkCount = chunkCount,
        plannedTotalSize = plannedTotalSize,
        cleanupId = cleanupId,
        platform = platform,
        engineTaskId = engineTaskId,
        audioOnly = audioOnly,
        avgSpeed = avgSpeed,
        createTime = createTime
    )
}

@Dao
interface DownloadTaskDao {

    /**
     * 下载页任务流：显式列名，**不读** 5 个大字段。
     *
     * ★ 不要改回 `SELECT *`：issue #306 的 CursorWindow NO_MEMORY 崩溃就是这样触发的。
     */
    @Query(
        "SELECT id, url, fileName, totalSize, downloadedSize, status, errorMsg, savePath, " +
            "chunkCount, plannedTotalSize, cleanupId, platform, engineTaskId, audioOnly, " +
            "avgSpeed, createTime FROM download_task ORDER BY createTime DESC"
    )
    fun observeSummaries(): Flow<List<DownloadTaskSummary>>

    /** 兜底查询：投影仍放不下时（历史任务以千计时）只取最近 [limit] 条，保证列表能渲染。 */
    @Query(
        "SELECT id, url, fileName, totalSize, downloadedSize, status, errorMsg, savePath, " +
            "chunkCount, plannedTotalSize, cleanupId, platform, engineTaskId, audioOnly, " +
            "avgSpeed, createTime FROM download_task ORDER BY createTime DESC LIMIT :limit"
    )
    fun observeRecentSummaries(limit: Int): Flow<List<DownloadTaskSummary>>

    @Insert
    suspend fun insert(task: DownloadTaskEntity): Long

    @Query("SELECT * FROM download_task WHERE id = :id")
    suspend fun get(id: Long): DownloadTaskEntity?

    @Query("UPDATE download_task SET status = :status, downloadedSize = :downloadedSize, totalSize = :totalSize WHERE id = :id")
    suspend fun updateProgress(id: Long, status: Int, downloadedSize: Long, totalSize: Long)

    @Query("UPDATE download_task SET chunkCount = :chunkCount, plannedTotalSize = :totalSize WHERE id = :id")
    suspend fun updatePlan(id: Long, chunkCount: Int, totalSize: Long)

    @Query("UPDATE download_task SET requestHeadersJson = :encryptedHeaders WHERE id = :id")
    suspend fun updateRequestHeaders(id: Long, encryptedHeaders: String)

    @Query("UPDATE download_task SET status = 2 WHERE status = 1 OR status = 0")
    suspend fun markInterruptedAsPaused()

    @Query("UPDATE download_task SET status = :status WHERE id = :id")
    suspend fun updateStatus(id: Long, status: Int)

    @Query("UPDATE download_task SET errorMsg = :errorMsg WHERE id = :id")
    suspend fun updateError(id: Long, errorMsg: String)

    @Query("UPDATE download_task SET status = :status, savePath = :savePath, avgSpeed = :avgSpeed WHERE id = :id")
    suspend fun complete(id: Long, status: Int, savePath: String, avgSpeed: Long = 0L)

    @Query("DELETE FROM download_task WHERE id = :id")
    suspend fun delete(id: Long)

    /** 记下这条任务对应的 Gopeed 引擎任务 ID（走引擎下载时才写） */
    @Query("UPDATE download_task SET engineTaskId = :engineTaskId WHERE id = :id")
    suspend fun updateEngineTaskId(id: Long, engineTaskId: String)

    /** 磁力任务完成时把占位显示名换成真正的种子名（种子名要等引擎解析出元数据才有） */
    @Query("UPDATE download_task SET fileName = :name WHERE id = :id")
    suspend fun updateFileName(id: Long, name: String)

    /** 还在引擎里跑、需要同步进度的任务（已完成/失败的不再同步） */
    @Query(
        "SELECT * FROM download_task WHERE engineTaskId != '' " +
            "AND status != 3 AND status != 4"
    )
    suspend fun listSyncableEngineTasks(): List<DownloadTaskEntity>
}
