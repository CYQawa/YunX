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

import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 一条 `#EXT-X-KEY` 的加密方式判定结果。 */
internal enum class HlsKeyMethod {
    NONE, AES_128, AES_192, AES_256,
    /** KEYFORMAT 是 FairPlay / Widevine 等 DRM 体系：内容本身不可用原生 AES 解。 */
    DRM,
    /** SAMPLE-AES、未知 KEYFORMAT 等：明确不支持，直接失败。 */
    UNSUPPORTED
}

/**
 * 一条 `#EXT-X-KEY` 的已解析属性。
 * IV 存 16 字节二进制（属性缺失时为 null；属性写了但格式非法时 [ivMalformed] 为 true）。
 */
internal data class HlsKeyInfo(
    val method: String,
    val uri: String?,
    val iv: ByteArray?,
    val ivMalformed: Boolean,
    val keyFormat: String
)

/** `#EXT-X-BYTERANGE` 指定的字节区间，两端都包含；[length] 就是 length 属性。 */
internal data class HlsByteRange(val start: Long, val endInclusive: Long) {
    val length: Long get() = endInclusive - start + 1
}

/** `#EXT-X-MAP`：加密时它对应的 key 是 MAP 出现时正在生效的那一条；MAP 自身可带 BYTERANGE。 */
internal data class HlsInitSection(
    val uri: String,
    val key: HlsKeyInfo?,
    val range: HlsByteRange? = null
)

/** 一个分片及其生效的 key（METHOD=NONE 后 key 为 null）。 */
internal data class HlsSegment(
    val uri: String,
    val key: HlsKeyInfo?,
    val range: HlsByteRange? = null
)

internal data class HlsMediaPlaylist(
    val mediaSequence: Long,
    val init: HlsInitSection?,
    val segments: List<HlsSegment>
)

/**
 * 媒体播放列表（media playlist）的解析：EXT-X-MEDIA-SEQUENCE、EXT-X-KEY、EXT-X-MAP 和分片。
 * master playlist 的 EXT-X-STREAM-INF 解析仍在 [HlsDownloader] 完成，这里只处理媒体列表。
 */
internal object HlsPlaylistParser {
    fun parse(text: String): HlsMediaPlaylist {
        var mediaSequence = 0L
        var currentKey: HlsKeyInfo? = null
        var init: HlsInitSection? = null
        val segments = ArrayList<HlsSegment>()
        // #EXT-X-BYTERANGE 只作用于紧随其后的那一个分片；offset 省略时接在上一个分片的末尾
        var pendingRange: Pair<Long, Long?>? = null
        var previousRangeUri: String? = null
        var previousRangeEnd = 0L
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequence = line.substringAfter(':').trim()
                        .toLongOrNull()?.takeIf { it >= 0L } ?: 0L
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attributes = HlsCrypto.parseAttributes(line.substringAfter(':'))
                    val method = attributes["METHOD"].orEmpty()
                    if (method.trim().equals("NONE", ignoreCase = true)) {
                        currentKey = null
                    } else {
                        val ivText = attributes["IV"]
                        val iv = ivText?.let { HlsCrypto.parseIv(it) }
                        currentKey = HlsKeyInfo(
                            method = method,
                            uri = attributes["URI"],
                            iv = iv,
                            ivMalformed = ivText != null && iv == null,
                            keyFormat = attributes["KEYFORMAT"].orEmpty()
                        )
                    }
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    pendingRange = parseByteRange(line.substringAfter(':'))
                        ?: throw IllegalArgumentException("EXT-X-BYTERANGE 无效: $line")
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    if (init == null) {
                        val attributes = HlsCrypto.parseAttributes(line.substringAfter(':'))
                        val uri = attributes["URI"]
                        if (!uri.isNullOrBlank()) {
                            val range = attributes["BYTERANGE"]?.let { spec ->
                                val parsed = parseByteRange(spec)
                                    ?: throw IllegalArgumentException("EXT-X-MAP 的 BYTERANGE 无效: $spec")
                                // MAP 的 BYTERANGE 没有“上一个分片”可续，省略 offset 就是 0
                                val start = parsed.second ?: 0L
                                HlsByteRange(start, start + parsed.first - 1)
                            }
                            init = HlsInitSection(uri, currentKey, range)
                        }
                    }
                }
                line.startsWith("#") -> {}
                else -> {
                    val pending = pendingRange
                    pendingRange = null
                    if (pending == null) {
                        previousRangeUri = null
                        segments.add(HlsSegment(line, currentKey))
                    } else {
                        val (length, explicitStart) = pending
                        val start = explicitStart ?: run {
                            if (previousRangeUri != line) {
                                throw IllegalArgumentException("EXT-X-BYTERANGE 省略 offset 时，前一分片不是同一资源")
                            }
                            previousRangeEnd
                        }
                        segments.add(HlsSegment(line, currentKey, HlsByteRange(start, start + length - 1)))
                        previousRangeUri = line
                        previousRangeEnd = start + length
                    }
                }
            }
        }
        return HlsMediaPlaylist(mediaSequence, init, segments)
    }

    /** 解析 `length[@offset]`；两者都必须是非负整数（length 必须 > 0），否则返回 null。 */
    private fun parseByteRange(spec: String): Pair<Long, Long?>? {
        val text = spec.trim()
        if (text.isEmpty()) return null
        val at = text.indexOf('@')
        val lengthText = if (at < 0) text else text.substring(0, at).trim()
        val length = lengthText.toLongOrNull() ?: return null
        if (length <= 0) return null
        if (at < 0) return length to null
        val offset = text.substring(at + 1).trim().toLongOrNull() ?: return null
        if (offset < 0) return null
        return length to offset
    }
}

