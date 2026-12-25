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

package com.yunx.app.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2P 快照（`baidu-p2p://`）往返编解码测试。
 *
 * 快照直接写进 `download_task.url`，重启后靠它恢复 fgid/uid/加密 key，因此
 * 「编码 → 解码」必须逐字段无损，且非法输入必须返回 null 而不是半成品。
 */
class BaiduP2pSpecTest {

    private fun sample() = BaiduP2pSpec(
        fgid = "0123456789abcdef0123456789abcdef",
        fsId = "9876543210",
        uid = "1000001",
        // 中文、空格、竖线、等号、换行都要能安全往返（路径来自真实文件名）
        path = "/YunX临时转存/电影 | 第 1 集 = 试看.mp4",
        fileSize = 5L * 1024 * 1024 + 123,
        encryptKeys = listOf(
            BaiduEncryptKey(
                algorithmBit = 256,
                algorithmIv = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                algorithmMode = "CTR",
                key = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
                padding = "NoPadding",
                sliceSize = 8192,
                version = 7L
            )
        ),
        sl = 120L,
        fsl = -1L,
        localTime = 1_700_000_000L,
        serverTime = 1_700_000_123L,
        devuid = "AABBCCDDEEFF00112233445566778899",
        deviceId = "348642637967375013",
        cdnUrls = listOf(
            "https://appall01.baidupcs.com/file/abc?sign=xyz%3D&time=1",
            "https://appall02.baidupcs.com/file/def"
        )
    )

    @Test
    fun `encode decode round trip keeps every field`() {
        val original = sample()
        val decoded = BaiduP2pSpec.decode(original.toUrl())
        assertEquals(original, decoded)
    }

    @Test
    fun `encoded url carries p2p prefix and is not a http url`() {
        val url = sample().toUrl()
        assertTrue(BaiduP2pSpec.isP2p(url))
        assertFalse(BaiduP2pSpec.isP2p("https://pan.baidu.com/x"))
        assertFalse(url.startsWith("http"))
    }

    @Test
    fun `decode rejects non p2p url`() {
        assertNull(BaiduP2pSpec.decode("https://pan.baidu.com/s/1abc"))
        assertNull(BaiduP2pSpec.decode(""))
    }

    @Test
    fun `decode rejects malformed payload`() {
        // 非 base64 字符
        assertNull(BaiduP2pSpec.decode(BaiduP2pSpec.PREFIX + "!!!not-base64!!!"))
        // 只保留前缀 + 极少字节：解码后缺少 fgid/uid/size 等必填字段
        val url = sample().toUrl()
        assertNull(BaiduP2pSpec.decode(url.substring(0, BaiduP2pSpec.PREFIX.length + 6)))
    }

    @Test
    fun `decode rejects payload without required fields`() {
        val text = "v=2\nfgid=abc\nuid=1\npath=%2Fx\nsize=0\n"
        val url = BaiduP2pSpec.PREFIX +
            BaiduDownloadCrypto.encodeBase64Url(text.toByteArray(Charsets.UTF_8))
        // size <= 0 视为非法快照，避免用 0 去规划分片
        assertNull(BaiduP2pSpec.decode(url))
    }

    @Test
    fun `decode keeps empty optional fields as defaults`() {
        val text = "v=2\nfgid=abc\nuid=42\npath=%2Ftmp%2Fa.bin\nsize=1024\n"
        val url = BaiduP2pSpec.PREFIX +
            BaiduDownloadCrypto.encodeBase64Url(text.toByteArray(Charsets.UTF_8))
        val spec = BaiduP2pSpec.decode(url)
        requireNotNull(spec)
        assertEquals("abc", spec.fgid)
        assertEquals(42L.toString(), spec.uid)
        assertEquals(1024L, spec.fileSize)
        assertEquals(120L, spec.sl)
        assertEquals(-1L, spec.fsl)
        assertTrue(spec.encryptKeys.isEmpty())
        assertTrue(spec.cdnUrls.isEmpty())
    }
}
