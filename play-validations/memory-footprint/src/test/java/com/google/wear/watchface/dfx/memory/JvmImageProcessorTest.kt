/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.wear.watchface.dfx.memory

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class JvmImageProcessorTest {

    private val processor =
        JvmImageProcessor(EvaluationSettings.parseFromArguments("--watch-face", "test").get())

    @Test
    fun createImageReader_tinyTransparentVp8lWebp_decodesWithoutEofException() {
        val reader =
            processor.createImageReader(ByteArrayInputStream(TINY_TRANSPARENT_WEBP), "mask_off.webp")

        assertThat(reader).isNotNull()
        assertThat(reader!!.numImages).isEqualTo(1)
        assertThat(reader.getWidth(0)).isEqualTo(8)
        assertThat(reader.getHeight(0)).isEqualTo(8)

        val imageData = reader.read(0)!!
        assertThat(imageData.width).isEqualTo(8)
        assertThat(imageData.height).isEqualTo(8)
        assertThat(imageData.getRgb(0, 0)).isEqualTo(0)
    }

    @Test
    fun createImageReader_tinyOpaqueVp8lWebp_decodesWithoutEofException() {
        val reader =
            processor.createImageReader(ByteArrayInputStream(TINY_OPAQUE_WEBP), "mask_on.webp")

        assertThat(reader).isNotNull()
        assertThat(reader!!.numImages).isEqualTo(1)
        assertThat(reader.getWidth(0)).isEqualTo(8)
        assertThat(reader.getHeight(0)).isEqualTo(8)

        val imageData = reader.read(0)!!
        assertThat(imageData.width).isEqualTo(8)
        assertThat(imageData.height).isEqualTo(8)
        assertThat(imageData.getRgb(0, 0)).isEqualTo(-1)
    }

    private companion object {
        // Valid 28-byte 8x8 fully transparent lossless (VP8L) WebP.
        private val TINY_TRANSPARENT_WEBP =
            byteArrayOf(
                0x52, 0x49, 0x46, 0x46, 0x14, 0x00, 0x00, 0x00,
                0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x4c,
                0x08, 0x00, 0x00, 0x00, 0x2f, 0x07, 0xc0.toByte(), 0x01,
                0x10, 0x88.toByte(), 0x88.toByte(), 0x08,
            )

        // Valid 30-byte 8x8 fully opaque white lossless (VP8L) WebP.
        private val TINY_OPAQUE_WEBP =
            byteArrayOf(
                0x52, 0x49, 0x46, 0x46, 0x16, 0x00, 0x00, 0x00,
                0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x4c,
                0x0a, 0x00, 0x00, 0x00, 0x2f, 0x07, 0xc0.toByte(), 0x01,
                0x00, 0x45, 0xff.toByte(), 0x23, 0xfa.toByte(), 0x1f,
            )
    }
}
