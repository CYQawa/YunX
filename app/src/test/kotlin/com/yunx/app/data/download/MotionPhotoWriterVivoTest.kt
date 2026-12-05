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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat

class MotionPhotoWriterVivoTest {

    @Test
    fun reproducesVivoUuidBoxFromNeo9sProPlusSample() {
        val box = MotionPhotoWriter.vivoUuidBox(
            livePhotoId = "1794798912297a7167b100000000",
            model = "iQOO Neo9S Pro+",
            imageTime = 56
        )

        assertEquals(369, box.size)
        assertEquals(
            "ef5bbfb5b7c76ac97c09dd091c93c92d5dfe4629aa2a890d81a2a4232e59425a",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(box))
        )
    }

    @Test
    fun reproducesVivoJpegTailFromNeo9sProPlusSample() {
        val tail = MotionPhotoWriter.vivoJpegTail(
            livePhotoId = "1794798912297a7167b100000000",
            model = "iQOO Neo9S Pro+"
        )

        assertEquals(409, tail.size)
        assertEquals(
            "c4ca41703426a7964e777c04f4b2093e0734b46100326c3cbb66c1d36c132cb0",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(tail))
        )
    }

    @Test
    fun writesMatchingVivoPairEndMarkers() {
        val dir = Files.createTempDirectory("vivo-pair-").toFile()
        try {
            val still = File(dir, "still.bin").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            }
            val motion = File(dir, "motion.mp4").apply {
                writeBytes(byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()))
            }
            val image = File(dir, "IMAGE.jpg")
            val video = File(dir, "IMAGE.mp4")

            assertTrue(
                MotionPhotoWriter.writeVivoPair(
                    still,
                    motion,
                    image,
                    video,
                    livePhotoId = "1794798912297a7167b100000000",
                    model = "iQOO Neo9S Pro+",
                    imageTime = 56
                )
            )
            assertTrue(image.readBytes().endsWith(MotionPhotoWriter.vivoJpegTail(
                "1794798912297a7167b100000000",
                "iQOO Neo9S Pro+"
            )))
            assertTrue(video.readBytes().endsWith(MotionPhotoWriter.vivoUuidBox(
                "1794798912297a7167b100000000",
                "iQOO Neo9S Pro+",
                56
            )))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun ByteArray.endsWith(suffix: ByteArray): Boolean =
        suffix.isEmpty() ||
            (size >= suffix.size && suffix.indices.all { this[size - suffix.size + it] == suffix[it] })
}
