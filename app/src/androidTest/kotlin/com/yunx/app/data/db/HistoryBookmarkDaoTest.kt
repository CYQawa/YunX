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

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 历史收藏与原收藏共用数据库，去重不能覆盖分类和主页设置。 */
@RunWith(AndroidJUnit4::class)
class HistoryBookmarkDaoTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: BookmarkDao

    @Before
    fun openDatabase() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java
        ).build()
        dao = database.bookmarkDao()
    }

    @After
    fun closeDatabase() = database.close()

    @Test
    fun existingBookmarkPreservesTitleCategoryAndHomeSettings() = runBlocking {
        val original = BookmarkEntity(
            id = 41L,
            link = "https://pan.quark.cn/s/Abc123?pwd=old1",
            title = "原收藏标题",
            pwd = "old1",
            category = "自定义分类",
            homePinned = true,
            homeLabel = "主页文字"
        )
        dao.insert(original)
        val history = entry().copy(link = "https://pan.quark.cn/s/Abc123?pwd=new2&from=share")
        assertEquals(original.id, dao.insertHistoryIfMissing(history, "历史标题", "文档"))
        assertEquals(listOf(original), dao.observeAll().first())
        assertEquals(listOf(original), dao.observeHomePinned().first())
    }

    @Test
    fun concurrentSavesInsertOnceAndPreservePassword() = runBlocking {
        val history = entry()
        val ids = coroutineScope {
            List(8) { async { dao.insertHistoryIfMissing(history, "标题", "软件") } }.awaitAll()
        }
        assertEquals(1, ids.distinct().size)
        val saved = dao.observeAll().first().single()
        assertEquals(history.link, saved.link)
        assertEquals(history.pwd, saved.pwd)
        assertEquals(history.platform, saved.platform)
        assertEquals("标题", saved.title)
        assertEquals("软件", saved.category)
        dao.updateHomePinned(saved.id, true)
        assertEquals(listOf(saved.copy(homePinned = true)), dao.observeHomePinned().first())
        dao.updateCategory(saved.id, "原收藏页修改")
        assertEquals("原收藏页修改", dao.observeAll().first().single().category)
    }

    @Test
    fun videoBookmarksRemainIndependentOfHistoryDeletionAndCanBeAddedAgain() = runBlocking {
        val video = entry().copy(
            sourceType = HistoryEntity.SOURCE_VIDEO,
            platform = "BILIBILI",
            link = "https://www.bilibili.com/video/BV1xx411c7mD",
            pwd = ""
        )
        database.historyDao().record(video)
        val id = dao.insertHistoryIfMissing(video, "视频标题", "视频")
        val saved = dao.observeAll().first().single()
        assertTrue(saved.matchesHistory(video))
        database.historyDao().deleteMany(listOf(video.id))
        assertEquals(listOf(saved), dao.observeAll().first())
        dao.delete(id)
        assertTrue(dao.observeAll().first().isEmpty())
        dao.insertHistoryIfMissing(video, "再次收藏", "视频")
        assertEquals("再次收藏", dao.observeAll().first().single().title)
    }

    private fun entry() = HistoryEntity(
        id = "test-history",
        sourceType = HistoryEntity.SOURCE_DRIVE,
        platform = "QUARK",
        link = "https://pan.quark.cn/s/Abc123",
        pwd = "a1b2",
        lastResolvedAt = 1L
    )
}
