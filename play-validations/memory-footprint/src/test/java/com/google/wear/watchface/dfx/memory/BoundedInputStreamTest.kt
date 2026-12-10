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
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class BoundedInputStreamTest {

    @Test
    fun constructor_rejectsNegativeMaxBytes() {
        assertThrows(IllegalArgumentException::class.java) {
            BoundedInputStream(ByteArrayInputStream(ByteArray(0)), -1L)
        }
    }

    @Test
    fun readSingleByte_allowsUpToExactLimitAndReturnsEof() {
        val payload = byteArrayOf(10, 20, 30, 40)
        val bounded = BoundedInputStream(ByteArrayInputStream(payload), payload.size.toLong())

        assertThat(bounded.read()).isEqualTo(10)
        assertThat(bounded.read()).isEqualTo(20)
        assertThat(bounded.read()).isEqualTo(30)
        assertThat(bounded.read()).isEqualTo(40)
        assertThat(bounded.read()).isEqualTo(-1)
    }

    @Test
    fun readSingleByte_throwsWhenExceedingLimitAndStaysFailed() {
        val delegate = CountingInputStream(byteArrayOf(1, 2, 3, 4))
        val bounded = BoundedInputStream(delegate, 2L)

        assertThat(bounded.read()).isEqualTo(1)
        assertThat(bounded.read()).isEqualTo(2)

        val firstError = assertThrows(IOException::class.java) { bounded.read() }
        assertThat(firstError).hasMessageThat().contains("exceeds maximum size")
        val bytesConsumedAtFailure = delegate.bytesRead

        val secondError = assertThrows(IOException::class.java) { bounded.read() }
        assertThat(secondError).hasMessageThat().contains("exceeds maximum size")
        assertThat(delegate.bytesRead).isEqualTo(bytesConsumedAtFailure)
    }

    @Test
    fun readArray_allowsUpToExactLimitAcrossChunks() {
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
        val bounded = BoundedInputStream(ByteArrayInputStream(payload), payload.size.toLong())

        val firstChunk = ByteArray(4)
        assertThat(bounded.read(firstChunk)).isEqualTo(4)
        assertThat(firstChunk).isEqualTo(byteArrayOf(1, 2, 3, 4))

        val offsetBuffer = ByteArray(5)
        assertThat(bounded.read(offsetBuffer, 2, 3)).isEqualTo(2)
        assertThat(offsetBuffer).isEqualTo(byteArrayOf(0, 0, 5, 6, 0))
        assertThat(bounded.read(ByteArray(4))).isEqualTo(-1)
    }

    @Test
    fun readArray_throwsWithoutReadingPastLimitPlusOne() {
        val delegate = CountingInputStream(ByteArray(4096))
        val limit = 10L
        val bounded = BoundedInputStream(delegate, limit)

        val error = assertThrows(IOException::class.java) { bounded.read(ByteArray(4096)) }

        assertThat(error).hasMessageThat().contains("exceeds maximum size")
        assertThat(delegate.bytesRead).isAtMost(limit + 1L)
    }

    @Test
    fun zeroLimit_allowsEmptyStreamAndRejectsNonEmpty() {
        val emptySingle = BoundedInputStream(ByteArrayInputStream(ByteArray(0)), 0L)
        assertThat(emptySingle.read()).isEqualTo(-1)

        val emptyArray = BoundedInputStream(ByteArrayInputStream(ByteArray(0)), 0L)
        assertThat(emptyArray.read(ByteArray(8))).isEqualTo(-1)

        val nonEmpty = BoundedInputStream(ByteArrayInputStream(byteArrayOf(42)), 0L)
        val error = assertThrows(IOException::class.java) { nonEmpty.read() }
        assertThat(error).hasMessageThat().contains("exceeds maximum size")
    }

    @Test
    fun readArray_validatesBoundsAndHandlesZeroLength() {
        val delegate = CountingInputStream(byteArrayOf(1, 2, 3))
        val bounded = BoundedInputStream(delegate, 2L)
        val buf = ByteArray(4)

        assertThrows(IndexOutOfBoundsException::class.java) { bounded.read(buf, -1, 1) }
        assertThrows(IndexOutOfBoundsException::class.java) { bounded.read(buf, 0, -1) }
        assertThrows(IndexOutOfBoundsException::class.java) { bounded.read(buf, 2, 3) }
        assertThrows(IndexOutOfBoundsException::class.java) { bounded.read(buf, 1, Int.MAX_VALUE) }

        assertThat(bounded.read(buf, 0, 0)).isEqualTo(0)
        assertThat(delegate.bytesRead).isEqualTo(0L)
    }

    @Test
    fun skip_countsTowardLimitAndThrowsWhenExceeded() {
        val bounded = BoundedInputStream(ByteArrayInputStream(byteArrayOf(10, 20, 30, 40)), 3L)

        assertThat(bounded.skip(0L)).isEqualTo(0L)
        assertThat(bounded.skip(-5L)).isEqualTo(0L)
        assertThat(bounded.skip(2L)).isEqualTo(2L)
        assertThat(bounded.read()).isEqualTo(30)

        val delegate = CountingInputStream(ByteArray(100))
        val boundedExceeding = BoundedInputStream(delegate, 5L)
        assertThat(boundedExceeding.skip(3L)).isEqualTo(3L)

        val error = assertThrows(IOException::class.java) { boundedExceeding.skip(50L) }
        assertThat(error).hasMessageThat().contains("exceeds maximum size")
        assertThat(delegate.bytesRead + delegate.bytesSkipped).isAtMost(6L)
    }

    @Test
    fun available_clampedToRemainingBytes() {
        val bounded = BoundedInputStream(ByteArrayInputStream(ByteArray(100)), 5L)

        assertThat(bounded.available()).isEqualTo(5)
        assertThat(bounded.read(ByteArray(3))).isEqualTo(3)
        assertThat(bounded.available()).isEqualTo(2)
        assertThat(bounded.read(ByteArray(2))).isEqualTo(2)
        assertThat(bounded.available()).isEqualTo(0)
    }

    @Test
    fun markAndReset_notSupported() {
        val bounded = BoundedInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 10L)

        assertThat(bounded.markSupported()).isFalse()
        bounded.mark(16)
        assertThrows(IOException::class.java) { bounded.reset() }
    }

    @Test
    fun maxLongLimit_doesNotOverflowWhenExceeded() {
        val delegate =
            object : InputStream() {
                private var reads = 0

                override fun read(): Int = if (reads++ == 0) 42 else -1

                override fun skip(n: Long): Long = n
            }
        val bounded = BoundedInputStream(delegate, Long.MAX_VALUE)

        assertThat(bounded.skip(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE)
        val error = assertThrows(IOException::class.java) { bounded.read() }
        assertThat(error).hasMessageThat().contains("exceeds maximum size")
    }

    private class CountingInputStream(private val data: ByteArray) : InputStream() {
        private var pos = 0
        var bytesRead = 0L
            private set

        var bytesSkipped = 0L
            private set

        override fun read(): Int {
            if (pos >= data.size) return -1
            bytesRead++
            return data[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= data.size) return -1
            val count = minOf(len, data.size - pos)
            System.arraycopy(data, pos, b, off, count)
            pos += count
            bytesRead += count
            return count
        }

        override fun skip(n: Long): Long {
            if (n <= 0L) return 0L
            val count = minOf(n, (data.size - pos).toLong()).toInt()
            pos += count
            bytesSkipped += count
            return count.toLong()
        }
    }
}
