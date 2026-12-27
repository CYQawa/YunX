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

package com.yunx.app.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.yunx.app.R
import com.yunx.app.data.download.MobileDataGuard

/**
 * 移动数据下载确认框的宿主：挂在 MainScreen 与悬浮解析窗的根组合里。
 * 同一次确认只由最近登记的宿主显示（悬浮窗盖在主界面上时由悬浮窗显示）。
 */
@Composable
fun MobileDataDialogHost() {
    val pending by MobileDataGuard.pending.collectAsState()
    val host = remember { Any() }
    DisposableEffect(host) {
        MobileDataGuard.registerHost(host)
        onDispose { MobileDataGuard.unregisterHost(host) }
    }
    val request = pending
    if (request != null && request.host === host) {
        AlertDialog(
            onDismissRequest = { MobileDataGuard.answer(false) },
            title = { Text(stringResource(R.string.dl_mobile_data_title)) },
            text = { Text(stringResource(R.string.dl_mobile_data_message)) },
            confirmButton = {
                TextButton(onClick = { MobileDataGuard.answer(true) }) {
                    Text(stringResource(R.string.dl_mobile_data_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { MobileDataGuard.answer(false) }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}
