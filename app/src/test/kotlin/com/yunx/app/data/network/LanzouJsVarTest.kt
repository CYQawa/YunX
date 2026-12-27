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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 蓝奏分享页 JS 参数提取的纯逻辑单测（issue #343）。
 *
 * 新版页面会先声明空占位再赋真值、且变量名随机（`isngis` / `vidksek` 等），
 * 这里锁定「取最后一个非空赋值」「变量名必须完整匹配」两条规则。
 *
 * 另覆盖 #343 后续的泛型标题问题：`<title>` 只是「文件」时不能当文件名，
 * 要继续找 `class="n"` / `var filename`，下载时也要退到接口返回的 `inf` 真名。
 */
class LanzouJsVarTest {

    private val api = LanzouApi()

    @Test
    fun `重复声明时取最后一个非空值`() {
        val html = """
            function down_p(){
                var isngis = '';
                var isngis = 'A2UFOwEwADFVXAY5BTVW';
                data : { 'action':'downprocess','sign':isngis,'kd':kdns,'p':pwd, }
            }
        """.trimIndent()
        assertEquals("A2UFOwEwADFVXAY5BTVW", api.jsVar(html, "isngis"))
    }

    @Test
    fun `随机变量名同样可取值`() {
        val html = "var vidksek = 'AGZbZQ08VWQGDwM8';"
        assertEquals("AGZbZQ08VWQGDwM8", api.jsVar(html, "vidksek"))
    }

    @Test
    fun `postsign 不会被当作 sign`() {
        val html = """
            var postsign = 'c';
            var posign = '?';
        """.trimIndent()
        assertNull(api.jsVar(html, "sign"))
        assertEquals("c", api.jsVar(html, "postsign"))
    }

    @Test
    fun `只有空占位时返回 null`() {
        val html = "var isngis = '';"
        assertNull(api.jsVar(html, "isngis"))
    }

    @Test
    fun `旧的 wp_sign 写法保持可用`() {
        val html = "var wp_sign = 'abc123';"
        assertEquals("abc123", api.jsVar(html, "wp_sign"))
    }

    @Test
    fun `泛型标题文件时继续取 class n 的真名`() {
        val html = """
            <html><head><title>文件 - 蓝奏云</title></head>
            <body><div class="n">真实文件名.apk</div></body></html>
        """.trimIndent()
        assertEquals("真实文件名.apk", api.extractTitle(html))
    }

    @Test
    fun `泛型标题且无 class n 时继续取 var filename`() {
        val html = """
            <title>文件</title>
            <script>var filename = ''; var filename = 'report-2026.pdf';</script>
        """.trimIndent()
        assertEquals("report-2026.pdf", api.extractTitle(html))
    }

    @Test
    fun `class n 也是泛型名时继续取 var filename`() {
        val html = """
            <title>文件</title><div class="n">文件</div>
            <script>var filename = 'movie.mkv';</script>
        """.trimIndent()
        assertEquals("movie.mkv", api.extractTitle(html))
    }

    @Test
    fun `只有泛型标题时返回空以便下载时用 inf`() {
        assertEquals("", api.extractTitle("<title>文件 - 蓝奏云</title>"))
    }

    @Test
    fun `带后缀的真名不被当成泛型标题`() {
        assertEquals("文件.pdf", api.extractTitle("<title>文件.pdf - 蓝奏云</title>"))
        assertEquals("report.pdf", api.extractTitle("<title>report.pdf - 蓝奏云</title>"))
    }

    @Test
    fun `fname 是泛型名时下载文件名改用 inf 真名`() {
        assertEquals("真实文件名.apk", api.resolveDownloadFilename("文件", "真实文件名.apk"))
        assertEquals("真实文件名.apk", api.resolveDownloadFilename("", "真实文件名.apk"))
    }

    @Test
    fun `文件夹成员的 name_all 真名不被 inf 覆盖`() {
        assertEquals("成员真名.zip", api.resolveDownloadFilename("成员真名.zip", "inf里的名字.zip"))
    }

    @Test
    fun `两边都无效时保留兜底不返回空名`() {
        assertEquals("文件", api.resolveDownloadFilename("文件", "文件"))
        assertEquals("文件", api.resolveDownloadFilename("文件", ""))
        assertEquals("", api.resolveDownloadFilename("", ""))
    }
}
