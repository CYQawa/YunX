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

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yunx.app.R
import com.yunx.app.data.db.BookmarkEntity
import com.yunx.app.data.db.HistoryEntity
import com.yunx.app.ui.theme.ComposeEmptyActivityTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 验证搜索、长按选择、批量删除、操作弹层与收藏入口。 */
@RunWith(AndroidJUnit4::class)
class HistoryScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val first = entry("first", "https://pan.quark.cn/s/First123")
    private val second = entry("second", "https://pan.quark.cn/s/Second123")

    @Test
    fun longPressSelectsRowsAndDeletionRequiresConfirmation() {
        var resolved: HistoryEntity? = null
        var deleted: Set<String>? = null
        showHistory(
            onResolve = { resolved = it },
            onDeleteSelected = { ids, done -> deleted = ids; done() }
        )

        row(first).performTouchInput { longClick() }
        row(second).performClick()
        composeRule.onNodeWithText(text(R.string.rs_selected_count, 2)).assertIsDisplayed()
        composeRule.runOnIdle { assertNull(resolved) }
        composeRule.onNodeWithContentDescription(text(R.string.rs_delete)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_history_delete_selected_title)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.rs_cancel)).performClick()
        composeRule.runOnIdle { assertNull(deleted) }

        composeRule.onNodeWithContentDescription(text(R.string.rs_delete)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_delete)).performClick()
        composeRule.runOnIdle { assertEquals(setOf(first.id, second.id), deleted) }
        composeRule.onNodeWithContentDescription(text(R.string.rs_cancel_selection)).assertDoesNotExist()
        row(second).performClick()
        composeRule.runOnIdle { assertEquals(second, resolved) }
    }

    @Test
    fun cancelSelectionKeepsHistoryOpenAndSelectAllUsesCurrentFilter() {
        var backCount = 0
        val video = second.copy(sourceType = HistoryEntity.SOURCE_VIDEO, platform = "BILIBILI")
        showHistory(items = listOf(first, video), onBack = { backCount++ })
        row(first).performTouchInput { longClick() }
        composeRule.onNodeWithText(text(R.string.rs_select_all)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_selected_count, 2)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.rs_deselect_all)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_selected_count, 0)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(text(R.string.rs_cancel_selection)).performClick()
        composeRule.runOnIdle { assertEquals(0, backCount) }

        row(first).performTouchInput { longClick() }
        filterChip(R.string.rs_history_video).performClick()
        composeRule.onNodeWithContentDescription(text(R.string.rs_cancel_selection)).assertDoesNotExist()
        row(video).performTouchInput { longClick() }
        composeRule.onNodeWithText(text(R.string.rs_deselect_all)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.rs_selected_count, 1)).assertIsDisplayed()
    }

    @Test
    fun searchFiltersHistoryAndShowsNoMatchesState() {
        showHistory()
        composeRule.onNodeWithContentDescription(text(R.string.rs_history_search)).performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("first")
        row(first).assertIsDisplayed()
        row(second).assertDoesNotExist()

        composeRule.onNode(hasSetTextAction()).performTextInput("missing")
        composeRule.onNodeWithText(text(R.string.rs_history_no_matches)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.rs_history_clear_search)).assertIsDisplayed()
    }

    @Test
    fun moreSheetReparsesSelectedItem() {
        var resolved: HistoryEntity? = null
        showHistory(items = listOf(first), onResolve = { resolved = it })
        composeRule.onNodeWithContentDescription(text(R.string.rs_history_more)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_history_reparse)).performClick()
        composeRule.runOnIdle { assertEquals(first, resolved) }
    }

    @Test
    fun bookmarkUsesExistingDialogAndPassesLinkAndPasswordToSharedStore() {
        val item = first.copy(title = "分享标题", pwd = "a1b2")
        var saved: Triple<HistoryEntity, String, String>? = null
        showHistory(items = listOf(item), onBookmark = { entry, title, category ->
            saved = Triple(entry, title, category)
        })
        composeRule.onNodeWithContentDescription(text(R.string.rs_history_more)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_add_to_bookmark)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_add_to_bookmark)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.rs_bookmark)).performClick()
        composeRule.runOnIdle {
            assertEquals(Triple(item, item.title, BookmarkEntity.DEFAULT_CATEGORY), saved)
        }
    }

    @Test
    fun existingOriginalBookmarkIsDisplayedAsSaved() {
        showHistory(
            items = listOf(first),
            bookmarks = listOf(BookmarkEntity(link = first.link + "?from=share", homePinned = true))
        )
        composeRule.onNodeWithContentDescription(text(R.string.rs_history_more)).performClick()
        composeRule.onNodeWithText(text(R.string.rs_history_bookmarked)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.rs_add_to_bookmark)).assertDoesNotExist()
    }

    @Test
    fun headerAndDaySectionUseFlutterCopy() {
        val now = System.currentTimeMillis()
        showHistory(items = listOf(first.copy(lastResolvedAt = now), second.copy(lastResolvedAt = now)))
        composeRule.onNodeWithText(text(R.string.rs_history_header_count, 2)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.rs_history_today)).assertIsDisplayed()
    }

    private fun showHistory(
        items: List<HistoryEntity> = listOf(first, second),
        bookmarks: List<BookmarkEntity> = emptyList(),
        onBack: () -> Unit = {},
        onResolve: (HistoryEntity) -> Unit = {},
        onDeleteSelected: (Set<String>, () -> Unit) -> Unit = { _, _ -> },
        onBookmark: (HistoryEntity, String, String) -> Unit = { _, _, _ -> }
    ) {
        composeRule.setContent {
            ComposeEmptyActivityTheme {
                HistoryContent(
                    history = items,
                    bookmarks = bookmarks,
                    categories = BookmarkEntity.PRESET_CATEGORIES,
                    deletingSelection = false,
                    onBack = onBack,
                    onResolve = onResolve,
                    onDelete = {},
                    onDeleteSelected = onDeleteSelected,
                    onClear = {},
                    onBookmark = onBookmark
                )
            }
        }
    }

    private fun row(item: HistoryEntity) = composeRule.onNodeWithText(item.title)

    private fun filterChip(id: Int) = composeRule.onNode(hasText(text(id)) and hasClickAction())

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun entry(id: String, link: String) = HistoryEntity(
        id = id,
        sourceType = HistoryEntity.SOURCE_DRIVE,
        platform = "QUARK",
        link = link,
        title = id,
        lastResolvedAt = 1L
    )
}
