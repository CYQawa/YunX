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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * HLS 分片并发调度：Semaphore(concurrency) 限流（默认 4、上限 8）；单个分片失败只重试它自己，
 * 退避 500ms / 1s / 2s（最多 3 次重试，即最多 4 次尝试）。确定性失败 [HlsDownloadException] 不重试。
 *
 * 每个分片由自己的协程写自己的 part 文件（见 HlsDownloader.fetchPart），
 * 绝不让多个协程并发写同一个 OutputStream——最后统一按 index 顺序合并。
 */
internal object HlsSegmentRunner {
    const val DEFAULT_CONCURRENCY = 4
    const val MAX_CONCURRENCY = 8
    val DEFAULT_RETRY_DELAYS_MS: List<Long> = listOf(500L, 1000L, 2000L)

    /** 重试一个可失败的块：可重试的 Exception 按 retryDelaysMs 退避，最多重试 retryDelaysMs.size 次。 */
    suspend fun <T> retry(
        retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
        block: suspend () -> T
    ): T {
        var lastError: Exception? = null
        for (attempt in 0..retryDelaysMs.size) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: HlsDownloadException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < retryDelaysMs.size) delay(retryDelaysMs[attempt])
            }
        }
        throw lastError ?: IllegalStateException("HLS 分片下载失败")
    }

    /**
     * 并发执行 [indices] 对应的分片下载：每个下标一个协程，[Semaphore] 限流；
     * 任何分片最终失败会取消其余分片并把异常抛给调用方。
     */
    suspend fun run(
        indices: List<Int>,
        concurrency: Int = DEFAULT_CONCURRENCY,
        retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
        download: suspend (Int) -> Unit
    ) = coroutineScope {
        val semaphore = Semaphore(concurrency.coerceIn(1, MAX_CONCURRENCY))
        for (index in indices) {
            launch {
                retry(retryDelaysMs) {
                    semaphore.withPermit { download(index) }
                }
            }
        }
    }
}
