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

import android.content.ContentResolver
import android.net.Uri
import com.yunx.app.R
import com.yunx.app.data.network.HttpClients
import com.yunx.app.data.upload.UploadProgress
import com.yunx.app.data.upload.UploadRunner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.yunx.app.data.download.DownloadManager
import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.network.BaiduApi
import com.yunx.app.data.network.BaiduConstants
import com.yunx.app.data.network.BaiduP2pSpec
import com.yunx.app.data.network.model.ShareExpire
import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareInfo
import com.yunx.app.ui.preview.CloudPreview
import com.yunx.app.util.AppStrings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** 百度网盘云盘浏览 UI 状态 */
sealed interface BaiduCloudUiState {
    data object Loading : BaiduCloudUiState
    data class Loaded(
        val files: List<ShareFile>,
        val pathNames: List<String>,
        /** 当前目录绝对路径（根="/"） */
        val dirPath: String
    ) : BaiduCloudUiState
    data class Error(val message: String) : BaiduCloudUiState
}

/**
 * 百度网盘云盘浏览 ViewModel（参考夸克/UC/迅雷云盘）：
 * - 目录浏览（根/子目录/面包屑回退）+ 下拉刷新
 * - 文件操作：下载 / 重命名 / 移动 / 创建分享 / 删除 + 长按多选批量
 * 认证走 Cookie（BDUSS），目录用绝对路径，文件标识 fs_id + path。
 */
