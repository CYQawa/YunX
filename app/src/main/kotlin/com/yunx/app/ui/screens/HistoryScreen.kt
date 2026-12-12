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

package com.yunx.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.ClearAll
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yunx.app.R
import com.yunx.app.data.db.BookmarkEntity
import com.yunx.app.data.db.HistoryEntity
import com.yunx.app.data.db.matchesHistory
import com.yunx.app.data.network.SharePlatform
import com.yunx.app.data.network.video.VideoPlatform
import com.yunx.app.ui.items.logoRes
import com.yunx.app.ui.rememberGlobalSnackbarHostState
import com.yunx.app.ui.viewmodel.BookmarkViewModel
import com.yunx.app.ui.viewmodel.HistoryViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class HistoryFilter { ALL, DRIVE, VIDEO }

/** 解析历史：点击重新解析，长按多选；收藏直接复用主界面共享的收藏 ViewModel。 */
@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel,
    bookmarkViewModel: BookmarkViewModel,
    onBack: () -> Unit,
    onResolve: (HistoryEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val history by viewModel.history.collectAsState()
    val bookmarks by bookmarkViewModel.bookmarks.collectAsState()
    val categories by bookmarkViewModel.categories.collectAsState()
    HistoryContent(
        history = history,
        bookmarks = bookmarks,
        categories = categories,
        deletingSelection = viewModel.deletingSelection,
        onBack = onBack,
        onResolve = onResolve,
        onDelete = viewModel::delete,
        onDeleteSelected = viewModel::deleteSelected,
        onClear = viewModel::clear,
        onBookmark = bookmarkViewModel::addHistoryBookmark,
        modifier = modifier
    )
}

