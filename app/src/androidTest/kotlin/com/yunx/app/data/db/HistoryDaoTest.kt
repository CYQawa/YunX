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

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryDaoTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: HistoryDao

    @Before
    fun createDatabase() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java
        ).build()
        dao = database.historyDao()
    }

    @After
    fun closeDatabase() {
        database.close()
    }

    @Test
    fun freshHistoryIsEmptyAndAllSourcesSortByTimeThenDescendingId() = runBlocking {
        assertTrue(dao.observeAll().first().isEmpty())
        val drive = entry("a", 10L)
        val video = entry("b", 20L).copy(
            sourceType = HistoryEntity.SOURCE_VIDEO,
            platform = "BILIBILI"
        )
        val github = entry("c", 20L).copy(
            sourceType = HistoryEntity.SOURCE_GITHUB,
            platform = "GITHUB"
        )

        dao.record(video)
        dao.record(drive)
        dao.record(github)

        assertEquals(listOf(github, video, drive), dao.observeAll().first())
    }

    @Test
    fun repeatedIdReplacesMetadataAndMovesRecordToMostRecentPosition() = runBlocking {
        val original = entry("same-share", 10L)
        val other = entry("other-share", 20L)
        dao.record(original)
        dao.record(other)
        val refreshed = original.copy(
            link = "https://pan.quark.cn/s/same-share?pwd=new1",
            pwd = "new1",
            title = "Updated title",
            author = "Updated author",
            cover = "https://example.com/cover.jpg",
            detail = "1080P · 3 个文件",
            lastResolvedAt = 30L
        )

        dao.record(refreshed)

        assertEquals(listOf(refreshed, other), dao.observeAll().first())
    }

    @Test
    fun recordKeepsAtMost200EntriesAndUsesIdToBreakEqualTimeCutoff() = runBlocking {
        repeat(HistoryEntity.MAX_ENTRIES + 3) { index ->
            dao.record(entry(index.toString().padStart(4, '0'), 10L))
        }
        val retained = dao.observeAll().first()
        assertEquals(HistoryEntity.MAX_ENTRIES, retained.size)
        assertEquals("0202", retained.first().id)
        assertEquals("0003", retained.last().id)

        // A refreshed existing row must stay unique while moving ahead of the equal-time group.
        val refreshed = entry("0003", 20L)
        dao.record(refreshed)
        assertEquals(refreshed, dao.observeAll().first().first())
        assertEquals(HistoryEntity.MAX_ENTRIES, dao.observeAll().first().size)

        // A newly parsed link replaces the oldest retained row, keeping the fixed limit.
        val latest = entry("newest", 30L)
        dao.record(latest)
        val updated = dao.observeAll().first()
        assertEquals(HistoryEntity.MAX_ENTRIES, updated.size)
        assertEquals(latest, updated.first())
        assertFalse(updated.any { it.id == "0004" })
    }

    @Test
    fun failedPruneRollsBackTheInsertedRecord() = runBlocking {
        repeat(HistoryEntity.MAX_ENTRIES) { index ->
            dao.insert(entry(index.toString(), index.toLong()))
        }
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER `fail_history_prune` BEFORE DELETE ON `resolve_history` " +
                "BEGIN SELECT RAISE(ABORT, 'test prune failure'); END"
        )

        var failed = false
        try {
            dao.record(entry("must-roll-back", 1000L))
        } catch (error: SQLiteException) {
            failed = true
        }

        assertTrue("The pruning trigger must reject the transaction", failed)
        val retained = dao.observeAll().first()
        assertEquals(HistoryEntity.MAX_ENTRIES, retained.size)
        assertFalse(retained.any { it.id == "must-roll-back" })
    }

    @Test
    fun deleteAndClearAffectHistoryWithoutDeletingBookmarks() = runBlocking {
        val bookmark = BookmarkEntity(
            id = 42L,
            link = "https://pan.quark.cn/s/bookmarked",
            title = "Existing bookmark",
            createTime = 1L
        )
        database.bookmarkDao().insert(bookmark)
        val first = entry("first", 10L)
        val second = entry("second", 20L)
        dao.record(first)
        dao.record(second)

        dao.delete(first.id)
        assertEquals(listOf(second), dao.observeAll().first())
        dao.clear()

        assertTrue(dao.observeAll().first().isEmpty())
        assertEquals(listOf(bookmark), database.bookmarkDao().observeAll().first())
    }

    @Test
    fun deleteManyRemovesOnlySelectedHistoryAndKeepsBookmarks() = runBlocking {
        val first = entry("first", 10L)
        val second = entry("second", 20L)
        val third = entry("third", 30L)
        val bookmark = BookmarkEntity(
            id = 42L,
            link = first.link,
            title = "保留已收藏的链接",
            createTime = 1L
        )
        database.bookmarkDao().insert(bookmark)
        dao.record(first)
        dao.record(second)
        dao.record(third)

        // 重复和缺失的标识不应虚增删除条数，未选中的记录与同链接收藏均须保留。
        val deletedCount = dao.deleteMany(listOf(first.id, second.id, first.id, "missing"))

        assertEquals(2, deletedCount)
        assertEquals(listOf(third), dao.observeAll().first())
        assertEquals(listOf(bookmark), database.bookmarkDao().observeAll().first())
    }

    @Test
    fun deleteManyWithMissingOrEmptyIdsLeavesHistoryUnchanged() = runBlocking {
        val first = entry("first", 10L)
        val second = entry("second", 20L)
        dao.record(first)
        dao.record(second)
        val expected = listOf(second, first)

        assertEquals(0, dao.deleteMany(emptyList()))
        assertEquals(expected, dao.observeAll().first())
        assertEquals(0, dao.deleteMany(listOf("missing", "also-missing")))
        assertEquals(expected, dao.observeAll().first())
    }

    @Test
    fun failedDeleteManyRollsBackTheWholeBatch() = runBlocking {
        val first = entry("first", 10L)
        val blocked = entry("blocked", 20L)
        val third = entry("third", 30L)
        dao.record(first)
        dao.record(blocked)
        dao.record(third)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER `fail_history_batch_delete` BEFORE DELETE ON `resolve_history` " +
                "WHEN OLD.id = 'blocked' " +
                "BEGIN SELECT RAISE(ABORT, 'test batch delete failure'); END"
        )

        // 任一行删除失败时，不能留下只删除了部分选中项的结果。
        var failed = false
        try {
            dao.deleteMany(listOf(first.id, blocked.id, third.id))
        } catch (error: SQLiteException) {
            failed = true
        }

        assertTrue("触发器应拒绝整批删除", failed)
        assertEquals(listOf(third, blocked, first), dao.observeAll().first())
    }

    private fun entry(id: String, time: Long) = HistoryEntity(
        id = id,
        sourceType = HistoryEntity.SOURCE_DRIVE,
        platform = "QUARK",
        link = "https://pan.quark.cn/s/$id",
        lastResolvedAt = time
    )
}
