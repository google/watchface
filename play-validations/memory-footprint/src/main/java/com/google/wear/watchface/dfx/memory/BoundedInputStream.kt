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

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * [FilterInputStream] decorator that caps the total number of bytes read or skipped from the
 * underlying stream, throwing an [IOException] if more than [maxBytes] bytes are consumed.
 */
internal class BoundedInputStream(inputStream: InputStream, private val maxBytes: Long) :
    FilterInputStream(inputStream) {
    private var bytesRead: Long = 0L
    private var limitExceeded: Boolean = false

    init {
        require(maxBytes >= 0L) { "maxBytes must be non-negative: $maxBytes" }
    }

    override fun read(): Int {
        if (limitExceeded) {
            throw limitExceededException()
        }
        val value = super.read()
        if (value != -1) {
            recordRead(1L)
        }
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) {
            throw IndexOutOfBoundsException()
        }
        if (len == 0) {
            return 0
        }
        val maxToRead = minOf(len.toLong(), remainingPlusOne()).toInt()
        val count = super.read(b, off, maxToRead)
        if (count > 0) {
            recordRead(count.toLong())
        }
        return count
    }

    override fun skip(n: Long): Long {
        if (n <= 0L) {
            return 0L
        }
        val maxToSkip = minOf(n, remainingPlusOne())
        val skipped = super.skip(maxToSkip)
        if (skipped > 0L) {
            recordRead(skipped)
        }
        return skipped
    }

    override fun available(): Int =
        if (limitExceeded) 0
        else minOf(super.available().toLong(), maxOf(0L, maxBytes - bytesRead)).toInt()

    override fun markSupported(): Boolean = false

    override fun mark(readlimit: Int) {}

    override fun reset() {
        throw IOException("mark/reset not supported")
    }

    private fun remainingPlusOne(): Long {
        if (limitExceeded) {
            throw limitExceededException()
        }
        val remaining = maxBytes - bytesRead
        return if (remaining == Long.MAX_VALUE) Long.MAX_VALUE else remaining + 1L
    }

    private fun recordRead(count: Long) {
        if (count > maxBytes - bytesRead) {
            limitExceeded = true
            bytesRead = maxBytes
            throw limitExceededException()
        }
        bytesRead += count
    }

    private fun limitExceededException(): IOException =
        IOException("Input stream exceeds maximum size of $maxBytes bytes")
}
