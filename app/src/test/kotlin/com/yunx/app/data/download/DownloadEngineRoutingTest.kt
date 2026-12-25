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

import com.yunx.app.data.prefs.SettingsRepository
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载引擎分流策略测试。
 *
 * 分流错了会「静默走错引擎」：百度 P2P 快照被交给 Gopeed、需要本地后处理的合轨任务
 * 被交给 Gopeed，都会得到一个看不懂的失败。
 */
class DownloadEngineRoutingTest {

    private fun route(
        platform: String,
        needMerge: Boolean = false,
        engine: String = SettingsRepository.ENGINE_GOPEED,
        engineInstalled: Boolean = true,
        baiduDownloadMode: String = SettingsRepository.BAIDU_DOWNLOAD_MODE_CDN
    ): Boolean = shouldUseEngineForTask(
        platform = platform,
        needMerge = needMerge,
        engine = engine,
        engineInstalled = engineInstalled,
        baiduDownloadMode = baiduDownloadMode
    )

    @Test
    fun `ordinary task goes to installed gopeed engine`() {
        assertTrue(route(DownloadPlatform.QUARK))
        assertTrue(route(DownloadPlatform.BAIDU))
        assertTrue(route(DownloadPlatform.MAGNET))
    }

    @Test
    fun `builtin engine is always kept`() {
        assertFalse(route(DownloadPlatform.QUARK, engine = SettingsRepository.ENGINE_BUILTIN))
    }

    @Test
    fun `gopeed that is not installed is not used`() {
        assertFalse(route(DownloadPlatform.QUARK, engineInstalled = false))
    }

    @Test
    fun `tasks needing local post processing stay on builtin engine`() {
        assertFalse(route(DownloadPlatform.QUARK, needMerge = true))
        assertFalse(route(DownloadPlatform.BAIDU, needMerge = true))
    }

    @Test
    fun `github downloads always use builtin engine`() {
        assertFalse(route(DownloadPlatform.GITHUB))
    }

    @Test
    fun `baidu p2p mode always uses builtin engine`() {
        assertFalse(
            route(
                DownloadPlatform.BAIDU,
                baiduDownloadMode = SettingsRepository.BAIDU_DOWNLOAD_MODE_P2P
            )
        )
        // 非百度平台不受百度下载方式影响
        assertTrue(
            route(
                DownloadPlatform.QUARK,
                baiduDownloadMode = SettingsRepository.BAIDU_DOWNLOAD_MODE_P2P
            )
        )
    }
}
