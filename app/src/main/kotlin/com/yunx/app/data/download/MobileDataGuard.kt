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

package com.yunx.app.data.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 移动数据下载确认。
 *
 * 所有下载最终都从 [DownloadManager.enqueue] 入队，所以检测与确认就放在这个唯一入口：
 * 当前是蜂窝网络（移动数据）时弹一个确认框，用户点「继续下载」才入队；Wi‑Fi / 以太网直接放行。
 * 各 ViewModel 不必逐一判断，解析页、网盘页、更新 APK、悬浮解析窗的行为自动一致。
 *
 * 三个细节：
 * - **批量只弹一次**：连续入队在 [BATCH_WINDOW_MS] 内沿用上一次的回答（一次「全部下载」有几十个文件）；
 * - **串行询问**：同一时刻只允许一个确认框（[mutex]），避免并发入队时两个弹窗叠在一起；
 * - **宿主退出即取消**：对话框由界面宿主（[Host]）渲染；宿主在确认途中被销毁时按「取消」结束等待。
 *
 * 拿到 false 的调用方应放弃本次入队（[DownloadManager.enqueue] 用 CancellationException 表达，
 * 与协程取消语义一致：不落库、不弹「添加下载失败」）。
 */
object MobileDataGuard {

    /** 一次回答对随后连续入队生效的时长（毫秒）。 */
    private const val BATCH_WINDOW_MS = 3_000L

    /** 一次待回答的确认请求；[host] 是应显示确认框的那个界面宿主（最近登记的一个）。 */
    data class Request internal constructor(val id: Long, val host: Any?)

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    private val lock = Any()
    private val hosts = mutableListOf<Any>()
    private var waiter: CompletableDeferred<Boolean>? = null
    private var nextId = 0L
    private var lastAnswerAt = 0L
    private var lastAnswer = false
    private val mutex = Mutex()

    /** 界面宿主进入组合时登记（MainScreen / 悬浮解析窗），离开组合时 [unregisterHost]。 */
    fun registerHost(host: Any) = synchronized(lock) {
        hosts.remove(host)
        hosts.add(host)
    }

    /** 注销宿主；若正挂着等待回答的确认框，按「取消」结束，别让入队协程一直等。 */
    fun unregisterHost(host: Any) {
        synchronized(lock) {
            hosts.remove(host)
            waiter?.complete(false)
        }
    }

    /**
     * 当前活动网络是否为移动数据（蜂窝）。
     *
     * VPN 走蜂窝时系统给出的网络能力不带 TRANSPORT_CELLULAR，这时用「计费」兜底判断
     * （用户也可能把某个 Wi‑Fi 设为计费 —— 同样提示更稳妥）。
     * 读取系统服务失败时返回 false（宁可直下，也不要因为检测异常把下载拦住）。
     */
    fun usesMobileData(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && cm.isActiveNetworkMetered)
    }.getOrDefault(false)

    /**
     * 是否允许本次下载：非移动数据直接 true；移动数据时等用户在确认框里选择。
     * 没有任何界面宿主（后台/服务触发）时返回 true，不把下载卡死在没人看的对话框上。
     */
    suspend fun confirmIfNeeded(context: Context): Boolean {
        if (!usesMobileData(context)) return true
        return mutex.withLock {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                if (now - lastAnswerAt in 0 until BATCH_WINDOW_MS) return@withLock lastAnswer
                if (hosts.isEmpty()) return@withLock true
            }
            val decision = CompletableDeferred<Boolean>()
            synchronized(lock) {
                waiter = decision
                _pending.value = Request(++nextId, hosts.last())
            }
            val allowed = try {
                decision.await()
            } finally {
                synchronized(lock) {
                    waiter = null
                    _pending.value = null
                }
            }
            synchronized(lock) {
                lastAnswerAt = System.currentTimeMillis()
                lastAnswer = allowed
            }
            allowed
        }
    }

    /** 确认框按钮回调：true = 继续下载，false = 取消。 */
    fun answer(allowed: Boolean) {
        val current = synchronized(lock) { waiter }
        current?.complete(allowed)
    }
}
