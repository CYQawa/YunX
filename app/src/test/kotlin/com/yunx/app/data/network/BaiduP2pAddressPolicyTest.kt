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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seed 节点地址白名单测试：明文 Seed 通道可被中间人篡改，必须拒绝内网地址。
 */
class BaiduP2pAddressPolicyTest {

    @Test
    fun `accepts ordinary public ipv4`() {
        assertTrue(BaiduP2pAddressPolicy.isPublicIpv4("1.2.3.4"))
        assertTrue(BaiduP2pAddressPolicy.isPublicIpv4("8.8.8.8"))
        assertTrue(BaiduP2pAddressPolicy.isPublicIpv4("223.5.5.5"))
        assertTrue(BaiduP2pAddressPolicy.isPublicIpv4("203.0.114.1"))
    }

    @Test
    fun `rejects private loopback and link local ranges`() {
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("10.0.0.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("172.16.0.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("172.31.255.255"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("192.168.1.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("127.0.0.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("169.254.169.254"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("0.0.0.0"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("100.64.0.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("198.18.0.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("198.51.100.7"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("203.0.113.7"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("192.0.2.7"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("224.0.0.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("255.255.255.255"))
    }

    @Test
    fun `rejects non literal or ambiguous addresses`() {
        // 域名 / IPv6 / 端口 / 空串都不能当 IPv4 字面量
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("localhost"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("example.com"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("::1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("1.2.3.4:80"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4(""))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("1.2.3"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("1.2.3.4.5"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("1.2.3.256"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("1.2.3.-1"))
        // 前导零在部分解析器里是八进制，语义不唯一
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("010.0.0.1"))
        assertFalse(BaiduP2pAddressPolicy.isPublicIpv4("1.2.3.04"))
    }
}
