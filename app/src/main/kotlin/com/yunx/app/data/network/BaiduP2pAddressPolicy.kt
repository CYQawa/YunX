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

/**
 * 百度 P2P 数据面节点地址策略（纯函数，便于单测）。
 *
 * 背景：Seed 通道是**明文 HTTP**，节点列表（IP:port）没有任何完整性保护，中间人篡改 Seed
 * 响应即可把客户端引导到内网地址（SSRF / 探测用户内网），或让客户端只连攻击者控制的节点。
 * 这里做两道限制：
 *
 * 1. 只接受**公网 IPv4 字面量**（拒绝域名、拒绝 IPv6 字面量、拒绝非规范写法）；
 * 2. 私网 / 回环 / 链路本地 / 运营商 NAT / 组播 / 保留段全部拒绝。
 *
 * 注意：本策略只防「被引导到内网」，不能防「公网伪造节点返回自洽的假数据」——
 * 后者由分片 `Content-Crc` / `Content-MD5` 校验和最终的合并字节数校验兜底。
 */
object BaiduP2pAddressPolicy {

    /** 非公网网段（CIDR），任何命中都属于「不允许连接」的地址。 */
    private val BLOCKED_CIDRS = listOf(
        "0.0.0.0" to 8,        // 「本网络」
        "10.0.0.0" to 8,       // 私网
        "100.64.0.0" to 10,    // 运营商级 NAT（CGNAT）
        "127.0.0.0" to 8,      // 回环
        "169.254.0.0" to 16,   // 链路本地（含云元数据 169.254.169.254）
        "172.16.0.0" to 12,    // 私网
        "192.0.0.0" to 24,     // IETF 协议分配
        "192.0.2.0" to 24,     // TEST-NET-1
        "192.88.99.0" to 24,   // 6to4 中继（已废弃）
        "192.168.0.0" to 16,   // 私网
        "198.18.0.0" to 15,    // 基准测试
        "198.51.100.0" to 24,  // TEST-NET-2
        "203.0.113.0" to 24,   // TEST-NET-3
        "224.0.0.0" to 4,      // 组播
        "240.0.0.0" to 4       // 保留（含 255.255.255.255 广播）
    )

    /**
     * 是否为可直接连接的公网 IPv4 字面量。
     *
     * 只接受 `a.b.c.d` 十进制四段写法；前导零（`010` 这类八进制歧义）、空段、超过 255 的段、
     * 域名与 IPv6 字面量一律返回 false。
     */
    fun isPublicIpv4(ip: String): Boolean {
        val value = parseIpv4(ip) ?: return false
        for ((network, bits) in BLOCKED_CIDRS) {
            val base = parseIpv4(network) ?: continue
            if (inNetwork(value, base, bits)) return false
        }
        return true
    }

    /** 解析为 32 位无符号整数；非规范 IPv4 字面量返回 null。 */
    private fun parseIpv4(ip: String): Long? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            // 拒绝前导零：`010.0.0.1` 在部分库里会被当成八进制，语义不唯一。
            if (part.length > 1 && part[0] == '0') return null
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    private fun inNetwork(value: Long, base: Long, bits: Int): Boolean {
        if (bits <= 0) return true
        if (bits >= 32) return value == base
        val mask = (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
        return (value and mask) == (base and mask)
    }
}