/**
 * HLS（RFC 8216 §4.3.2.4）AES-128/192/256 解密的纯计算部分：属性解析、IV 推导、JCE AES-CBC。
 * 网络请求与用户文案在 [HlsDownloader]，这里不依赖 Android，便于 JVM 单测。
 * 只用 JDK 自带 JCE（AES-192/256 在 JCE 默认策略下可用），不引入第三方加密库。
 */
internal object HlsCrypto {
    private const val IV_BYTES = 16

    /** 解析 `#EXT-X-KEY:` 冒号后的属性串；属性名统一大写，去掉包裹值的双引号。 */
    fun parseAttributes(raw: String): Map<String, String> {
        val attributes = LinkedHashMap<String, String>()
        var index = 0
        while (index < raw.length) {
            while (index < raw.length && (raw[index] == ',' || raw[index].isWhitespace())) index++
            if (index >= raw.length) break
            val equals = raw.indexOf('=', index)
            if (equals < 0) break
            val name = raw.substring(index, equals).trim().uppercase(Locale.ROOT)
            index = equals + 1
            while (index < raw.length && raw[index].isWhitespace()) index++
            val value: String
            if (index < raw.length && raw[index] == '"') {
                index++
                val start = index
                while (index < raw.length && raw[index] != '"') index++
                value = raw.substring(start, index)
                if (index < raw.length) index++
            } else {
                val start = index
                while (index < raw.length && raw[index] != ',') index++
                value = raw.substring(start, index).trim()
            }
            if (name.isNotEmpty()) attributes[name] = value
            while (index < raw.length && raw[index] != ',') index++
        }
        return attributes
    }

    /** `IV=0x...`（必须 0x 前缀 + 32 位十六进制）→ 16 字节；格式不合法返回 null。 */
    fun parseIv(value: String): ByteArray? {
        val text = value.trim()
        if (!text.startsWith("0x", ignoreCase = true)) return null
        val hex = text.substring(2)
        if (hex.length != IV_BYTES * 2) return null
        val out = ByteArray(IV_BYTES)
        for (i in 0 until IV_BYTES) {
            val high = hexValue(hex[i * 2])
            val low = hexValue(hex[i * 2 + 1])
            if (high < 0 || low < 0) return null
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /** 缺省 IV：128 位大端整数，值 = EXT-X-MEDIA-SEQUENCE + 分片在列表中的索引。 */
    fun sequenceIv(mediaSequence: Long, segmentIndex: Int): ByteArray {
        val value = mediaSequence + segmentIndex.toLong()
        val out = ByteArray(IV_BYTES)
        for (i in 0 until 8) out[IV_BYTES - 1 - i] = (value ushr (8 * i)).toByte()
        return out
    }

    private val DRM_KEY_FORMATS = setOf(
        "com.apple.streamingkeydelivery",
        "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
    )

    /** 判定这一条 KEY 是否可解：DRM / 不支持的方式必须显式失败，不能当明文硬下。 */
    fun classify(method: String, keyFormat: String): HlsKeyMethod {
        val format = keyFormat.trim().lowercase(Locale.ROOT)
        if (format.isNotEmpty() && format != "identity") {
            return if (format in DRM_KEY_FORMATS) HlsKeyMethod.DRM else HlsKeyMethod.UNSUPPORTED
        }
        return when (method.trim().uppercase(Locale.ROOT)) {
            "NONE" -> HlsKeyMethod.NONE
            "AES-128" -> HlsKeyMethod.AES_128
            "AES-192" -> HlsKeyMethod.AES_192
            "AES-256" -> HlsKeyMethod.AES_256
            else -> HlsKeyMethod.UNSUPPORTED
        }
    }

    /** AES-CBC（PKCS#5/PKCS#7 填充）解密用的 JCE Cipher；密钥长度 16/24/32 自动对应 AES-128/192/256。 */
    fun newDecryptCipher(key: ByteArray, iv: ByteArray): Cipher {
        require(iv.size == IV_BYTES) { "HLS IV must be 16 bytes" }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher
    }

    /** 一次性解密（单测用；下载走 [HlsDownloader] 里的流式版本）。 */
    fun decrypt(ciphertext: ByteArray, key: ByteArray, iv: ByteArray): ByteArray =
        newDecryptCipher(key, iv).doFinal(ciphertext)
}
