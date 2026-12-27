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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsEncryptionTest {

    @Test
    fun parsesQuotedAndUnquotedAttributes() {
        val attrs = HlsCrypto.parseAttributes(
            "METHOD=AES-128,URI=\"https://example.com/key?a=1,2\",IV=0x00000000000000000000000000000001,KEYFORMAT=\"identity\""
        )
        assertEquals("AES-128", attrs["METHOD"])
        assertEquals("https://example.com/key?a=1,2", attrs["URI"])
        assertEquals("0x00000000000000000000000000000001", attrs["IV"])
        assertEquals("identity", attrs["KEYFORMAT"])
    }

    @Test
    fun parsesIvOnlyWhen16BytesHex() {
        val iv = HlsCrypto.parseIv("0x00000000000000000000000000000001")
        assertTrue(iv != null && iv.size == 16 && iv[15] == 1.toByte())
        assertTrue(HlsCrypto.parseIv("0XFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF")!!.all { it == (-1).toByte() })
        assertNull(HlsCrypto.parseIv("0x1234"))
        assertNull(HlsCrypto.parseIv("1234"))
        assertNull(HlsCrypto.parseIv("0xGG000000000000000000000000000001"))
    }

    @Test
    fun sequenceIvIsBigEndianMediaSequencePlusIndex() {
        val iv = HlsCrypto.sequenceIv(257, 3)
        val expected = ByteArray(16)
        expected[14] = 1
        expected[15] = 4
        assertTrue(iv.contentEquals(expected))

        assertTrue(HlsCrypto.sequenceIv(0, 0).all { it == 0.toByte() })

        val big = HlsCrypto.sequenceIv(0x0102030405060708L, 0)
        assertTrue(
            big.contentEquals(
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8)
            )
        )
    }

    @Test
    fun classifiesSupportedAndUnsupportedKeyMethods() {
        assertEquals(HlsKeyMethod.AES_128, HlsCrypto.classify("AES-128", ""))
        assertEquals(HlsKeyMethod.AES_192, HlsCrypto.classify("aes-192", "identity"))
        assertEquals(HlsKeyMethod.AES_256, HlsCrypto.classify("AES-256", ""))
        assertEquals(HlsKeyMethod.NONE, HlsCrypto.classify("NONE", ""))
        assertEquals(HlsKeyMethod.UNSUPPORTED, HlsCrypto.classify("SAMPLE-AES", ""))
        assertEquals(HlsKeyMethod.UNSUPPORTED, HlsCrypto.classify("AES-128", "urn:uuid:other"))
        assertEquals(
            HlsKeyMethod.DRM,
            HlsCrypto.classify("AES-128", "com.apple.streamingkeydelivery")
        )
        assertEquals(
            HlsKeyMethod.DRM,
            HlsCrypto.classify("AES-128", "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
        )
    }

    @Test
    fun parsesKeysMapsAndSegmentsWithInheritance() {
        val playlist = HlsPlaylistParser.parse(
            listOf(
                "#EXTM3U",
                "#EXT-X-MEDIA-SEQUENCE:7",
                "#EXT-X-MAP:URI=\"init.mp4\"",
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key1.bin\",IV=0x00000000000000000000000000000001",
                "#EXTINF:4.0,",
                "seg0.ts",
                "#EXTINF:4.0,",
                "seg1.ts",
                "#EXT-X-KEY:METHOD=NONE",
                "#EXTINF:4.0,",
                "plain.ts",
                "#EXT-X-KEY:METHOD=AES-256,URI=\"key2.bin\"",
                "#EXTINF:4.0,",
                "seg2.ts"
            ).joinToString("\n")
        )
        assertEquals(7L, playlist.mediaSequence)
        assertEquals("init.mp4", playlist.init?.uri)
        assertNull(playlist.init?.key)

        assertEquals(4, playlist.segments.size)
        val first = playlist.segments[0]
        assertEquals("seg0.ts", first.uri)
        assertEquals("AES-128", first.key?.method)
        assertEquals("key1.bin", first.key?.uri)
        assertTrue(first.key?.iv?.contentEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)) == true)
        assertFalse(first.key!!.ivMalformed)
        assertTrue(first.key === playlist.segments[1].key)

        assertNull(playlist.segments[2].key)

        val last = playlist.segments[3]
        assertEquals("AES-256", last.key?.method)
        assertEquals("key2.bin", last.key?.uri)
        assertNull(last.key?.iv)
        assertFalse(last.key!!.ivMalformed)
    }

    @Test
    fun encryptedMapUsesCurrentKeyAndMalformedIvIsFlagged() {
        val playlist = HlsPlaylistParser.parse(
            listOf(
                "#EXTM3U",
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\",IV=0xZZ",
                "#EXT-X-MAP:URI=\"init.mp4\"",
                "#EXTINF:1.0,",
                "seg.ts"
            ).joinToString("\n")
        )
        val key = playlist.init?.key
        assertTrue(key != null)
        assertTrue(key!!.ivMalformed)
        assertNull(key.iv)
        assertTrue(key === playlist.segments[0].key)
    }

    @Test
    fun decryptsAesCbcForAllKeyLengths() {
        for (size in intArrayOf(16, 24, 32)) {
            val key = ByteArray(size) { (it + 1).toByte() }
            val iv = ByteArray(16) { (it * 3).toByte() }
            val plain = "hello HLS AES-CBC 解密测试".toByteArray(Charsets.UTF_8)
            val encrypt = Cipher.getInstance("AES/CBC/PKCS5Padding")
            encrypt.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val ciphertext = encrypt.doFinal(plain)
            assertTrue(plain.contentEquals(HlsCrypto.decrypt(ciphertext, key, iv)))
        }
    }

    @Test
    fun parsesByteRangeSegmentsWithExplicitAndImplicitOffsets() {
        val playlist = HlsPlaylistParser.parse(
            listOf(
                "#EXTM3U",
                "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"800@0\"",
                "#EXT-X-BYTERANGE:1000@800",
                "#EXTINF:4.0,",
                "media.mp4",
                "#EXT-X-BYTERANGE:500",
                "#EXTINF:4.0,",
                "media.mp4",
                "#EXTINF:4.0,",
                "plain.mp4",
                "#EXT-X-BYTERANGE:200@5000",
                "#EXTINF:4.0,",
                "media.mp4",
                "#EXT-X-BYTERANGE:100",
                "#EXTINF:4.0,",
                "media.mp4"
            ).joinToString("\n")
        )
        val initRange = playlist.init?.range
        assertEquals(0L, initRange?.start)
        assertEquals(799L, initRange?.endInclusive)
        assertEquals(800L, initRange?.length)

        assertEquals(5, playlist.segments.size)
        assertEquals(HlsByteRange(800, 1799), playlist.segments[0].range)
        assertEquals(HlsByteRange(1800, 2299), playlist.segments[1].range)
        assertNull(playlist.segments[2].range)
        assertEquals(HlsByteRange(5000, 5199), playlist.segments[3].range)
        // 省略 offset：接在上一段同一个资源的 BYTERANGE 之后
        assertEquals(HlsByteRange(5200, 5299), playlist.segments[4].range)
    }

    @Test
    fun mapByteRangeWithoutOffsetStartsAtZero() {
        val playlist = HlsPlaylistParser.parse(
            listOf(
                "#EXTM3U",
                "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"720\"",
                "#EXTINF:1.0,",
                "s.ts"
            ).joinToString("\n")
        )
        assertEquals(HlsByteRange(0, 719), playlist.init?.range)
        assertNull(playlist.segments[0].range)
    }

    @Test
    fun byteRangeWithoutOffsetCannotGuessWhenNotContinuingSameResource() {
        // 换了一个资源却省略 offset
        var threw = false
        try {
            HlsPlaylistParser.parse(
                listOf(
                    "#EXTM3U",
                    "#EXT-X-BYTERANGE:100@0",
                    "a.ts",
                    "#EXT-X-BYTERANGE:50",
                    "b.ts"
                ).joinToString("\n")
            )
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)

        // 上一个分片不是 BYTERANGE（普通整片），无法推算起点
        threw = false
        try {
            HlsPlaylistParser.parse(
                listOf(
                    "#EXTM3U",
                    "a.ts",
                    "#EXT-X-BYTERANGE:50",
                    "a.ts"
                ).joinToString("\n")
            )
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun byteRangeRejectsInvalidLengthOrOffset() {
        for (spec in listOf("0", "-5", "12@-1", "abc", "12@", "@5")) {
            var threw = false
            try {
                HlsPlaylistParser.parse(
                    listOf("#EXTM3U", "#EXT-X-BYTERANGE:$spec", "a.ts").joinToString("\n")
                )
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue("应拒绝 $spec", threw)
        }
    }
}
