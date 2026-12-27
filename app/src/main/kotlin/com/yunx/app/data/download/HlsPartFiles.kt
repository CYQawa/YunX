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

import java.io.File
import java.io.FileOutputStream

/**
 * HLS 分片临时文件 / 断点状态文件的路径约定与合并。
 *
 * 与 destFile 同目录：
 *   destFile.name + ".parts"        目录，存放 part_init.tmp 与 part_<index>.tmp
 *   destFile.name + ".yunxdl.json"  断点状态（见 HlsDownloadState）
 */
internal object HlsPartFiles {
    const val INIT_FILE_NAME = "part_init.tmp"
    private const val SEGMENT_PREFIX = "part_"
    private const val SEGMENT_SUFFIX = ".tmp"

    fun segmentFileName(index: Int): String = "$SEGMENT_PREFIX$index$SEGMENT_SUFFIX"

    fun partsDirFor(destFile: File): File = File(destFile.parentFile, destFile.name + ".parts")

    fun stateFileFor(destFile: File): File = File(destFile.parentFile, destFile.name + ".yunxdl.json")

    /**
     * 只有 URL、分片数都对得上，并且对应 part 文件真实存在且非空的分片才算「已完成可续传」。
     * 状态文件里的 completed 只是线索，最终以磁盘上的 part 文件为准。
     */
    fun restoredSegments(
        state: HlsDownloadState?,
        url: String,
        totalSegments: Int,
        partsDir: File
    ): Set<Int> {
        if (state == null || state.url != url || state.totalSegments != totalSegments) return emptySet()
        val result = sortedSetOf<Int>()
        for (index in state.completed) {
            if (index !in 0 until totalSegments) continue
            val part = File(partsDir, segmentFileName(index))
            if (part.isFile && part.length() > 0L) result.add(index)
        }
        return result
    }

    /** 删掉不能续用的旧 part（上一轮留下的半截分片 / 孤立分片），避免混进最终拼接。 */
    fun cleanupUnusedParts(partsDir: File, restored: Set<Int>) {
        partsDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name == INIT_FILE_NAME) {
                // init 段每轮都重新下（体积小），不保留上一轮的
                file.delete()
                return@forEach
            }
            // 不是我们约定的分片文件名（上次异常退出留下的杂物）也一并清掉
            val index = if (file.name.startsWith(SEGMENT_PREFIX) && file.name.endsWith(SEGMENT_SUFFIX)) {
                file.name.removePrefix(SEGMENT_PREFIX).removeSuffix(SEGMENT_SUFFIX).toIntOrNull()
            } else {
                null
            }
            if (index == null || index !in restored) file.delete()
        }
    }

    /** 按 index 升序把 init（若有）+ 全部分片拼接到 destFile；缺分片抛异常。返回落盘字节数。 */
    fun merge(destFile: File, partsDir: File, segmentCount: Int, hasInit: Boolean): Long {
        var total = 0L
        FileOutputStream(destFile, false).use { out ->
            if (hasInit) {
                val init = File(partsDir, INIT_FILE_NAME)
                if (!init.isFile || init.length() <= 0L) throw IllegalStateException("HLS 初始化段缺失")
                total += init.inputStream().use { it.copyTo(out, 64 * 1024) }
            }
            for (index in 0 until segmentCount) {
                val part = File(partsDir, segmentFileName(index))
                if (!part.isFile || part.length() <= 0L) throw IllegalStateException("HLS 分片 $index 缺失")
                total += part.inputStream().use { it.copyTo(out, 64 * 1024) }
            }
        }
        return total
    }
}
