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

package com.yunx.app.data.network.video

import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToLong

/**
 * B 站字幕 JSON → SRT 转换。
 *
 * `player/v2` 给出的字幕列表里，每一条 `subtitle_url` 都指向一份 JSON：
 * `{"body":[{"from":0.0,"to":2.5,"content":"..."}]}`（`from`/`to` 单位是秒）。
 * 这里把 `body` 转成通用的 SRT，用户拿到的就是播放器能直接加载的字幕文件。
 *
 * ★ JSON 解析与 SRT 生成拆开：JVM 单测里 `org.json` 是 stub（`isReturnDefaultValues=true`），
 *   无法真正解析 JSON，所以 [toSrt] / [timestamp] 做成纯函数单独覆盖。
 */
object BilibiliSubtitles {

    /** 一条字幕：起止时间（秒）+ 文本 */
    data class Cue(val fromSeconds: Double, val toSeconds: Double, val content: String)

    /** 解析字幕 JSON 的 `body`；坏条目（缺文本、时间倒置）直接跳过 */
    fun parse(jsonText: String): List<Cue> {
        val body = runCatching { JSONObject(jsonText).optJSONArray("body") }.getOrNull()
            ?: return emptyList()
        return (0 until body.length()).mapNotNull { i ->
            val item = body.optJSONObject(i) ?: return@mapNotNull null
            val content = item.optString("content").trim()
            if (content.isEmpty()) return@mapNotNull null
            val from = item.optDouble("from", -1.0)
            val to = item.optDouble("to", -1.0)
            // 缺时间或时间倒置的条目不猜默认值：直接丢掉，避免生成起止相同的坏行
            if (from.isNaN() || to.isNaN() || to <= from || from < 0.0) return@mapNotNull null
            Cue(fromSeconds = from, toSeconds = to, content = content)
        }
    }

    /** 字幕条目 → SRT 文本（序号 + 时间轴 + 文本 + 空行） */
    fun toSrt(cues: List<Cue>): String = buildString {
        cues.forEachIndexed { index, cue ->
            append(index + 1).append('\n')
            append(timestamp(cue.fromSeconds))
                .append(" --> ")
                .append(timestamp(cue.toSeconds))
                .append('\n')
            append(cue.content).append('\n')
            // 每条之间空一行；最后一条也留一个空行，部分播放器对缺尾换行的 SRT 不友好
            append('\n')
        }
    }

    /** 秒 → `HH:MM:SS,mmm`（SRT 时间码用逗号分隔毫秒） */
    fun timestamp(seconds: Double): String {
        val totalMs = (seconds * 1000.0).roundToLong().coerceAtLeast(0L)
        val hours = totalMs / 3_600_000L
        val minutes = totalMs % 3_600_000L / 60_000L
        val secs = totalMs % 60_000L / 1000L
        val millis = totalMs % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, secs, millis)
    }
}
