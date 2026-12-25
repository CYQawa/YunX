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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 百度下载协议的纯计算测试：psign 派生与 P2P AES-CTR 分片解密。
 *
 * ★ 这里的「加密」用测试内独立实现的同一套内核规则生成密文，
 *   不调用被测代码，避免自证式断言。
 */
class BaiduDownloadCryptoTest {

    private val keyHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val ivHex = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"

    /** 内核 P2P 加密 slice 大小：跨片解密是本类的核心用例。 */
    private val sliceSize = 8192

    @Test
    fun `makePsign sorts values by key and excludes psign itself`() {
        val params = linkedMapOf(
            "b" to "2",
            "psign" to "should-be-ignored",
            "a" to "1"
        )
        val expected = md5Hex(md5Hex("12") + BaiduDownloadCrypto.PSIGN_SK)
        assertEquals(expected, BaiduDownloadCrypto.makePsign(params))
    }

    @Test
    fun `makePsign is stable for same content in different insertion order`() {
        val first = linkedMapOf("time" to "1", "path" to "%2Fa", "rand" to "abc")
        val second = linkedMapOf("rand" to "abc", "path" to "%2Fa", "time" to "1")
        assertEquals(
            BaiduDownloadCrypto.makePsign(first),
            BaiduDownloadCrypto.makePsign(second)
        )
    }

    @Test
    fun `makePsign changes when any signed value changes`() {
        val base = linkedMapOf("time" to "1", "path" to "%2Fa")
        val changed = linkedMapOf("time" to "2", "path" to "%2Fa")
        assertTrue(BaiduDownloadCrypto.makePsign(base) != BaiduDownloadCrypto.makePsign(changed))
    }

    @Test
    fun `decryptP2pRange crosses 8192 byte slice boundary`() {
        
        // 3 个完整 slice + 100 字节，确保跨片
        val plain = ByteArray(sliceSize * 3 + 100) { index -> (index * 31 % 251).toByte() }
        val encrypted = plain.indices.chunked(sliceSize).fold(ByteArray(0)) { acc, indices ->
            val sliceIndex = indices.first() / sliceSize
            acc + encryptSlice(
                plain.copyOfRange(indices.first(), indices.last() + 1),
                sliceIndex.toLong()
            )
        }
        val decrypted = BaiduDownloadCrypto.decryptP2pRange(
            encrypted = encrypted,
            keyHex = keyHex,
            ivHex = ivHex,
            absoluteStart = 0L,
            sliceSize = sliceSize
        )
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun `decryptP2pRange handles non zero aligned start`() {
        
        val startSlice = 16L
        val plain = ByteArray(sliceSize * 2 + 7) { index -> (index * 17 % 253).toByte() }
        val encrypted = plain.indices.chunked(sliceSize).fold(ByteArray(0)) { acc, indices ->
            val sliceIndex = startSlice + indices.first() / sliceSize
            acc + encryptSlice(
                plain.copyOfRange(indices.first(), indices.last() + 1),
                sliceIndex
            )
        }
        val decrypted = BaiduDownloadCrypto.decryptP2pRange(
            encrypted = encrypted,
            keyHex = keyHex,
            ivHex = ivHex,
            absoluteStart = startSlice * sliceSize,
            sliceSize = sliceSize
        )
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun `decryptP2pRange rejects unaligned start`() {
        assertThrows(IllegalArgumentException::class.java) {
            BaiduDownloadCrypto.decryptP2pRange(
                encrypted = ByteArray(16),
                keyHex = keyHex,
                ivHex = ivHex,
                absoluteStart = 1L,
                sliceSize = sliceSize
            )
        }
    }

    @Test
    fun `decryptP2pRange returns empty for empty input`() {
        assertArrayEquals(
            ByteArray(0),
            BaiduDownloadCrypto.decryptP2pRange(
                encrypted = ByteArray(0),
                keyHex = keyHex,
                ivHex = ivHex,
                absoluteStart = 0L,
                sliceSize = sliceSize
            )
        )
    }

    /** 按内核规则独立派生 key/iv：SHA256(hexKey + decimal(sliceIndex))，IV 取前 16 字节。 */
    private fun encryptSlice(plain: ByteArray, sliceIndex: Long): ByteArray {
        val key = sha256((keyHex + sliceIndex).toByteArray(Charsets.US_ASCII))
        val iv = sha256((ivHex + sliceIndex).toByteArray(Charsets.US_ASCII)).copyOf(16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
