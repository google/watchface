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

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Structural pre-validator for binary Android XML manifests before delegating to `binary-resources`
 * (`ResourceFile`).
 *
 * Validates container framing, sub-chunk bounds and allowlists, string-pool encoding, decoding
 * budgets, style spans, and element/attribute caps so malformed inputs are rejected before eager
 * library chunk decoding.
 */
internal object BinaryXmlValidator {
    private const val MAX_CHUNKS = 65_536
    private const val MAX_ELEMENTS = 16_384
    private const val MAX_ATTRIBUTES = 65_536
    private const val MAX_STRING_COUNT = 65_536
    private const val MAX_STYLE_COUNT = 16_384
    private const val MAX_STYLE_SPANS = 16_384
    private const val MAX_TOTAL_STRING_CHARS = 10 * 1024 * 1024L
    private const val MIN_STRING_CHAR_BUDGET = 65_536L

    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_NAMESPACE_TYPE = 0x0100
    private const val RES_XML_END_NAMESPACE_TYPE = 0x0101
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103
    private const val RES_XML_CDATA_TYPE = 0x0104
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180

    private const val XML_HEADER_SIZE = 8
    private const val XML_NODE_HEADER_SIZE = 16
    private const val XML_START_ELEMENT_MIN_BODY = 20
    private const val XML_ATTR_SIZE = 20
    private const val STRING_POOL_HEADER_SIZE = 28
    private const val STRING_POOL_UTF8_FLAG = 1 shl 8
    private const val STYLE_SPAN_SIZE = 12
    private const val STYLE_SPAN_END = -1
    private const val TYPE_STRING = 0x03

