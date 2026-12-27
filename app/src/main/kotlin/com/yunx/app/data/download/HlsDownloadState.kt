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

/**
 * HLS 分片级断点续传的状态文件模型：与 destFile 同目录，命名 destFile.name + ".yunxdl.json"。
 *
 * 只记录「已完整落盘」的分片：每完成 10 个分片或每 5 秒落盘一次（见 HlsDownloader）。
 * 不依赖 Android 的 org.json（JVM 单测里它是 stub），用最小 JSON 读写，方便单测覆盖；
 * 文件损坏、字段缺失、completed 越界/重复都按「没有可用断点」处理（重新下载，不崩溃）。
 */
internal data class HlsDownloadState(
    val url: String,
    val totalSegments: Int,
    val completed: List<Int>,
    val bytesWritten: Long,
    val version: Int = VERSION
) {
    fun toJson(): String = buildString {
        append("{\"version\":").append(version)
        append(",\"url\":\"").append(escapeJsonString(url)).append('"')
        append(",\"totalSegments\":").append(totalSegments)
        append(",\"completed\":[")
        completed.forEachIndexed { position, index ->
            if (position > 0) append(',')
            append(index)
        }
        append("],\"bytesWritten\":").append(bytesWritten).append('}')
    }

    companion object {
        const val VERSION = 1

        private val VERSION_RE = Regex("\"version\"\\s*:\\s*(-?\\d+)")
        private val URL_RE = Regex("\"url\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        private val TOTAL_RE = Regex("\"totalSegments\"\\s*:\\s*(-?\\d+)")
        private val COMPLETED_RE = Regex("\"completed\"\\s*:\\s*\\[([^\\]]*)\\]")
        private val BYTES_RE = Regex("\"bytesWritten\"\\s*:\\s*(-?\\d+)")

        /** 解析失败一律返回 null（调用方按没有断点处理，重新下载）。 */
        fun parse(text: String): HlsDownloadState? {
            try {
                val version = VERSION_RE.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
                if (version != VERSION) return null
                val urlRaw = URL_RE.find(text)?.groupValues?.get(1) ?: return null
                val url = unescapeJsonString(urlRaw) ?: return null
                val total = TOTAL_RE.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
                if (total <= 0) return null
                val arrayText = COMPLETED_RE.find(text)?.groupValues?.get(1) ?: return null
                val completed = if (arrayText.isBlank()) {
                    emptyList()
                } else {
                    arrayText.split(',').map { it.trim().toIntOrNull() ?: return null }
                }
                if (completed.any { it !in 0 until total }) return null
                if (completed.size != completed.toSet().size) return null
                val bytes = BYTES_RE.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return null
                if (bytes < 0L) return null
                return HlsDownloadState(url, total, completed, bytes, version)
            } catch (e: Exception) {
                return null
            }
        }

        private fun escapeJsonString(value: String): String = buildString(value.length + 8) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
                }
            }
        }

        private fun unescapeJsonString(raw: String): String? {
            if (!raw.contains('\\')) return raw
            val out = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c != '\\') {
                    out.append(c)
                    i++
                    continue
                }
                if (i + 1 >= raw.length) return null
                when (raw[i + 1]) {
                    '\\' -> out.append('\\')
                    '"' -> out.append('"')
                    '/' -> out.append('/')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'u' -> {
                        if (i + 6 > raw.length) return null
                        val code = raw.substring(i + 2, i + 6).toIntOrNull(16) ?: return null
                        out.append(code.toChar())
                        i += 4
                    }
                    else -> return null
                }
                i += 2
            }
            return out.toString()
        }
    }
}