class BaiduCloudViewModel(
    private val api: BaiduApi,
    private val cookieProvider: suspend () -> String?,
    private val downloadManager: DownloadManager,
    private val loginState: Flow<Boolean>
) : ViewModel() {

    private val _uiState = MutableStateFlow<BaiduCloudUiState>(BaiduCloudUiState.Loading)
    val uiState: StateFlow<BaiduCloudUiState> = _uiState.asStateFlow()

    var actionFile by mutableStateOf<ShareFile?>(null)
        private set
    var cloudMessage by mutableStateOf<String?>(null)
        private set
    var isOperating by mutableStateOf(false)
        private set
    var folderProgress by mutableStateOf<String?>(null)
        private set
    private var downloadCancelRequested = false
    var refreshing by mutableStateOf(false)
        private set
    var downloadTriggered by mutableStateOf(0)
        private set
    var shareResult by mutableStateOf<ShareInfo?>(null)
        private set
    var multiSelectMode by mutableStateOf(false)
        private set
    private val _selected = mutableStateListOf<ShareFile>()
    val selected: List<ShareFile> get() = _selected

    private val dirStack = ArrayDeque<String>()
    private val nameStack = ArrayDeque<String>()

    private val _moveUiState = MutableStateFlow<BaiduCloudUiState>(BaiduCloudUiState.Loading)
    val moveUiState: StateFlow<BaiduCloudUiState> = _moveUiState.asStateFlow()
    private val moveDirStack = ArrayDeque<String>()
    private val moveNameStack = ArrayDeque<String>()

    init {
        loadRoot()
        // 启动期未登录时上面的 loadRoot 会残留「请先登录…」错误态；登录态从无到有后自动重载根目录，
        // 进网盘列表无需再手动点「重试」。drop(1) 跳过 VM 创建时的登录态快照（init 已加载，避免冷启动重复），
        // distinctUntilChanged 过滤登录后 Cookie/Token 刷新等重复 upsert。
        viewModelScope.launch {
            loginState
                .drop(1)
                .distinctUntilChanged()
                .collect { loggedIn -> if (loggedIn) loadRoot() }
        }
    }

    private suspend fun cookie(): String =
        cookieProvider() ?: throw IllegalStateException(AppStrings.get(R.string.vc_login_required_baidu))

    // ---------- 目录浏览 ----------

    fun loadRoot() {
        dirStack.clear()
        nameStack.clear()
        load("/", emptyList())
    }

    fun openFolder(file: ShareFile) {
        val path = file.fidToken
        dirStack.addLast(path)
        nameStack.addLast(file.fname)
        load(path, nameStack.toList())
    }

    fun back() {
        if (nameStack.isEmpty()) {
            loadRoot()
            return
        }
        dirStack.removeLast()
        nameStack.removeLast()
        load(dirStack.lastOrNull() ?: "/", nameStack.toList())
    }

    fun navigateToLevel(level: Int) {
        while (nameStack.size > level) {
            dirStack.removeLast()
            nameStack.removeLast()
        }
        load(dirStack.lastOrNull() ?: "/", nameStack.toList())
    }

    // ---------- 多选 ----------

    fun enterMultiSelect(file: ShareFile) {
        multiSelectMode = true
        _selected.clear()
        _selected.add(file)
    }

    fun toggleSelect(file: ShareFile) {
        if (_selected.contains(file)) _selected.remove(file) else _selected.add(file)
    }

    fun toggleSelectAll(files: List<ShareFile>) {
        if (_selected.size == files.size) _selected.clear()
        else {
            _selected.clear()
            _selected.addAll(files)
        }
    }

    fun exitMultiSelect() {
        multiSelectMode = false
        _selected.clear()
    }

    fun openActions(file: ShareFile) {
        actionFile = file
    }

    fun dismissActions() {
        actionFile = null
    }

    fun consumeMessage() {
        cloudMessage = null
    }

    fun dismissShareResult() {
        shareResult = null
    }

    fun consumeDownloadTriggered() {
        downloadTriggered = 0
    }

    /** 中断当前下载（批量下载/文件夹下载） */
    fun cancelDownload() {
        downloadCancelRequested = true
    }

    // ---------- 移动目标浏览 ----------

    fun openMoveRoot() {
        moveDirStack.clear()
        moveNameStack.clear()
        moveLoad("/", emptyList())
    }

    fun openMoveFolder(file: ShareFile) {
        moveDirStack.addLast(file.fidToken)
        moveNameStack.addLast(file.fname)
        moveLoad(file.fidToken, moveNameStack.toList())
    }

    fun moveBack() {
        if (moveNameStack.isEmpty()) return
        moveDirStack.removeLast()
        moveNameStack.removeLast()
        moveLoad(moveDirStack.lastOrNull() ?: "/", moveNameStack.toList())
    }

    fun moveNavigateToLevel(level: Int) {
        while (moveNameStack.size > level) {
            moveDirStack.removeLast()
            moveNameStack.removeLast()
        }
        moveLoad(moveDirStack.lastOrNull() ?: "/", moveNameStack.toList())
    }

    private fun moveLoad(dirPath: String, pathNames: List<String>) {
        _moveUiState.value = BaiduCloudUiState.Loading
        viewModelScope.launch {
            try {
                val files = api.listCloudFiles(dirPath, cookie()) ?: emptyList()
                _moveUiState.value = BaiduCloudUiState.Loaded(files, pathNames, dirPath)
            } catch (e: Exception) {
                _moveUiState.value = BaiduCloudUiState.Error(e.message ?: AppStrings.get(R.string.vc_load_failed))
            }
        }
    }

    // ---------- 单文件操作 ----------

    /**
     * 百度下载直链的请求头（locatedownload 需 Cookie + netdisk UA）。
     *
     * ★ 这里保持 UA_NETDISK：UA_P2SP 只用于 P2P 控制面/数据面（Seed/TPDATA）与 locatedownload
     *   签名，CDN 分片下载沿用旧 UA 才能保证所有 appall/d2 域名都能取到数据。
     *   P2P 快照任务由内置下载器接管，它自己会带 UA_P2SP，与本请求头无关。
     */
    private fun downloadHeaders(cookie: String): Map<String, String> = mapOf(
        "Cookie" to cookie,
        "User-Agent" to BaiduConstants.UA_NETDISK
    )

    /**
     * 递归收集文件夹内所有文件（保持目录结构）。
     * 百度目录用绝对路径（dirPath），文件夹路径在 fidToken 字段。
     */
    private suspend fun collectFolderFiles(
        dirPath: String,
        prefix: String,
        cookie: String,
        result: MutableList<Pair<ShareFile, String>>,
        depth: Int
    ) {
        if (depth > 12) return
        val list = runCatching { api.listCloudFiles(dirPath, cookie) ?: emptyList() }
            .getOrDefault(emptyList())
        list.filter { !it.isdir }.forEach { result.add(it to "$prefix/${it.fname}") }
        list.filter { it.isdir }.forEach {
            collectFolderFiles(it.fidToken, "$prefix/${it.fname}", cookie, result, depth + 1)
        }
    }

    /** 下载整个文件夹（操作菜单）：递归收集所有文件，保持目录结构保存到 Download */
    fun downloadFolder() {
        val folder = actionFile ?: return
        if (!folder.isdir) return
        viewModelScope.launch {
            isOperating = true
            folderProgress = AppStrings.get(R.string.vc_collecting_files)
            downloadCancelRequested = false
            try {
                val cookie = cookie()
                val tasks = mutableListOf<Pair<ShareFile, String>>()
                collectFolderFiles(folder.fidToken, folder.fname, cookie, tasks, 0)
                if (tasks.isEmpty()) {
                    cloudMessage = AppStrings.get(R.string.vc_folder_empty)
                    actionFile = null
                    return@launch
                }
                var okCount = 0
                tasks.forEachIndexed { index, (file, relPath) ->
                    // 用户点击「中断」：跳过剩余项（已入队任务保留下载）
                    if (downloadCancelRequested) return@forEachIndexed
                    folderProgress = AppStrings.get(R.string.vc_adding_download_progress, index + 1, tasks.size)
                    runCatching {
                        val link = api.locateDownload(
                            path = file.fidToken,
                            fsId = file.fid,
                            cookie = cookie,
                            fileSize = file.fsize
                        )
                        downloadManager.enqueue(
                            url = link,
                            fileName = relPath, // 相对路径：Download/文件夹A/子目录/文件.mp4
                            size = file.fsize,
                            platform = DownloadPlatform.BAIDU,
                            headers = downloadHeaders(cookie)
                        )
                        okCount++
                    }
                }
                if (downloadCancelRequested) {
                    cloudMessage = AppStrings.get(R.string.vc_download_interrupted)
                    actionFile = null
                    return@launch
                }
                cloudMessage = AppStrings.get(R.string.vc_download_added, okCount)
                actionFile = null
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_download_folder_failed)
            } finally {
                isOperating = false
                folderProgress = null
                downloadCancelRequested = false
            }
        }
    }

    /** 下载：locatedownload 取直链（需 Cookie + netdisk UA）→ 内置下载队列 */
    /** 待确认的下载直链（单文件下载弹窗展示用，长按链接可复制） */
    var downloadLink by mutableStateOf<DownloadLink?>(null)
        private set

    /** 与 downloadLink 配套的入队参数（弹窗确认后直接入队） */
    private var pendingDownload: PendingDownload? = null

    /** 下载文件：取直链 → 弹出下载确认弹窗（对齐解析页行为，确认后入队） */
    fun downloadFile(file: ShareFile? = actionFile) {
        val target = file ?: return
        viewModelScope.launch {
            isOperating = true
            try {
                val url = api.locateDownload(
                    path = target.fidToken,
                    fsId = target.fid,
                    cookie = cookie(),
                    fileSize = target.fsize
                )
                val link = DownloadLink(
                    fid = target.fidToken,
                    filename = target.fname,
                    downloadUrl = url,
                    size = target.fsize
                )
                pendingDownload = PendingDownload(
                    url = url,
                    fileName = target.fname,
                    size = target.fsize,
                    headers = mapOf(
                        "Cookie" to cookie(),
                        // P2P 快照由内置下载器接管（自带 UA_P2SP），CDN 直链沿用旧 UA。
                        "User-Agent" to if (BaiduP2pSpec.isP2p(url)) {
                            BaiduConstants.UA_P2SP
                        } else {
                            BaiduConstants.UA_NETDISK
                        }
                    )
                )
                downloadLink = link // 弹下载确认弹窗（长按直链可复制）
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_download_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /**
     * 在线预览（云盘文件）：BaiduApi.locateDownload(file.fidToken, …) 给的是带 sign/timestamp 的
     * 临时 dlink，必须配同一份 Cookie + 客户端 UA 才读得到；取链失败照实回报。
     */
    fun openPreview() {
        val file = actionFile ?: return
        if (!CloudPreview.canPreview(file)) return
        viewModelScope.launch {
            isOperating = true
            try {
                val ck = cookie()
                val url = api.locateDownload(
                    path = file.fidToken,
                    fsId = file.fid,
                    cookie = ck,
                    fileSize = file.fsize,
                    forceCdn = true
                )
                // 先清 actionFile 再开预览：否则关掉预览时文件操作弹窗会重新弹出来
                actionFile = null
                CloudPreview.open(file, url, downloadHeaders(ck))
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_preview_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /** 下载弹窗确认：用已生成的直链入队 */
    fun startDownload() {
        val pd = pendingDownload ?: return
        downloadLink = null
        pendingDownload = null
        viewModelScope.launch {
            isOperating = true
            try {
                downloadManager.enqueue(
                    url = pd.url,
                    fileName = pd.fileName,
                    size = pd.size,
                    platform = DownloadPlatform.BAIDU,
                    headers = pd.headers
                )
                cloudMessage = AppStrings.get(R.string.vc_download_added_named, pd.fileName)
                actionFile = null
                downloadTriggered++
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_download_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /** 关闭下载弹窗（放弃下载） */
    fun dismissDownloadDialog() {
        downloadLink = null
        pendingDownload = null
    }

    /** 重命名 */
    fun renameFile(newName: String) {
        val file = actionFile ?: return
        viewModelScope.launch {
            isOperating = true
            try {
                if (api.renameFile(file.fidToken, newName, cookie())) {
                    cloudMessage = AppStrings.get(R.string.vc_renamed)
                    actionFile = null
                    reloadCurrent()
                } else {
                    cloudMessage = AppStrings.get(R.string.vc_rename_failed)
                }
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_rename_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /** 新建文件夹（当前目录下）；百度按**绝对路径**操作，不是 fid */
    fun createFolder(name: String) {
        val newName = name.trim()
        if (newName.isEmpty()) return
        val parentPath = (uiState.value as? BaiduCloudUiState.Loaded)?.dirPath ?: "/"
        // 根目录 "/" 不能拼成 "//名字"
        val path = parentPath.trimEnd('/') + "/" + newName
        viewModelScope.launch {
            isOperating = true
            try {
                if (api.createDir(path, cookie())) {
                    cloudMessage = AppStrings.get(R.string.vc_folder_created, newName)
                    reloadCurrent()
                } else {
                    cloudMessage = AppStrings.get(R.string.vc_create_folder_failed)
                }
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_create_folder_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /** 移动 */
    fun moveFile(toDirPath: String) {
        val file = actionFile ?: return
        viewModelScope.launch {
            isOperating = true
            try {
                api.moveFiles(listOf(file.fidToken), toDirPath, cookie())
                cloudMessage = AppStrings.get(R.string.vc_moved)
                actionFile = null
                kotlinx.coroutines.delay(1500)
                reloadCurrent()
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_move_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /**
     * 创建分享（百度必须带 4 位提取码）。
     *
     * @param expiredType UI 中性码（[ShareExpire]），**必须转成百度 period**（0/1/7/30，0=永久）：
     *   直接下发中性码会让「永久」变成 1 天、「7 天」变成 3 天（Agent.md §3.20）。
     */
    fun shareFile(expiredType: Int, pwd: String) {
        val file = actionFile ?: return
        viewModelScope.launch {
            isOperating = true
            try {
                val result = api.createShare(listOf(file.fid), ShareExpire.baiduPeriod(expiredType), pwd, cookie())
                shareResult = ShareInfo(
                    shareUrl = result.link,
                    passcode = result.pwd,
                    pwdId = result.shareId,
                    title = file.fname,
                    // 优先用服务端回填的真实有效期，响应没给才回退到用户所选值
                    expiredType = result.expiredType?.let { expireType(it) } ?: expiredType
                )
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_share_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /** 删除 */
    fun deleteFile() {
        val file = actionFile ?: return
        viewModelScope.launch {
            isOperating = true
            try {
                api.deleteFiles(listOf(file.fidToken), cookie())
                cloudMessage = AppStrings.get(R.string.vc_deleted_named, file.fname)
                actionFile = null
                kotlinx.coroutines.delay(1200)
                reloadCurrent()
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_delete_failed)
            } finally {
                isOperating = false
            }
        }
    }

    // ---------- 批量操作 ----------

    /** 批量下载（不切页；选中文件夹时递归下载整个文件夹并保持目录结构） */
    fun downloadSelected() {
        val files = _selected.toList()
        if (files.isEmpty()) return
        viewModelScope.launch {
            isOperating = true
            folderProgress = AppStrings.get(R.string.vc_collecting_files)
            downloadCancelRequested = false
            try {
                val cookie = cookie()
                // 展开选中项：文件直接加入，文件夹递归收集
                val tasks = mutableListOf<Pair<ShareFile, String>>()
                for (file in files) {
                    if (file.isdir) {
                        collectFolderFiles(file.fidToken, file.fname, cookie, tasks, 0)
                    } else {
                        tasks.add(file to file.fname)
                    }
                }
                if (tasks.isEmpty()) {
                    cloudMessage = AppStrings.get(R.string.vc_selected_folder_empty)
                    exitMultiSelect()
                    return@launch
                }
                var okCount = 0
                var failCount = 0
                tasks.forEachIndexed { index, (file, relPath) ->
                    // 用户点击「中断」：跳过剩余项（已入队任务保留下载）
                    if (downloadCancelRequested) return@forEachIndexed
                    folderProgress = AppStrings.get(R.string.vc_adding_download_progress, index + 1, tasks.size)
                    runCatching {
                        val link = api.locateDownload(
                            path = file.fidToken,
                            fsId = file.fid,
                            cookie = cookie,
                            fileSize = file.fsize
                        )
                        downloadManager.enqueue(
                            url = link,
                            fileName = if (relPath.contains('/')) relPath else file.fname,
                            size = file.fsize,
                            platform = DownloadPlatform.BAIDU,
                            headers = downloadHeaders(cookie)
                        )
                        okCount++
                    }
                }
                if (downloadCancelRequested) {
                    cloudMessage = AppStrings.get(R.string.vc_batch_download_interrupted)
                    exitMultiSelect()
                    return@launch
                }
                cloudMessage = if (failCount > 0) {
                    AppStrings.get(R.string.vc_download_added_with_failures, okCount, failCount)
                } else {
                    AppStrings.get(R.string.vc_download_added, okCount)
                }
                exitMultiSelect()
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_batch_download_failed)
            } finally {
                isOperating = false
                folderProgress = null
                downloadCancelRequested = false
            }
        }
    }

    /** 批量分享（@param expiredType UI 中性码，转换见 [shareFile]） */
    fun shareSelected(expiredType: Int, pwd: String) {
        val files = _selected.toList()
        if (files.isEmpty()) return
        viewModelScope.launch {
            isOperating = true
            try {
                val result = api.createShare(
                    files.map { it.fid }, ShareExpire.baiduPeriod(expiredType), pwd, cookie()
                )
                shareResult = ShareInfo(
                    shareUrl = result.link,
                    passcode = result.pwd,
                    pwdId = result.shareId,
                    title = if (files.size == 1) files[0].fname else AppStrings.get(R.string.vc_share_n_files, files.size),
                    expiredType = result.expiredType?.let { expireType(it) } ?: expiredType
                )
                exitMultiSelect()
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_share_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /** 批量移动 */
    fun moveSelected(toDirPath: String) {
        val files = _selected.toList()
        if (files.isEmpty()) return
        viewModelScope.launch {
            isOperating = true
            try {
                api.moveFiles(files.map { it.fidToken }, toDirPath, cookie())
                cloudMessage = AppStrings.get(R.string.vc_moved_items, files.size)
                exitMultiSelect()
                kotlinx.coroutines.delay(1500)
                reloadCurrent()
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_move_failed)
            } finally {
                isOperating = false
            }
        }
    }

    /** 批量删除 */
    fun deleteSelected() {
        val files = _selected.toList()
        if (files.isEmpty()) return
        viewModelScope.launch {
            isOperating = true
            try {
                api.deleteFiles(files.map { it.fidToken }, cookie())
                cloudMessage = AppStrings.get(R.string.vc_deleted_items, files.size)
                exitMultiSelect()
                kotlinx.coroutines.delay(1200)
                reloadCurrent()
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_delete_failed)
            } finally {
                isOperating = false
            }
        }
    }

    // ---------- 内部 ----------

    /** 下拉刷新 */
    fun refresh() {
        val current = uiState.value
        if (current !is BaiduCloudUiState.Loaded) {
            loadRoot()
            return
        }
        refreshing = true
        viewModelScope.launch {
            try {
                val files = api.listCloudFiles(current.dirPath, cookie())
                _uiState.value = BaiduCloudUiState.Loaded(files, current.pathNames, current.dirPath)
            } catch (e: Exception) {
                cloudMessage = e.message ?: AppStrings.get(R.string.vc_refresh_failed)
            } finally {
                refreshing = false
            }
        }
    }

    private fun reloadCurrent() {
        val current = uiState.value
        if (current is BaiduCloudUiState.Loaded) {
            load(current.dirPath, current.pathNames)
        } else {
            loadRoot()
        }
    }

    private fun load(dirPath: String, pathNames: List<String>) {
        _uiState.value = BaiduCloudUiState.Loading
        viewModelScope.launch {
            try {
                val files = api.listCloudFiles(dirPath, cookie())
                _uiState.value = BaiduCloudUiState.Loaded(files, pathNames, dirPath)
            } catch (e: Exception) {
                _uiState.value = BaiduCloudUiState.Error(e.message ?: AppStrings.get(R.string.vc_load_failed))
            }
        }
    }

    /** 百度 period → ShareInfo.expiredType（0永久/1一天/7七天/30三十天 → 中性码）；其他取值显示为「未知」 */
    private fun expireType(period: Int): Int = when (period) {
        0 -> ShareExpire.FOREVER
        1 -> ShareExpire.ONE_DAY
        7 -> ShareExpire.SEVEN_DAYS
        30 -> ShareExpire.THIRTY_DAYS
        else -> ShareExpire.UNKNOWN
    }

    // ---------- 上传（百度 预上传 + superfile2 分片） ----------

    /** 上传进度（null 表示没有任务）；上传弹窗直接读这里 */
    val uploadProgress: UploadProgress? get() = uploadRunner.progress

    private val uploadRunner = UploadRunner(viewModelScope, { HttpClients.apiClient() }) { outcome ->
        // 传成功过就刷新列表（失败也刷：已经落库的文件要立刻可见）
        if (outcome.uploaded > 0 || outcome.failed > 0) reloadCurrent()
        cloudMessage = when {
            outcome.error != null -> outcome.error
            outcome.cancelled -> AppStrings.get(R.string.vc_upload_cancelled)
            else -> AppStrings.get(R.string.vc_upload_done, outcome.uploaded)
        }
    }

    /**
     * 上传选中的本地文件到**当前目录**。
     *
     * 目标目录在这里就先固定下来（上传期间用户可能切目录、返回上级），
     * 凭据留到 IO 线程现取，避免拿着已过期的 Cookie 一路失败。
     */
    fun uploadFiles(resolver: ContentResolver, uris: List<Uri>) {
        val dir = (uiState.value as? BaiduCloudUiState.Loaded)?.dirPath ?: "/"
        uploadRunner.start(resolver, uris) { io, source ->
            val cookie = cookieProvider() ?: throw IllegalStateException(AppStrings.get(R.string.vc_login_required_baidu))
            api.upload(io, source, dir, cookie)
        }
    }

    /** 取消当前上传（正在发的那一段会立刻被打断） */
    fun cancelUpload() = uploadRunner.cancel()

    class Factory(
        private val api: BaiduApi,
        private val cookieProvider: suspend () -> String?,
        private val downloadManager: DownloadManager,
        private val loginState: Flow<Boolean>
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            BaiduCloudViewModel(api, cookieProvider, downloadManager, loginState) as T
    }
}
