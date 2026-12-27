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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 改造点 C（分片并发 + 保序落盘）与 D（分片级断点续传）的纯 JVM 测试。 */
class HlsSegmentPipelineTest {

    private fun tempDir(): File = Files.createTempDirectory("yunx-hls-pipeline").toFile()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun stateJsonRoundTripsAndRejectsCorruption() {
        val state = HlsDownloadState(
            url = "https://example.com/a.m3u8?token=a\"b\\c\n",
            totalSegments = 3,
            completed = listOf(0, 2),
            bytesWritten = 1234
        )
        assertEquals(state, HlsDownloadState.parse(state.toJson()))
        assertNull(HlsDownloadState.parse("{not json"))
        assertNull(
            HlsDownloadState.parse(
                "{\"version\":2,\"url\":\"https://x/a.m3u8\",\"totalSegments\":3,\"completed\":[],\"bytesWritten\":0}"
            )
        )
        assertNull(
            HlsDownloadState.parse(
                "{\"version\":1,\"url\":\"https://x/a.m3u8\",\"totalSegments\":3,\"completed\":[3],\"bytesWritten\":0}"
            )
        )
        assertNull(
            HlsDownloadState.parse(
                "{\"version\":1,\"url\":\"https://x/a.m3u8\",\"totalSegments\":3,\"completed\":[1,1],\"bytesWritten\":0}"
            )
        )
        assertNull(
            HlsDownloadState.parse(
                "{\"version\":1,\"url\":\"https://x/a.m3u8\",\"totalSegments\":0,\"completed\":[],\"bytesWritten\":0}"
            )
        )
    }

    @Test
    fun onlyExistingNonEmptyPartsAreRestored() {
        val dir = tempDir()
        val parts = File(dir, "out.parts").apply { mkdirs() }
        for (i in listOf(0, 1, 3)) File(parts, HlsPartFiles.segmentFileName(i)).writeBytes(byteArrayOf(1))
        File(parts, HlsPartFiles.segmentFileName(2)).writeBytes(ByteArray(0))
        File(parts, HlsPartFiles.INIT_FILE_NAME).writeBytes(byteArrayOf(9))
        File(parts, "junk.bin").writeBytes(byteArrayOf(9))

        val state = HlsDownloadState("https://x/a.m3u8", 4, listOf(0, 1, 2, 3), 10)
        assertEquals(setOf(0, 1, 3), HlsPartFiles.restoredSegments(state, "https://x/a.m3u8", 4, parts))
        assertEquals(emptySet<Int>(), HlsPartFiles.restoredSegments(state, "https://x/other.m3u8", 4, parts))
        assertEquals(emptySet<Int>(), HlsPartFiles.restoredSegments(state, "https://x/a.m3u8", 5, parts))

        HlsPartFiles.cleanupUnusedParts(parts, setOf(0, 1, 3))
        assertEquals(
            setOf("part_0.tmp", "part_1.tmp", "part_3.tmp"),
            parts.listFiles()!!.map { it.name }.toSet()
        )
        dir.deleteRecursively()
    }

    @Test
    fun mergePutsInitBeforeSegmentsInIndexOrder() {
        val dir = tempDir()
        val parts = File(dir, "out.parts").apply { mkdirs() }
        File(parts, HlsPartFiles.INIT_FILE_NAME).writeBytes("INIT".toByteArray())
        File(parts, HlsPartFiles.segmentFileName(0)).writeBytes("AAA".toByteArray())
        File(parts, HlsPartFiles.segmentFileName(1)).writeBytes("BB".toByteArray())
        File(parts, HlsPartFiles.segmentFileName(2)).writeBytes("C".toByteArray())
        val out = File(dir, "out.bin")
        assertEquals(10L, HlsPartFiles.merge(out, parts, 3, hasInit = true))
        assertEquals("INITAAABBC", out.readText())
        dir.deleteRecursively()
    }

    @Test
    fun twentySegmentsDownloadedConcurrentlyMatchSerialBytes() = runBlocking<Unit> {
        val dir = tempDir()
        val parts = File(dir, "out.parts").apply { mkdirs() }
        val payloads = (0 until 20).map { i ->
            ByteArray(4096) { j -> ((j * 31 + i * 7) and 0xFF).toByte() }
        }
        val expected = ByteArrayOutputStream().apply { payloads.forEach { write(it) } }.toByteArray()

        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        withContext(Dispatchers.Default) {
            HlsSegmentRunner.run((0 until 20).toList(), concurrency = 4) { index ->
                val now = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, now) }
                try {
                    delay(5)
                    File(parts, HlsPartFiles.segmentFileName(index)).writeBytes(payloads[index])
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        assertTrue("并发数应被限制在 4 以内，实际 ${maxActive.get()}", maxActive.get() <= 4)
        assertTrue("应当真的并发执行，实际 ${maxActive.get()}", maxActive.get() > 1)

        val out = File(dir, "out.mp4")
        assertEquals(expected.size.toLong(), HlsPartFiles.merge(out, parts, 20, hasInit = false))
        assertEquals(md5Hex(expected), md5Hex(out.readBytes()))
        dir.deleteRecursively()
    }

    @Test
    fun failedSegmentIsRetriedOnlyForItself() = runBlocking<Unit> {
        val attempts = ConcurrentHashMap<Int, AtomicInteger>()
        val indices = (0 until 8).toList()
        HlsSegmentRunner.run(indices, concurrency = 4, retryDelaysMs = listOf(1L, 2L, 3L)) { index ->
            val count = attempts.computeIfAbsent(index) { AtomicInteger() }.incrementAndGet()
            if (index == 3 && count <= 2) throw IllegalStateException("boom")
        }
        for (i in indices) {
            assertEquals(if (i == 3) 3 else 1, attempts[i]!!.get())
        }
    }

    @Test
    fun segmentGivesUpAfterThreeRetries() = runBlocking<Unit> {
        val attempts = AtomicInteger()
        var caught = false
        try {
            HlsSegmentRunner.run(listOf(0), concurrency = 1, retryDelaysMs = listOf(1L, 2L, 3L)) {
                attempts.incrementAndGet()
                throw IllegalStateException("boom")
            }
        } catch (e: IllegalStateException) {
            caught = true
            assertEquals("boom", e.message)
        }
        assertTrue(caught)
        assertEquals(4, attempts.get())
        assertEquals(listOf(500L, 1000L, 2000L), HlsSegmentRunner.DEFAULT_RETRY_DELAYS_MS)
    }

    @Test
    fun deterministicHlsFailureIsNotRetried() = runBlocking<Unit> {
        val attempts = AtomicInteger()
        var caught = false
        try {
            HlsSegmentRunner.run(listOf(0), concurrency = 1, retryDelaysMs = listOf(1L, 2L, 3L)) {
                attempts.incrementAndGet()
                throw HlsDownloadException("DRM")
            }
        } catch (e: HlsDownloadException) {
            caught = true
        }
        assertTrue(caught)
        assertEquals(1, attempts.get())
    }

    @Test
    fun concurrencyIsClampedToAtLeastOne() = runBlocking<Unit> {
        val attempts = AtomicInteger()
        HlsSegmentRunner.run(listOf(0, 1), concurrency = 0, retryDelaysMs = emptyList()) {
            attempts.incrementAndGet()
        }
        assertEquals(2, attempts.get())
    }
}
