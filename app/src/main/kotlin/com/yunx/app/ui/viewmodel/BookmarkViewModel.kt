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

package com.yunx.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.yunx.app.R
import com.yunx.app.data.db.BookmarkDao
import com.yunx.app.data.db.BookmarkEntity
import com.yunx.app.data.db.HistoryEntity
import com.yunx.app.ui.SnackbarController
import com.yunx.app.util.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 网盘链接收藏 ViewModel：收藏列表（Room Flow → StateFlow）+ 分类合并 + CRUD。
 */
class BookmarkViewModel(private val dao: BookmarkDao) : ViewModel() {

    val bookmarks: StateFlow<List<BookmarkEntity>> = dao.observeAll()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** 已添加到主页快捷方式的收藏（主页下方网格） */
    val homeBookmarks: StateFlow<List<BookmarkEntity>> = dao.observeHomePinned()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** 分类列表：预置分类 + 数据库中已出现的自定义分类（去重，保持预置在前） */
    val categories: StateFlow<List<String>> = dao.observeCategories()
        .map { db -> (BookmarkEntity.PRESET_CATEGORIES + db).distinct() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = BookmarkEntity.PRESET_CATEGORIES
        )

    fun addBookmark(
        link: String,
        title: String,
        platform: String,
        pwd: String,
        category: String
    ) {
        val trimmed = link.trim()
        if (trimmed.isBlank()) {
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_enter_link))
            return
        }
        viewModelScope.launch {
            dao.insert(
                BookmarkEntity(
                    link = trimmed,
                    title = title.trim(),
                    platform = platform,
                    pwd = pwd.trim(),
                    category = category.ifBlank { BookmarkEntity.DEFAULT_CATEGORY }
                )
            )
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_added))
        }
    }

    /** 历史收藏复用同一张表，并以事务内资源判等避免重复或覆盖原收藏设置。 */
    fun addHistoryBookmark(entry: HistoryEntity, title: String, category: String) {
        if (entry.link.isBlank()) {
            SnackbarController.show(AppStrings.get(R.string.rs_history_bookmark_failed))
            return
        }
        viewModelScope.launch {
            try {
                dao.insertHistoryIfMissing(entry, title, category)
                SnackbarController.show(AppStrings.get(R.string.rs_history_bookmarked))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                SnackbarController.show(AppStrings.get(R.string.rs_history_bookmark_failed))
            }
        }
    }

    fun updateCategory(id: Long, category: String) {
        val cat = category.ifBlank { BookmarkEntity.DEFAULT_CATEGORY }
        viewModelScope.launch {
            dao.updateCategory(id, cat)
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_moved, cat))
        }
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            dao.delete(id)
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_deleted))
        }
    }

    /** 添加 / 移除主页快捷方式 */
    fun setHomePinned(id: Long, pinned: Boolean) {
        viewModelScope.launch {
            dao.updateHomePinned(id, pinned)
            SnackbarController.show(
                if (pinned) {
                    AppStrings.get(R.string.vm_bookmark_pinned)
                } else {
                    AppStrings.get(R.string.vm_bookmark_unpinned)
                }
            )
        }
    }

    /** 自定义主页快捷方式色块文字（空串 = 自动取标题前几个字） */
    fun setHomeLabel(id: Long, label: String) {
        viewModelScope.launch {
            dao.updateHomeLabel(id, label.trim())
            SnackbarController.show(
                if (label.isBlank()) {
                    AppStrings.get(R.string.vm_bookmark_label_auto)
                } else {
                    AppStrings.get(R.string.vm_bookmark_label_updated)
                }
            )
        }
    }

    class Factory(private val dao: BookmarkDao) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(BookmarkViewModel::class.java))
            return BookmarkViewModel(dao) as T
        }
    }
}