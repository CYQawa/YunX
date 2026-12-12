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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.yunx.app.R
import com.yunx.app.data.db.HistoryDao
import com.yunx.app.data.db.HistoryEntity
import com.yunx.app.ui.SnackbarController
import com.yunx.app.util.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 解析历史列表；null 表示首次查询尚未返回，空列表表示查询完成但没有记录。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModel(private val dao: HistoryDao) : ViewModel() {

    private val retryTrigger = MutableStateFlow(0)

    /** 数据库读取失败时由页面展示可重试错误态，避免把异常误当成空历史。 */
    var loadFailed by mutableStateOf(false)
        private set

    val history: StateFlow<List<HistoryEntity>?> = retryTrigger
        .flatMapLatest {
            loadFailed = false
            dao.observeAll()
                .map<List<HistoryEntity>, List<HistoryEntity>?> { it }
                .onStart { emit(null) }
                .catch { error ->
                    if (error is CancellationException) throw error
                    loadFailed = true
                    emit(emptyList())
                }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    fun retry() {
        retryTrigger.value += 1
    }

    fun delete(id: String) {
        viewModelScope.launch {
            try {
                dao.delete(id)
                SnackbarController.show(AppStrings.get(R.string.rs_history_deleted))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                SnackbarController.show(AppStrings.get(R.string.rs_history_operation_failed))
            }
        }
    }

    /** 批量删除期间防止重复提交，完成后由页面退出多选。 */
    var deletingSelection by mutableStateOf(false)
        private set

    fun deleteSelected(ids: Set<String>, onDeleted: () -> Unit) {
        if (ids.isEmpty() || deletingSelection) return
        deletingSelection = true
        viewModelScope.launch {
            try {
                val count = dao.deleteMany(ids.toList())
                onDeleted()
                SnackbarController.show(AppStrings.get(R.string.rs_history_deleted_count, count))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                SnackbarController.show(AppStrings.get(R.string.rs_history_operation_failed))
            } finally {
                deletingSelection = false
            }
        }
    }

    fun clear() {
        viewModelScope.launch {
            try {
                dao.clear()
                SnackbarController.show(AppStrings.get(R.string.rs_history_cleared))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                SnackbarController.show(AppStrings.get(R.string.rs_history_operation_failed))
            }
        }
    }

    class Factory(private val dao: HistoryDao) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(HistoryViewModel::class.java))
            return HistoryViewModel(dao) as T
        }
    }
}
