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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Seed `query_peer` 响应解析与 `PeerNode.covers` 区间边界测试。
 *
 * `covers` 决定「哪个节点负责这段字节」：区间算错会把请求打到不负责该区间的节点上，
 * 服务端返回 404 invalid fgid，表现为莫名其妙的下载失败。
 */
class BaiduP2pProtoTest {

    private val block = 2L * 1024L * 1024L

    private fun peerNode(ranges: List<BaiduP2pProto.PeerRange>) = BaiduP2pProto.PeerNode(
        peerId = "0011",
        ip = "1.2.3.4",
        tcpPort = 8080,
        publicPort = 80,
        resourceVersion = 0L,
        ranges = ranges
    )

    @Test
    fun `covers accepts request fully inside a range`() {
        val node = peerNode(listOf(BaiduP2pProto.PeerRange(28, 42)))
        assertTrue(node.covers(28 * block, block))
        assertTrue(node.covers(41 * block, block))
        assertTrue(node.covers(28 * block - 0, 1))
    }

    @Test
    fun `covers rejects request ending beyond the exclusive block end`() {
        val node = peerNode(listOf(BaiduP2pProto.PeerRange(28, 42)))
        // 区间是 [28 * 2MiB, 42 * 2MiB)，最后一个字节是 42*2MiB - 1
        assertTrue(node.covers(42 * block - 1, 1))
        assertFalse(node.covers(42 * block - 1, 2))
        assertFalse(node.covers(42 * block, 1))
    }

    @Test
    fun `covers rejects request starting before the range`() {
        val node = peerNode(listOf(BaiduP2pProto.PeerRange(28, 42)))
        assertFalse(node.covers(28 * block - 1, 2))
        assertFalse(node.covers(27 * block, block))
    }

    @Test
    fun `covers rejects invalid offset or length`() {
        val node = peerNode(listOf(BaiduP2pProto.PeerRange(0, 1)))
        assertFalse(node.covers(-1L, 1L))
        assertFalse(node.covers(0L, 0L))
        assertFalse(node.covers(0L, -5L))
    }

    @Test
    fun `covers matches any of multiple disjoint ranges`() {
        val node = peerNode(listOf(BaiduP2pProto.PeerRange(0, 1), BaiduP2pProto.PeerRange(10, 12)))
        assertTrue(node.covers(0L, block))
        assertTrue(node.covers(10 * block, 2 * block))
        assertFalse(node.covers(1 * block, block))
    }

    @Test
    fun `covers treats empty range list as no coverage`() {
        assertFalse(peerNode(emptyList()).covers(0L, 1L))
    }

    @Test
    fun `parseQueryPeerResponse decodes result size peers and ranges`() {
        val range = bytesField(
            14,
            varintField(1, 28) + varintField(2, 42)
        )
        val peer = bytesField(
            6,
            bytesField(1, byteArrayOf(0x01, 0x02)) +
                varintField(2, 0x01020304L) +
                varintField(4, 8080L) +
                varintField(6, 80L) +
                range
        )
        val relay = bytesField(7, varintField(1, 1))
        val payload = varintField(2, 0L) + varintField(4, 123456L) +
            varintField(5, 30L) + peer + relay

        val response = BaiduP2pProto.parseQueryPeerResponse(payload)
        assertNotNull(response)
        requireNotNull(response)
        assertEquals(0, response.result)
        assertEquals(123456L, response.fileSize)
        assertEquals(30, response.queryInterval)
        // peerCount = 直连节点 + relay 计数
        assertEquals(2, response.peerCount)
        assertEquals(1, response.peers.size)
        val node = response.peers.single()
        assertEquals("1.2.3.4", node.ip)
        assertEquals(80, node.publicPort)
        assertEquals(listOf(BaiduP2pProto.PeerRange(28, 42)), node.ranges)
        assertTrue(node.covers(28 * block, block))
    }

    @Test
    fun `parseQueryPeerResponse returns null when result field is missing`() {
        assertNull(BaiduP2pProto.parseQueryPeerResponse(ByteArray(0)))
        assertNull(BaiduP2pProto.parseQueryPeerResponse(varintField(4, 100L)))
    }

    @Test
    fun `parseQueryPeerResponse skips unknown fields and drops peers without ranges`() {
        val peerWithoutRange = bytesField(
            6,
            varintField(2, 0x01020304L) + varintField(6, 80L)
        )
        val payload = varintField(2, 1L) + varintField(99, 7L) + peerWithoutRange
        val response = BaiduP2pProto.parseQueryPeerResponse(payload)
        assertNotNull(response)
        requireNotNull(response)
        assertEquals(1, response.result)
        assertTrue(response.peers.isEmpty())
    }

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var current = value
        while (current and 0x7FL.inv() != 0L) {
            out.write(((current and 0x7F) or 0x80).toInt())
            current = current ushr 7
        }
        out.write((current and 0x7F).toInt())
        return out.toByteArray()
    }

    private fun varintField(field: Int, value: Long): ByteArray =
        varint(((field.toLong() shl 3) or 0L)) + varint(value)

    private fun bytesField(field: Int, value: ByteArray): ByteArray =
        varint((field.toLong() shl 3) or 2L) + varint(value.size.toLong()) + value
}
