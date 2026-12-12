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

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class HistoryMigrationTest {

    @Test
    fun migration24To26CreatesHistoryAndPreservesAccountBookmarkAndDownload() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "history-migration-${UUID.randomUUID()}.db"
        var seed: AppDatabase? = null
        var migrated: AppDatabase? = null
        val account = QuarkAccountEntity(
            id = "quark-test",
            cookie = "migration-test-cookie",
            nickname = "Existing account",
            updatedAt = 100L,
            isPrimary = true,
            remark = "Preserve this account"
        )
        val bookmark = BookmarkEntity(
            id = 41L,
            link = "https://pan.quark.cn/s/existing",
            title = "Existing bookmark",
            platform = "QUARK",
            pwd = "1234",
            homePinned = true,
            homeLabel = "Saved",
            createTime = 101L
        )
        val download = DownloadTaskEntity(
            id = 42L,
            url = "https://example.com/existing.bin",
            fileName = "existing.bin",
            totalSize = 4096L,
            downloadedSize = 1024L,
            status = DownloadTaskEntity.STATUS_PAUSED,
            requestHeadersJson = "{\"Referer\":\"https://example.com/\"}",
            chunkCount = 2,
            plannedTotalSize = 4096L,
            platform = "QUARK",
            audioOnly = true,
            createTime = 102L
        )

        try {
            seed = Room.databaseBuilder(context, AppDatabase::class.java, databaseName).build()
            // Raw account DAO avoids depending on the production singleton's cipher wrapper.
            seed.rawQuarkAccountDao().upsert(account)
            seed.bookmarkDao().insert(bookmark)
            seed.downloadTaskDao().insert(download)
            seed.close()
            seed = null

            // Schema export is disabled. v25 adds resolve_history and v26 adds its cover/detail
            // columns, so remove that table from a fresh database to obtain the v24 schema.
            // A legacy identity marker ensures Room must run and validate the upgrade.
            SQLiteDatabase.openDatabase(
                context.getDatabasePath(databaseName).absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE
            ).use { legacy ->
                legacy.beginTransaction()
                try {
                    legacy.execSQL("DROP TABLE `resolve_history`")
                    legacy.execSQL(
                        "UPDATE `room_master_table` SET `identity_hash` = 'history-test-v24' WHERE `id` = 42"
                    )
                    legacy.version = 24
                    legacy.setTransactionSuccessful()
                } finally {
                    legacy.endTransaction()
                }
            }

            migrated = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
                .addMigrations(AppDatabase.MIGRATION_24_25, AppDatabase.MIGRATION_25_26)
                .build()
            val historyDao = migrated.historyDao()
            // The first query opens the actual file and invokes Room's full schema validation.
            assertTrue(historyDao.observeAll().first().isEmpty())
            assertEquals(26, migrated.openHelper.readableDatabase.version)
            assertEquals(account, migrated.rawQuarkAccountDao().getAccount())
            assertEquals(listOf(bookmark), migrated.bookmarkDao().observeAll().first())
            assertEquals(download, migrated.downloadTaskDao().get(download.id))

            val history = HistoryEntity(
                id = "VIDEO:BILIBILI:example",
                sourceType = HistoryEntity.SOURCE_VIDEO,
                platform = "BILIBILI",
                link = "https://www.bilibili.com/video/BV1234567890",
                title = "New history after upgrade",
                cover = "https://i0.hdslb.com/bfs/archive/example.jpg",
                detail = "2 个视频 · 1 张图片",
                lastResolvedAt = 103L
            )
            historyDao.record(history)
            assertEquals(listOf(history), historyDao.observeAll().first())

            val indexColumns = mutableListOf<String>()
            migrated.openHelper.readableDatabase.query(
                "PRAGMA index_info(`index_resolve_history_lastResolvedAt`)"
            ).use { cursor ->
                val nameColumn = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) indexColumns += cursor.getString(nameColumn)
            }
            assertEquals(listOf("lastResolvedAt"), indexColumns)
        } finally {
            seed?.close()
            migrated?.close()
            // This randomly named test fixture is the only on-disk database removed here.
            context.deleteDatabase(databaseName)
        }
    }
}