/** 列表交互与数据写入分开，便于验证长按、取消多选及收藏弹窗。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryContent(
    history: List<HistoryEntity>?,
    bookmarks: List<BookmarkEntity>,
    categories: List<String>,
    deletingSelection: Boolean,
    onBack: () -> Unit,
    onResolve: (HistoryEntity) -> Unit,
    onDelete: (String) -> Unit,
    onDeleteSelected: (Set<String>, () -> Unit) -> Unit,
    onClear: () -> Unit,
    onBookmark: (HistoryEntity, String, String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snackbarHostState = rememberGlobalSnackbarHostState()
    var filter by rememberSaveable { mutableStateOf(HistoryFilter.ALL) }
    var multiSelectMode by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var pendingDeleteIds by remember { mutableStateOf<Set<String>?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var addingBookmark by remember { mutableStateOf<HistoryEntity?>(null) }

    val filtered = remember(history, filter) {
        history.orEmpty().filter { item ->
            when (filter) {
                HistoryFilter.ALL -> true
                HistoryFilter.DRIVE -> item.sourceType != HistoryEntity.SOURCE_VIDEO
                HistoryFilter.VIDEO -> item.sourceType == HistoryEntity.SOURCE_VIDEO
            }
        }
    }
    val selected = remember(selectedIds) { selectedIds.toSet() }
    val bookmarkedIds = remember(history, bookmarks) {
        history.orEmpty().filter { item -> bookmarks.any { it.matchesHistory(item) } }
            .mapTo(mutableSetOf()) { it.id }
    }
    val allSelected = filtered.isNotEmpty() && filtered.all { it.id in selected }

    fun exitSelection() {
        multiSelectMode = false
        selectedIds = emptyList()
    }
    fun toggleSelection(id: String) {
        selectedIds = if (id in selected) selectedIds - id else selectedIds + id
    }
    fun back() {
        if (multiSelectMode) exitSelection() else onBack()
    }

    // 列表被其他操作更新时剔除已不存在的选中项，避免对旧条目执行删除。
    LaunchedEffect(history) {
        if (history != null) {
            val existingIds = history.mapTo(mutableSetOf()) { it.id }
            selectedIds = selectedIds.filter { it in existingIds }
        }
    }
    BackHandler { back() }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (multiSelectMode) {
                            stringResource(R.string.rs_selected_count, selected.size)
                        } else {
                            stringResource(R.string.rs_history_title)
                        },
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { back() }, enabled = !deletingSelection) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(
                                if (multiSelectMode) R.string.rs_cancel_selection else R.string.rs_back
                            )
                        )
                    }
                },
                actions = {
                    if (multiSelectMode) {
                        TextButton(
                            enabled = !deletingSelection,
                            onClick = {
                                selectedIds = if (allSelected) emptyList() else filtered.map { it.id }
                            }
                        ) {
                            Text(stringResource(if (allSelected) R.string.rs_deselect_all else R.string.rs_select_all))
                        }
                        IconButton(
                            enabled = selected.isNotEmpty() && !deletingSelection,
                            onClick = { pendingDeleteIds = selected.toSet() }
                        ) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = stringResource(R.string.rs_delete))
                        }
                    } else if (!history.isNullOrEmpty()) {
                        IconButton(onClick = { showClearConfirm = true }) {
                            Icon(Icons.Outlined.ClearAll, contentDescription = stringResource(R.string.rs_history_clear))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HistoryFilter.entries.forEach { option ->
                    FilterChip(
                        selected = filter == option,
                        enabled = !deletingSelection,
                        onClick = {
                            // 切换分类时重置多选，批量操作只作用于当前可见列表。
                            if (filter != option) exitSelection()
                            filter = option
                        },
                        label = {
                            Text(
                                when (option) {
                                    HistoryFilter.ALL -> stringResource(R.string.rs_all)
                                    HistoryFilter.DRIVE -> stringResource(R.string.rs_history_drive)
                                    HistoryFilter.VIDEO -> stringResource(R.string.rs_history_video)
                                }
                            )
                        }
                    )
                }
            }
            when {
                history == null -> Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator()
                }
                filtered.isEmpty() -> HistoryEmpty(modifier = Modifier.fillMaxSize())
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filtered, key = { it.id }) { item ->
                        HistoryRow(
                            item = item,
                            multiSelectMode = multiSelectMode,
                            selected = item.id in selected,
                            enabled = !deletingSelection,
                            bookmarked = item.id in bookmarkedIds,
                            onClick = {
                                if (multiSelectMode) toggleSelection(item.id) else onResolve(item)
                            },
                            onLongClick = {
                                multiSelectMode = true
                                if (item.id !in selected) selectedIds = selectedIds + item.id
                            },
                            onCopy = { copyHistoryLink(context, item.link) },
                            onBookmark = { addingBookmark = item },
                            onDelete = { onDelete(item.id) }
                        )
                    }
                }
            }
        }
    }

    pendingDeleteIds?.let { ids ->
        AlertDialog(
            onDismissRequest = { if (!deletingSelection) pendingDeleteIds = null },
            icon = { Icon(Icons.Outlined.DeleteOutline, contentDescription = null) },
            title = { Text(stringResource(R.string.rs_history_delete_selected_title)) },
            text = { Text(stringResource(R.string.rs_history_delete_selected_message, ids.size)) },
            confirmButton = {
                TextButton(
                    enabled = !deletingSelection,
                    onClick = {
                        onDeleteSelected(ids) {
                            pendingDeleteIds = null
                            exitSelection()
                        }
                    }
                ) { Text(stringResource(R.string.rs_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    enabled = !deletingSelection,
                    onClick = { pendingDeleteIds = null }
                ) { Text(stringResource(R.string.rs_cancel)) }
            }
        )
    }
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            icon = { Icon(Icons.Outlined.History, contentDescription = null) },
            title = { Text(stringResource(R.string.rs_history_clear_confirm_title)) },
            text = { Text(stringResource(R.string.rs_history_clear_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    onClear()
                }) { Text(stringResource(R.string.rs_history_clear), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(stringResource(R.string.rs_cancel)) }
            }
        )
    }
    addingBookmark?.let { item ->
        AddToBookmarkDialog(
            title = item.title.ifBlank { item.author },
            initialCategory = BookmarkEntity.DEFAULT_CATEGORY,
            categories = categories,
            onConfirm = { title, category ->
                addingBookmark = null
                onBookmark(item, title, category)
            },
            onDismiss = { addingBookmark = null }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryRow(
    item: HistoryEntity,
    multiSelectMode: Boolean,
    selected: Boolean,
    enabled: Boolean,
    bookmarked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onCopy: () -> Unit,
    onBookmark: () -> Unit,
    onDelete: () -> Unit
) {
    val dateText = remember(item.lastResolvedAt) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(item.lastResolvedAt))
    }
    val platform = historyPlatform(item)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .semantics { if (multiSelectMode) this.selected = selected }
            .combinedClickable(
                enabled = enabled,
                role = if (multiSelectMode) Role.Checkbox else Role.Button,
                onLongClickLabel = stringResource(R.string.rs_history_select),
                onClick = onClick,
                onLongClick = onLongClick
            ),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = if (selected && multiSelectMode) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        )
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, top = 10.dp, end = 8.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (multiSelectMode) {
                    Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
                    Spacer(Modifier.width(9.dp))
                }
                if (platform.logo != null) {
                    Image(
                        painter = androidx.compose.ui.res.painterResource(platform.logo),
                        contentDescription = null,
                        modifier = Modifier.size(26.dp)
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            Icons.Outlined.Link,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(5.dp)
                        )
                    }
                }
                Spacer(Modifier.width(9.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = platform.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!multiSelectMode) {
                    IconButton(onClick = onCopy, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Icons.Outlined.ContentCopy,
                            contentDescription = stringResource(R.string.rs_copy_link),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    IconButton(
                        onClick = onBookmark,
                        enabled = !bookmarked,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = if (bookmarked) Icons.Filled.Bookmark else Icons.Outlined.BookmarkAdd,
                            contentDescription = stringResource(
                                if (bookmarked) R.string.rs_history_bookmarked else R.string.rs_add_to_bookmark
                            ),
                            tint = if (bookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = stringResource(R.string.rs_delete),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }
            if (item.title.isNotBlank()) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            Text(
                text = item.link,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = if (item.title.isBlank()) 8.dp else 3.dp)
            )
        }
    }
}

private data class HistoryPlatform(val name: String, val logo: Int?)

@Composable
private fun historyPlatform(item: HistoryEntity): HistoryPlatform {
    if (item.sourceType == HistoryEntity.SOURCE_VIDEO) {
        val platform = VideoPlatform.entries.firstOrNull { it.name == item.platform }
        return HistoryPlatform(
            name = platform?.displayName ?: item.platform.ifBlank { stringResource(R.string.rs_history_video) },
            logo = platform?.logoRes()
        )
    }
    val platform = SharePlatform.entries.firstOrNull { it.name == item.platform }
    return HistoryPlatform(
        name = when {
            item.platform == SharePlatform.GITHUB.name -> "GitHub"
            platform != null -> platform.displayName
            else -> item.platform.ifBlank { stringResource(R.string.rs_history_drive) }
        },
        logo = platform?.logoRes()
    )
}

@Composable
private fun HistoryEmpty(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Outlined.History,
            contentDescription = null,
            modifier = Modifier.size(42.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.rs_history_empty), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.rs_history_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun copyHistoryLink(context: Context, link: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("yunx_history_link", link))
}