    fun validate(bytes: ByteArray) {
        if (bytes.size < XML_HEADER_SIZE) {
            throw IOException("Binary manifest truncated before XML header")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rootType = buf.getShort(0).toInt() and 0xFFFF
        val rootHeaderSize = buf.getShort(2).toInt() and 0xFFFF
        val rootChunkSize = buf.getInt(4).toLong() and 0xFFFFFFFFL
        if (rootType != RES_XML_TYPE) {
            throw IOException(
                "Binary manifest does not start with XML chunk (type 0x${rootType.toString(16)})"
            )
        }
        if (
            rootHeaderSize != XML_HEADER_SIZE ||
                rootChunkSize != bytes.size.toLong() ||
                rootChunkSize % 4L != 0L
        ) {
            throw IOException(
                "Invalid root XML chunk bounds (header=$rootHeaderSize, size=$rootChunkSize)"
            )
        }

        val charBudget =
            minOf(MAX_TOTAL_STRING_CHARS, maxOf(bytes.size.toLong() * 2L, MIN_STRING_CHAR_BUDGET))
        var pos = XML_HEADER_SIZE.toLong()
        var stringPoolSize: Int? = null
        var resourceMapCount = 0
        var seenXmlNode = false
        var totalChunks = 0
        var totalElements = 0
        var totalAttributes = 0

        while (pos < bytes.size.toLong()) {
            totalChunks++
            if (totalChunks > MAX_CHUNKS) {
                throw IOException("Binary manifest exceeds maximum chunk count")
            }
            if (pos + XML_HEADER_SIZE > bytes.size.toLong()) {
                throw IOException("Truncated sub-chunk header at offset $pos")
            }
            val offset = pos.toInt()
            val subType = buf.getShort(offset).toInt() and 0xFFFF
            val subHeaderSize = buf.getShort(offset + 2).toInt() and 0xFFFF
            val subChunkSize = buf.getInt(offset + 4).toLong() and 0xFFFFFFFFL
            if (subHeaderSize < XML_HEADER_SIZE || subChunkSize < subHeaderSize.toLong()) {
                throw IOException(
                    "Invalid chunk header at offset $offset " +
                        "(header=$subHeaderSize, size=$subChunkSize)"
                )
            }
            if (pos + subChunkSize > bytes.size.toLong()) {
                throw IOException("Chunk at offset $offset extends beyond manifest size")
            }
            if (subChunkSize % 4L != 0L) {
                throw IOException("Unaligned chunk size $subChunkSize at offset $offset")
            }

            when (subType) {
                RES_STRING_POOL_TYPE -> {
                    if (seenXmlNode || stringPoolSize != null) {
                        throw IOException(
                            "Unexpected or duplicate string pool chunk at offset $offset"
                        )
                    }
                    stringPoolSize =
                        validateStringPool(
                            buf,
                            bytes,
                            offset,
                            subHeaderSize,
                            subChunkSize.toInt(),
                            charBudget,
                        )
                }
                RES_XML_RESOURCE_MAP_TYPE -> {
                    if (seenXmlNode || resourceMapCount > 0) {
                        throw IOException(
                            "Unexpected or duplicate resource map chunk at offset $offset"
                        )
                    }
                    resourceMapCount++
                    val payloadSize = subChunkSize - subHeaderSize
                    if (payloadSize % 4L != 0L || payloadSize > MAX_STRING_COUNT * 4L) {
                        throw IOException("Invalid XML resource map chunk size at offset $offset")
                    }
                }
                RES_XML_START_NAMESPACE_TYPE,
                RES_XML_END_NAMESPACE_TYPE -> {
                    val stringCount = requireStringPoolBeforeXmlNode(stringPoolSize)
                    seenXmlNode = true
                    if (
                        subHeaderSize != XML_NODE_HEADER_SIZE || subChunkSize - subHeaderSize < 8L
                    ) {
                        throw IOException("Invalid XML node chunk at offset $offset")
                    }
                    validateOptionalStringIndex(buf.getInt(offset + 12), stringCount, offset)
                    val bodyOffset = offset + subHeaderSize
                    validateOptionalStringIndex(buf.getInt(bodyOffset), stringCount, offset)
                    validateOptionalStringIndex(buf.getInt(bodyOffset + 4), stringCount, offset)
                }
                RES_XML_END_ELEMENT_TYPE -> {
                    val stringCount = requireStringPoolBeforeXmlNode(stringPoolSize)
                    seenXmlNode = true
                    if (
                        subHeaderSize != XML_NODE_HEADER_SIZE || subChunkSize - subHeaderSize < 8L
                    ) {
                        throw IOException("Invalid XML node chunk at offset $offset")
                    }
                    validateOptionalStringIndex(buf.getInt(offset + 12), stringCount, offset)
                    val bodyOffset = offset + subHeaderSize
                    validateOptionalStringIndex(buf.getInt(bodyOffset), stringCount, offset)
                    validateRequiredStringIndex(buf.getInt(bodyOffset + 4), stringCount, offset)
                }
                RES_XML_CDATA_TYPE -> {
                    val stringCount = requireStringPoolBeforeXmlNode(stringPoolSize)
                    seenXmlNode = true
                    if (
                        subHeaderSize != XML_NODE_HEADER_SIZE || subChunkSize - subHeaderSize < 12L
                    ) {
                        throw IOException("Invalid XML CDATA chunk at offset $offset")
                    }
                    validateOptionalStringIndex(buf.getInt(offset + 12), stringCount, offset)
                    val bodyOffset = offset + subHeaderSize
                    validateOptionalStringIndex(buf.getInt(bodyOffset), stringCount, offset)
                    val dataType = buf.get(bodyOffset + 7).toInt() and 0xFF
                    if (dataType == TYPE_STRING) {
                        validateRequiredStringIndex(buf.getInt(bodyOffset + 8), stringCount, offset)
                    }
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    val stringCount = requireStringPoolBeforeXmlNode(stringPoolSize)
                    seenXmlNode = true
                    if (
                        subHeaderSize != XML_NODE_HEADER_SIZE ||
                            subChunkSize - subHeaderSize < XML_START_ELEMENT_MIN_BODY
                    ) {
                        throw IOException("Invalid XML start element chunk at offset $offset")
                    }
                    val bodyOffset = offset + subHeaderSize
                    val attrStart = buf.getShort(bodyOffset + 8).toInt() and 0xFFFF
                    val attrSize = buf.getShort(bodyOffset + 10).toInt() and 0xFFFF
                    val attrCount = buf.getShort(bodyOffset + 12).toInt() and 0xFFFF
                    if (
                        attrStart < XML_START_ELEMENT_MIN_BODY ||
                            attrSize != XML_ATTR_SIZE ||
                            attrStart.toLong() + attrCount.toLong() * XML_ATTR_SIZE >
                                subChunkSize - subHeaderSize
                    ) {
                        throw IOException("Invalid attribute table bounds at offset $offset")
                    }
                    validateOptionalStringIndex(buf.getInt(offset + 12), stringCount, offset)
                    validateOptionalStringIndex(buf.getInt(bodyOffset), stringCount, offset)
                    validateRequiredStringIndex(buf.getInt(bodyOffset + 4), stringCount, offset)
                    for (i in 0 until attrCount) {
                        val attrOffset = bodyOffset + attrStart + i * XML_ATTR_SIZE
                        validateOptionalStringIndex(buf.getInt(attrOffset), stringCount, offset)
                        validateRequiredStringIndex(buf.getInt(attrOffset + 4), stringCount, offset)
                        validateOptionalStringIndex(buf.getInt(attrOffset + 8), stringCount, offset)
                        val dataType = buf.get(attrOffset + 15).toInt() and 0xFF
                        if (dataType == TYPE_STRING) {
                            validateRequiredStringIndex(
                                buf.getInt(attrOffset + 16),
                                stringCount,
                                offset,
                            )
                        }
                    }
                    totalElements++
                    totalAttributes += attrCount
                    if (totalElements > MAX_ELEMENTS || totalAttributes > MAX_ATTRIBUTES) {
                        throw IOException(
                            "Binary manifest exceeds maximum element or attribute count"
                        )
                    }
                }
                else ->
                    throw IOException(
                        "Unsupported binary XML chunk type 0x${subType.toString(16)} at $offset"
                    )
            }
            pos += subChunkSize
        }

        if (stringPoolSize == null) {
            throw IOException("Binary manifest does not contain a string pool chunk")
        }
    }

    private fun requireStringPoolBeforeXmlNode(stringPoolSize: Int?): Int =
        stringPoolSize
            ?: throw IOException("Binary manifest does not contain a string pool chunk before XML nodes")

    private fun validateOptionalStringIndex(stringRef: Int, stringCount: Int, offset: Int) {
        if (stringRef != -1 && stringRef !in 0 until stringCount) {
            throw IOException(
                "String pool index $stringRef out of bounds (count=$stringCount) at offset $offset"
            )
        }
    }

    private fun validateRequiredStringIndex(stringRef: Int, stringCount: Int, offset: Int) {
        if (stringRef !in 0 until stringCount) {
            throw IOException(
                "String pool index $stringRef out of bounds (count=$stringCount) at offset $offset"
            )
        }
    }

    private fun validateStringPool(
        buf: ByteBuffer,
        bytes: ByteArray,
        chunkOffset: Int,
        headerSize: Int,
        chunkSize: Int,
        charBudget: Long,
    ): Int {
        if (headerSize != STRING_POOL_HEADER_SIZE || chunkSize < STRING_POOL_HEADER_SIZE) {
            throw IOException("Invalid string pool header size")
        }
        val stringCount = buf.getInt(chunkOffset + 8).toLong() and 0xFFFFFFFFL
        val styleCount = buf.getInt(chunkOffset + 12).toLong() and 0xFFFFFFFFL
        val flags = buf.getInt(chunkOffset + 16).toLong() and 0xFFFFFFFFL
        val stringsStart = buf.getInt(chunkOffset + 20).toLong() and 0xFFFFFFFFL
        val stylesStart = buf.getInt(chunkOffset + 24).toLong() and 0xFFFFFFFFL
        val isUtf8 = (flags and STRING_POOL_UTF8_FLAG.toLong()) != 0L

        if (
            stringCount > MAX_STRING_COUNT ||
                styleCount > MAX_STYLE_COUNT ||
                styleCount > stringCount
        ) {
            throw IOException("String pool count exceeds maximum limits")
        }
        val offsetTablesEnd = STRING_POOL_HEADER_SIZE.toLong() + 4L * (stringCount + styleCount)
        if (offsetTablesEnd > chunkSize.toLong()) {
            throw IOException("String pool offset table exceeds chunk bounds")
        }
        if (stringCount > 0L && (stringsStart < offsetTablesEnd || stringsStart >= chunkSize)) {
            throw IOException("Invalid stringsStart offset in string pool")
        }
        if (stringCount > 0L && !isUtf8 && stringsStart % 2L != 0L) {
            throw IOException("Unaligned UTF-16 stringsStart offset in string pool")
        }
        if (styleCount > 0L && (stylesStart < stringsStart || stylesStart >= chunkSize)) {
            throw IOException("Invalid stylesStart offset in string pool")
        }
        if (styleCount > 0L && stylesStart % 4L != 0L) {
            throw IOException("Unaligned stylesStart offset in string pool")
        }

        val stringDataEnd = if (styleCount > 0L) stylesStart.toInt() else chunkSize
        validateStringEntries(
            buf = buf,
            bytes = bytes,
            chunkOffset = chunkOffset,
            stringCount = stringCount.toInt(),
            isUtf8 = isUtf8,
            stringsStart = stringsStart,
            stringDataEnd = stringDataEnd,
            charBudget = charBudget,
        )
        if (styleCount > 0L) {
            validateStyleSpans(
                buf = buf,
                chunkOffset = chunkOffset,
                chunkSize = chunkSize,
                stringCount = stringCount.toInt(),
                styleCount = styleCount.toInt(),
                stylesStart = stylesStart,
            )
        }
        return stringCount.toInt()
    }

    private fun validateStringEntries(
        buf: ByteBuffer,
        bytes: ByteArray,
        chunkOffset: Int,
        stringCount: Int,
        isUtf8: Boolean,
        stringsStart: Long,
        stringDataEnd: Int,
        charBudget: Long,
    ) {
        val stringDataStart = chunkOffset + stringsStart.toInt()
        val stringLimit = chunkOffset + stringDataEnd
        val maxRelOffset = stringDataEnd - stringsStart
        var totalDecodedChars = 0L

        for (i in 0 until stringCount) {
            val relOffset =
                buf.getInt(chunkOffset + STRING_POOL_HEADER_SIZE + 4 * i).toLong() and 0xFFFFFFFFL
            if (relOffset >= maxRelOffset) {
                throw IOException("String offset out of bounds at index $i")
            }
            if (!isUtf8 && relOffset % 2L != 0L) {
                throw IOException("Unaligned UTF-16 string offset at index $i")
            }
            val entryOffset = stringDataStart + relOffset.toInt()
            totalDecodedChars +=
                if (isUtf8) {
                    validateUtf8String(bytes, entryOffset, stringLimit, i)
                } else {
                    validateUtf16String(buf, entryOffset, stringLimit, i)
                }
            if (totalDecodedChars > charBudget) {
                throw IOException("String pool decoded character budget exceeded")
            }
        }
    }

    private fun validateUtf8String(
        bytes: ByteArray,
        entryOffset: Int,
        stringLimit: Int,
        index: Int,
    ): Long {
        val charLen = readUtf8VarLen(bytes, entryOffset, stringLimit)
        val byteLenOffset = entryOffset + if (charLen >= 0x80) 2 else 1
        val byteLen = readUtf8VarLen(bytes, byteLenOffset, stringLimit)
        val dataStart = byteLenOffset + if (byteLen >= 0x80) 2 else 1
        if (
            charLen > byteLen ||
                dataStart.toLong() + byteLen.toLong() + 1L > stringLimit.toLong() ||
                bytes[dataStart + byteLen] != 0.toByte()
        ) {
            throw IOException("Invalid UTF-8 string entry at index $index")
        }

        var cursor = dataStart
        val end = dataStart + byteLen
        var utf16Units = 0
        while (cursor < end) {
            val b0 = bytes[cursor++].toInt() and 0xFF
            when {
                b0 < 0x80 -> {
                    if (b0 == 0) {
                        throw IOException("Embedded NUL byte in UTF-8 string at index $index")
                    }
                    utf16Units++
                }
                b0 in 0xC2..0xDF -> {
                    if (cursor >= end) {
                        throw IOException("Truncated UTF-8 byte sequence at index $index")
                    }
                    val b1 = bytes[cursor++].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80) {
                        throw IOException("Invalid UTF-8 byte sequence at index $index")
                    }
                    utf16Units++
                }
                b0 in 0xE0..0xEF -> {
                    if (cursor + 1 >= end) {
                        throw IOException("Truncated UTF-8 byte sequence at index $index")
                    }
                    val b1 = bytes[cursor++].toInt() and 0xFF
                    val b2 = bytes[cursor++].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80) {
                        throw IOException("Invalid UTF-8 byte sequence at index $index")
                    }
                    val cp = ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
                    if (cp < 0x800 || cp in 0xDC00..0xDFFF) {
                        throw IOException("Invalid UTF-8 code point at index $index")
                    }
                    if (cp in 0xD800..0xDBFF) {
                        // Android StringPool encodes non-BMP characters as Modified UTF-8
                        // surrogate pairs (two consecutive 3-byte CESU-8 surrogates).
                        if (cursor + 3 > end) {
                            throw IOException("Invalid UTF-8 code point at index $index")
                        }
                        val lowB0 = bytes[cursor++].toInt() and 0xFF
                        val lowB1 = bytes[cursor++].toInt() and 0xFF
                        val lowB2 = bytes[cursor++].toInt() and 0xFF
                        if (
                            lowB0 != 0xED ||
                                (lowB1 and 0xC0) != 0x80 ||
                                (lowB2 and 0xC0) != 0x80
                        ) {
                            throw IOException("Invalid UTF-8 code point at index $index")
                        }
                        val lowCp =
                            ((lowB0 and 0x0F) shl 12) or
                                ((lowB1 and 0x3F) shl 6) or
                                (lowB2 and 0x3F)
                        if (lowCp !in 0xDC00..0xDFFF) {
                            throw IOException("Invalid UTF-8 code point at index $index")
                        }
                        utf16Units += 2
                    } else {
                        utf16Units++
                    }
                }
                b0 in 0xF0..0xF4 -> {
                    if (cursor + 2 >= end) {
                        throw IOException("Truncated UTF-8 byte sequence at index $index")
                    }
                    val b1 = bytes[cursor++].toInt() and 0xFF
                    val b2 = bytes[cursor++].toInt() and 0xFF
                    val b3 = bytes[cursor++].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) {
                        throw IOException("Invalid UTF-8 byte sequence at index $index")
                    }
                    val cp =
                        ((b0 and 0x07) shl 18) or
                            ((b1 and 0x3F) shl 12) or
                            ((b2 and 0x3F) shl 6) or
                            (b3 and 0x3F)
                    if (cp < 0x10000 || cp > 0x10FFFF) {
                        throw IOException("Invalid UTF-8 code point at index $index")
                    }
                    utf16Units += 2
                }
                else -> throw IOException("Invalid UTF-8 lead byte at index $index")
            }
        }
        if (utf16Units != charLen) {
            throw IOException("UTF-8 character count mismatch at index $index")
        }
        return maxOf(charLen.toLong(), byteLen.toLong())
    }

    private fun validateUtf16String(
        buf: ByteBuffer,
        entryOffset: Int,
        stringLimit: Int,
        index: Int,
    ): Long {
        val charLen = readUtf16VarLen(buf, entryOffset, stringLimit)
        val dataStart = entryOffset + if (charLen >= 0x8000) 4 else 2
        val byteLenLong = charLen.toLong() * 2L
        if (dataStart.toLong() + byteLenLong + 2L > stringLimit.toLong()) {
            throw IOException("Invalid UTF-16 string bounds at index $index")
        }
        if (buf.getShort(dataStart + charLen * 2) != 0.toShort()) {
            throw IOException("Unterminated UTF-16 string at index $index")
        }
        for (j in 0 until charLen) {
            if (buf.getShort(dataStart + j * 2) == 0.toShort()) {
                throw IOException("Embedded NUL code unit in UTF-16 string at index $index")
            }
        }
        return charLen.toLong()
    }

    private fun validateStyleSpans(
        buf: ByteBuffer,
        chunkOffset: Int,
        chunkSize: Int,
        stringCount: Int,
        styleCount: Int,
        stylesStart: Long,
    ) {
        val styleBase = chunkOffset + stylesStart.toInt()
        val chunkEnd = chunkOffset + chunkSize
        val styleMaxRel = chunkSize.toLong() - stylesStart
        var totalSpans = 0
        for (i in 0 until styleCount) {
            val relOffset =
                buf.getInt(chunkOffset + STRING_POOL_HEADER_SIZE + 4 * stringCount + 4 * i)
                    .toLong() and 0xFFFFFFFFL
            if (relOffset >= styleMaxRel) {
                throw IOException("Style offset out of bounds at index $i")
            }
            if (relOffset % 4L != 0L) {
                throw IOException("Unaligned string style offset at index $i")
            }
            var sp = styleBase + relOffset.toInt()
            while (true) {
                if (sp.toLong() + 4L > chunkEnd.toLong()) {
                    throw IOException("Unterminated string style at index $i")
                }
                val nameIndex = buf.getInt(sp)
                if (nameIndex == STYLE_SPAN_END) break
                if (
                    sp.toLong() + STYLE_SPAN_SIZE > chunkEnd.toLong() ||
                        nameIndex !in 0 until stringCount
                ) {
                    throw IOException("Invalid string style span at index $i")
                }
                totalSpans++
                if (totalSpans > MAX_STYLE_SPANS) {
                    throw IOException("String pool exceeds maximum style span count")
                }
                sp += STYLE_SPAN_SIZE
            }
        }
    }

    private fun readUtf8VarLen(bytes: ByteArray, offset: Int, limit: Int): Int {
        if (offset >= limit) throw IOException("Truncated UTF-8 string length")
        val first = bytes[offset].toInt() and 0xFF
        if ((first and 0x80) == 0) return first
        if (offset + 1 >= limit) throw IOException("Truncated 2-byte UTF-8 string length")
        val second = bytes[offset + 1].toInt() and 0xFF
        val length = ((first and 0x7F) shl 8) or second
        if (length < 0x80) throw IOException("Non-canonical 2-byte UTF-8 string length")
        return length
    }

    private fun readUtf16VarLen(buf: ByteBuffer, offset: Int, limit: Int): Int {
        if (offset + 2 > limit) throw IOException("Truncated UTF-16 string length")
        val first = buf.getShort(offset).toInt() and 0xFFFF
        if ((first and 0x8000) == 0) return first
        if (offset + 4 > limit) throw IOException("Truncated 4-byte UTF-16 string length")
        val second = buf.getShort(offset + 2).toInt() and 0xFFFF
        val length = ((first and 0x7FFF) shl 16) or second
        if (length < 0x8000) throw IOException("Non-canonical 4-byte UTF-16 string length")
        return length
    }
}
