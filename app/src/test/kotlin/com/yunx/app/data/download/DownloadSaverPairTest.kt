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

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DownloadSaverPairTest {
    private val context = ContextWrapper(null)

    @Test
    fun missingImageDoesNotPreventDeletingPairedVideo() {
        val dir = Files.createTempDirectory("motion-delete-").toFile()
        try {
            val image = File(dir, "photo.jpg")
            val video = File(dir, "photo.mp4").apply { writeText("video") }

            assertFalse(DownloadSaver.delete(context, "${image.path}\n${video.path}"))
            assertFalse(video.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deletesBothFilesAndSupportsExistingSinglePath() {
        val dir = Files.createTempDirectory("motion-delete-").toFile()
        try {
            val image = File(dir, "photo.jpg").apply { writeText("image") }
            val video = File(dir, "photo.mp4").apply { writeText("video") }
            assertTrue(DownloadSaver.delete(context, "${image.path}\n${video.path}"))
            assertFalse(image.exists())
            assertFalse(video.exists())

            image.writeText("image")
            assertTrue(DownloadSaver.delete(context, image.path))
            assertFalse(image.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun opensPrimaryImageAndRejectsEmptyDelete() {
        assertEquals("content://image/1", DownloadSaver.primaryPath("content://image/1\ncontent://video/2"))
        assertEquals("/photo.jpg", DownloadSaver.primaryPath("/photo.jpg"))
        assertFalse(DownloadSaver.delete(context, "\n"))
    }
}
