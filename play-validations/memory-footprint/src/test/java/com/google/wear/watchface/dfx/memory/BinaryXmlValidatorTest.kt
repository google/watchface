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
import com.google.devrel.gmscore.tools.apk.arsc.Chunk
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class BinaryXmlValidatorTest {
    private companion object {
        const val STRING_POOL_UTF8_FLAG = 1 shl 8
        const val UNSUPPORTED_CHUNK_TYPE = 0x0204
    }

    @Test
    fun validate_acceptsValidCompiledManifest() {
        BinaryXmlValidator.validate(Aapt2ManifestCompiler.minimalManifestBytes())
    }

    @Test
    fun validate_rejectsEmptyBytes() {
        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(ByteArray(0)) }

        assertThat(error).hasMessageThat().contains("truncated before XML header")
    }

    @Test
    fun validate_rejectsZeroRootChunkSize() {
        val zeroRoot =
            BinaryXmlMutator.buildChunk(type = Chunk.Type.XML.code().toInt(), totalSize = 0)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(zeroRoot) }

        assertThat(error).hasMessageThat().contains("Invalid root XML chunk bounds")
    }

    @Test
    fun validate_rejectsZeroNestedChunkSize() {
        val chunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val endIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_END_ELEMENT) }
        val zeroEndChunk = chunks[endIdx].bytes.copyOf()
        ByteBuffer.wrap(zeroEndChunk).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 0)
        chunks[endIdx] = chunks[endIdx].withBytes(zeroEndChunk)
        val nestedZero = BinaryXmlMutator.assembleXml(chunks)

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(nestedZero) }

        assertThat(error).hasMessageThat().contains("Invalid chunk header")
    }

    @Test
    fun validate_rejectsHeaderSizeZeroRecursiveXmlChunk() {
        val recursiveXml =
            BinaryXmlMutator.buildChunk(
                type = Chunk.Type.XML.code().toInt(),
                headerSize = 0,
                totalSize = 8,
            )

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(recursiveXml) }

        assertThat(error).hasMessageThat().contains("Invalid root XML chunk bounds")
    }

    @Test
    fun validate_rejectsOversizedChunkExtendingBeyondManifestSize() {
        val crafted =
            insertSubChunkBeforeEndElement(type = UNSUPPORTED_CHUNK_TYPE, totalSize = 0x7FFFFFFF)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("extends beyond manifest size")
    }

    @Test
    fun validate_rejectsUnsupportedChunkType() {
        val crafted = insertSubChunkBeforeEndElement(type = UNSUPPORTED_CHUNK_TYPE, totalSize = 8)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Unsupported binary XML chunk type")
    }

    @Test
    fun validate_rejectsStringPoolAliasingAmplificationBomb() {
        val repeatedChars = 20_000
        val stringCount = 4_000
        val utf16Bytes = "A".repeat(repeatedChars).toByteArray(StandardCharsets.UTF_16LE)
        val entryBuf =
            ByteBuffer.allocate(2 + utf16Bytes.size + 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(repeatedChars.toShort())
                put(utf16Bytes)
                putShort(0)
            }
        val bomb =
            replaceStringPool(flags = 0, payload = entryBuf.array(), stringCount = stringCount)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(bomb) }

        assertThat(error).hasMessageThat().contains("character budget exceeded")
    }

    @Test
    fun validate_rejectsStartElementAttributeTableOutOfBounds() {
        val mutated = patchManifestElementShort(bodyOffset = 12, value = 100.toShort())

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(mutated) }

        assertThat(error).hasMessageThat().contains("Invalid attribute table bounds")
    }

    @Test
    fun validate_rejectsStartElementAttributeTableOverlappingHeader() {
        val overlappingHeader = patchManifestElementShort(bodyOffset = 8, value = 8.toShort())

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(overlappingHeader) }

        assertThat(error).hasMessageThat().contains("Invalid attribute table bounds")
    }

    @Test
    fun validate_rejectsUtf8CharacterCountMismatch() {
        // charLen=6 vs 3 actual 2-byte UTF-8 chars (byteLen=6) would make UtfUtil overread past
        // entry
        val overreadBytes =
            byteArrayOf(
                0xC3.toByte(),
                0xA9.toByte(),
                0xC3.toByte(),
                0xA9.toByte(),
                0xC3.toByte(),
                0xA9.toByte(),
            )
        val crafted = wrapUtf8StringPool(declaredCharLen = 6, contentBytes = overreadBytes)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("character count mismatch")
    }

    @Test
    fun validate_rejectsModifiedUtf8OverlongNul() {
        // Modified UTF-8 overlong NUL (0xC0 0x80)
        val modifiedNul = byteArrayOf(0x61, 0xC0.toByte(), 0x80.toByte(), 0x62)
        val crafted = wrapUtf8StringPool(declaredCharLen = 3, contentBytes = modifiedNul)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Invalid UTF-8 lead byte")
    }

    @Test
    fun validate_rejectsUtf8SurrogateCodePoint() {
        // UTF-8 encoded surrogate U+D800 (0xED 0xA0 0x80)
        val surrogate = byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte())
        val crafted = wrapUtf8StringPool(declaredCharLen = 1, contentBytes = surrogate)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Invalid UTF-8 code point")
    }

    @Test
    fun validate_acceptsValidMultiByteUtf8AndUtf16StringLengths() {
        val charCount = 200
        val utf8Payload =
            ByteBuffer.allocate(2 + 2 + charCount + 1).apply {
                put((0x80 or (charCount ushr 8)).toByte())
                put((charCount and 0xFF).toByte())
                put((0x80 or (charCount ushr 8)).toByte())
                put((charCount and 0xFF).toByte())
                repeat(charCount) { put('a'.code.toByte()) }
                put(0)
            }
        BinaryXmlValidator.validate(
            buildSingleStringPoolXml(flags = STRING_POOL_UTF8_FLAG, payload = utf8Payload.array())
        )

        val utf16CharCount = 32_768
        val utf16Payload =
            ByteBuffer.allocate(4 + utf16CharCount * 2 + 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort((0x8000 or (utf16CharCount ushr 16)).toShort())
                putShort((utf16CharCount and 0xFFFF).toShort())
                repeat(utf16CharCount) { putShort('a'.code.toShort()) }
                putShort(0)
            }
        BinaryXmlValidator.validate(
            buildSingleStringPoolXml(flags = 0, payload = utf16Payload.array())
        )
    }

    @Test
    fun validate_rejectsNonCanonicalUtf8StringLength() {
        val utf8NonCanonical = byteArrayOf(0x80.toByte(), 0x03, 0x03, 0x61, 0x62, 0x63, 0x00)
        val crafted = replaceStringPool(flags = STRING_POOL_UTF8_FLAG, payload = utf8NonCanonical)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Non-canonical 2-byte UTF-8 string length")
    }

    @Test
    fun validate_rejectsNonCanonicalUtf16StringLength() {
        val utf16Buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        utf16Buf.putShort(0x8000.toShort())
        utf16Buf.putShort(0x0003.toShort())
        utf16Buf.putShort('a'.code.toShort())
        utf16Buf.putShort('b'.code.toShort())
        utf16Buf.putShort('c'.code.toShort())
        utf16Buf.putShort(0.toShort())
        val crafted = replaceStringPool(flags = 0, payload = utf16Buf.array())

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Non-canonical 4-byte UTF-16 string length")
    }

    @Test
    fun validate_rejectsLeadingNonXmlChunk() {
        val minimalBytes = Aapt2ManifestCompiler.minimalManifestBytes()
        val decoy =
            BinaryXmlMutator.buildChunk(
                type = Chunk.Type.NULL.code().toInt(),
                payload = ByteArray(minimalBytes.size - 8),
            )
        val leadingDecoy = decoy + minimalBytes

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(leadingDecoy) }

        assertThat(error).hasMessageThat().contains("does not start with XML chunk")
    }

    @Test
    fun validate_rejectsTrailingBytesAfterRootXmlChunk() {
        val trailingBytes = Aapt2ManifestCompiler.minimalManifestBytes() + ByteArray(16)

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(trailingBytes) }

        assertThat(error).hasMessageThat().contains("Invalid root XML chunk bounds")
    }

    @Test
    fun validate_rejectsDuplicateStringPoolBeforeXmlNodes() {
        val chunks = BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val spIdx = chunks.indexOfFirst { it.isType(Chunk.Type.STRING_POOL) }
        val spChunk = chunks[spIdx]
        val duplicateBeforeNodes =
            BinaryXmlMutator.assembleXml(
                chunks.subList(0, spIdx + 1) +
                    listOf(spChunk) +
                    chunks.subList(spIdx + 1, chunks.size)
            )

        val error =
            assertThrows(IOException::class.java) {
                BinaryXmlValidator.validate(duplicateBeforeNodes)
            }

        assertThat(error).hasMessageThat().contains("duplicate string pool chunk")
    }

    @Test
    fun validate_rejectsXmlNodeBeforeStringPool() {
        val chunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val spIdx = chunks.indexOfFirst { it.isType(Chunk.Type.STRING_POOL) }
        val spChunk = chunks.removeAt(spIdx)
        val firstNodeIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_START_ELEMENT) }
        chunks.add(firstNodeIdx + 1, spChunk)
        val nodeBeforePool = BinaryXmlMutator.assembleXml(chunks)

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(nodeBeforePool) }

        assertThat(error).hasMessageThat().contains("string pool chunk before XML nodes")
    }

    @Test
    fun validate_rejectsStringPoolAfterXmlNodes() {
        val chunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val spIdx = chunks.indexOfFirst { it.isType(Chunk.Type.STRING_POOL) }
        val spChunk = chunks[spIdx]
        val firstNodeIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_START_ELEMENT) }
        chunks.add(firstNodeIdx + 1, spChunk)
        val afterNodes = BinaryXmlMutator.assembleXml(chunks)

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(afterNodes) }

        assertThat(error).hasMessageThat().contains("Unexpected or duplicate string pool chunk")
    }

    @Test
    fun validate_acceptsModifiedUtf8SurrogatePairInStringPool() {
        // U+1F600 as CESU-8 / Modified UTF-8 surrogate pair: U+D83D (ED A0 BD) + U+DE00 (ED B8 80)
        val mutf8Pair =
            byteArrayOf(
                0xED.toByte(),
                0xA0.toByte(),
                0xBD.toByte(),
                0xED.toByte(),
                0xB8.toByte(),
                0x80.toByte(),
            )
        val xml = buildSingleStringPoolXml(flags = STRING_POOL_UTF8_FLAG, payload = utf8Entry(2, mutf8Pair))

        BinaryXmlValidator.validate(xml)
    }

    @Test
    fun validate_acceptsFourByteUtf8CodePointInStringPool() {
        // U+1F600 as standard 4-byte UTF-8: F0 9F 98 80
        val utf8FourByte = byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x98.toByte(), 0x80.toByte())
        val xml =
            buildSingleStringPoolXml(flags = STRING_POOL_UTF8_FLAG, payload = utf8Entry(2, utf8FourByte))

        BinaryXmlValidator.validate(xml)
    }

    @Test
    fun validate_rejectsUnpairedHighSurrogateFollowedByBmpCharacter() {
        val highThenEuro =
            byteArrayOf(
                0xED.toByte(),
                0xA0.toByte(),
                0x80.toByte(),
                0xE2.toByte(),
                0x82.toByte(),
                0xAC.toByte(),
            )
        val crafted = wrapUtf8StringPool(declaredCharLen = 2, contentBytes = highThenEuro)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Invalid UTF-8 code point")
    }

    @Test
    fun validate_rejectsUnpairedLowSurrogate() {
        val lowSurrogate = byteArrayOf(0xED.toByte(), 0xB0.toByte(), 0x80.toByte())
        val crafted = wrapUtf8StringPool(declaredCharLen = 1, contentBytes = lowSurrogate)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Invalid UTF-8 code point")
    }

    @Test
    fun validate_rejectsEmbeddedNulInUtf8String() {
        val embeddedNul = byteArrayOf(0x61, 0x00, 0x62)
        val crafted = wrapUtf8StringPool(declaredCharLen = 3, contentBytes = embeddedNul)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Embedded NUL byte in UTF-8 string")
    }

    @Test
    fun validate_rejectsEmbeddedNulAndUnterminatedUtf16String() {
        val embeddedNulBuf = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
        embeddedNulBuf.putShort(3.toShort())
        embeddedNulBuf.putShort('a'.code.toShort())
        embeddedNulBuf.putShort(0.toShort())
        embeddedNulBuf.putShort('b'.code.toShort())
        embeddedNulBuf.putShort(0.toShort())
        val embeddedNulError =
            assertThrows(IOException::class.java) {
                BinaryXmlValidator.validate(
                    replaceStringPool(flags = 0, payload = embeddedNulBuf.array())
                )
            }
        assertThat(embeddedNulError)
            .hasMessageThat()
            .contains("Embedded NUL code unit in UTF-16 string")

        val unterminatedBuf = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
        unterminatedBuf.putShort(1.toShort())
        unterminatedBuf.putShort('a'.code.toShort())
        unterminatedBuf.putShort(1.toShort())
        val unterminatedError =
            assertThrows(IOException::class.java) {
                BinaryXmlValidator.validate(
                    replaceStringPool(flags = 0, payload = unterminatedBuf.array())
                )
            }
        assertThat(unterminatedError).hasMessageThat().contains("Unterminated UTF-16 string")
    }

    @Test
    fun validate_validatesStringPoolStyleSpans() {
        val validStyledXml = buildStyledStringPoolXml(spanNameIndex = 0)
        BinaryXmlValidator.validate(validStyledXml)

        val invalidStyledXml = buildStyledStringPoolXml(spanNameIndex = 99)
        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(invalidStyledXml) }
        assertThat(error).hasMessageThat().contains("Invalid string style span")
    }

    @Test
    fun validate_rejectsUnalignedUtf16StringsStart() {
        val crafted =
            buildSingleStringPoolXml(
                flags = 0,
                payload = utf16Entry("a"),
                stringsStartDelta = 1,
            )

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Unaligned UTF-16 stringsStart offset")
    }

    @Test
    fun validate_rejectsUnalignedUtf16StringOffset() {
        val crafted =
            buildSingleStringPoolXml(
                flags = 0,
                payload = utf16Entry("a"),
                stringRelOffset = 1,
            )

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Unaligned UTF-16 string offset")
    }

    @Test
    fun validate_acceptsOddUtf8StringOffset() {
        val crafted =
            buildSingleStringPoolXml(
                flags = STRING_POOL_UTF8_FLAG,
                payload = utf8Entry(declaredCharLen = 1, contentBytes = byteArrayOf('a'.code.toByte())),
                stringRelOffset = 1,
            )

        BinaryXmlValidator.validate(crafted)
    }

    @Test
    fun validate_rejectsUnalignedStylesStart() {
        val crafted = buildStyledStringPoolXml(spanNameIndex = 0, stylesStartDelta = 2)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Unaligned stylesStart offset")
    }

    @Test
    fun validate_rejectsUnalignedStyleOffset() {
        val crafted = buildStyledStringPoolXml(spanNameIndex = 0, styleRelOffset = 2)

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(crafted) }

        assertThat(error).hasMessageThat().contains("Unaligned string style offset")
    }

    @Test
    fun validate_rejectsMissingStringPoolChunk() {
        val noSubChunks =
            BinaryXmlMutator.buildChunk(type = Chunk.Type.XML.code().toInt(), totalSize = 8)

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(noSubChunks) }

        assertThat(error).hasMessageThat().contains("does not contain a string pool chunk")
    }

    @Test
    fun validate_rejectsExcessiveTotalChunkCount() {
        val chunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val startNsIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_START_NAMESPACE) }
        val startNs = chunks[startNsIdx]
        val endNsIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_END_NAMESPACE) }
        val endNs = chunks[endNsIdx]
        repeat(33_000) {
            chunks.add(startNsIdx, startNs)
            chunks.add(endNsIdx + 2, endNs)
        }
        val manyChunksXml = BinaryXmlMutator.assembleXml(chunks)

        val error =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(manyChunksXml) }

        assertThat(error).hasMessageThat().contains("exceeds maximum chunk count")
    }

    @Test
    fun validate_rejectsUnalignedSubChunkSize() {
        val baseChunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val spChunk = baseChunks.first { it.isType(Chunk.Type.STRING_POOL) }
        // Two 26-byte chunks sum to 52 (4-byte aligned root) so the first hits sub-chunk alignment.
        val unalignedBytesA =
            BinaryXmlMutator.buildChunk(
                type = Chunk.Type.XML_START_NAMESPACE.code().toInt(),
                headerSize = 16,
                payload = ByteArray(18),
                totalSize = 26,
            )
        val unalignedBytesB =
            BinaryXmlMutator.buildChunk(
                type = Chunk.Type.XML_END_NAMESPACE.code().toInt(),
                headerSize = 16,
                payload = ByteArray(18),
                totalSize = 26,
            )
        val rootOnly =
            BinaryXmlMutator.assembleXml(
                listOf(
                    spChunk,
                    BinaryXmlMutator.RawChunk(
                        0,
                        Chunk.Type.XML_START_NAMESPACE.code().toInt(),
                        unalignedBytesA,
                    ),
                    BinaryXmlMutator.RawChunk(
                        0,
                        Chunk.Type.XML_END_NAMESPACE.code().toInt(),
                        unalignedBytesB,
                    ),
                )
            )

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(rootOnly) }

        assertThat(error).hasMessageThat().contains("Unaligned chunk size")
    }

    @Test
    fun validate_rejectsOutOfBoundsStringIndexInXmlNode() {
        val mutated =
            BinaryXmlMutator.patchElementChunk(
                Aapt2ManifestCompiler.minimalManifestBytes(),
                "manifest",
            ) { chunkBytes ->
                val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val headerSize = buf.getShort(2).toInt() and 0xFFFF
                buf.putInt(headerSize + 4, 9_999)
                chunkBytes
            }

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(mutated) }

        assertThat(error).hasMessageThat().contains("String pool index 9999 out of bounds")
    }

    @Test
    fun validate_validatesResourceMapChunkConstraints() {
        val baseChunks = BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val spIdx = baseChunks.indexOfFirst { it.isType(Chunk.Type.STRING_POOL) }
        val validResMap =
            BinaryXmlMutator.RawChunk(
                offset = 0,
                type = Chunk.Type.XML_RESOURCE_MAP.code().toInt(),
                bytes =
                    BinaryXmlMutator.buildChunk(
                        type = Chunk.Type.XML_RESOURCE_MAP.code().toInt(),
                        headerSize = 8,
                        payload = ByteArray(4),
                    ),
            )

        val duplicateMap =
            BinaryXmlMutator.assembleXml(
                baseChunks.subList(0, spIdx + 1) +
                    listOf(validResMap, validResMap) +
                    baseChunks.subList(spIdx + 1, baseChunks.size).filterNot {
                        it.isType(Chunk.Type.XML_RESOURCE_MAP)
                    }
            )
        val dupError =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(duplicateMap) }
        assertThat(dupError)
            .hasMessageThat()
            .contains("Unexpected or duplicate resource map chunk")

        val noMapChunks =
            baseChunks.filterNot { it.isType(Chunk.Type.XML_RESOURCE_MAP) }.toMutableList()
        val startElIdx = noMapChunks.indexOfFirst { it.isType(Chunk.Type.XML_START_ELEMENT) }
        noMapChunks.add(startElIdx + 1, validResMap)
        val postNodeMap = BinaryXmlMutator.assembleXml(noMapChunks)
        val postNodeError =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(postNodeMap) }
        assertThat(postNodeError)
            .hasMessageThat()
            .contains("Unexpected or duplicate resource map chunk")

        val misSizedPayloadMap =
            BinaryXmlMutator.RawChunk(
                offset = 0,
                type = Chunk.Type.XML_RESOURCE_MAP.code().toInt(),
                bytes =
                    BinaryXmlMutator.buildChunk(
                        type = Chunk.Type.XML_RESOURCE_MAP.code().toInt(),
                        headerSize = 10,
                        payload = ByteArray(8),
                        totalSize = 16,
                    ),
            )
        val misSizedXml =
            BinaryXmlMutator.assembleXml(
                baseChunks.subList(0, spIdx + 1) +
                    listOf(misSizedPayloadMap) +
                    baseChunks.subList(spIdx + 1, baseChunks.size).filterNot {
                        it.isType(Chunk.Type.XML_RESOURCE_MAP)
                    }
            )
        val sizeError =
            assertThrows(IOException::class.java) { BinaryXmlValidator.validate(misSizedXml) }
        assertThat(sizeError).hasMessageThat().contains("Invalid XML resource map chunk size")
    }

    @Test
    fun validate_validatesXmlCdataChunk() {
        BinaryXmlValidator.validate(
            insertChunkAfterManifestStart(buildCdataChunk(dataStringIndex = 0, typedData = 0))
        )

        val truncatedCdata =
            BinaryXmlMutator.buildChunk(
                type = Chunk.Type.XML_CDATA.code().toInt(),
                headerSize = 16,
                payload = ByteArray(16),
                totalSize = 24,
            )
        val truncatedErr =
            assertThrows(IOException::class.java) {
                BinaryXmlValidator.validate(insertChunkAfterManifestStart(truncatedCdata))
            }
        assertThat(truncatedErr).hasMessageThat().contains("Invalid XML CDATA chunk")

        val badIndexErr =
            assertThrows(IOException::class.java) {
                BinaryXmlValidator.validate(
                    insertChunkAfterManifestStart(
                        buildCdataChunk(dataStringIndex = 0, typedData = 9_999)
                    )
                )
            }
        assertThat(badIndexErr).hasMessageThat().contains("String pool index 9999 out of bounds")
    }

    @Test
    fun validate_rejectsInvalidStartElementAttributeEntrySize() {
        val mutated = patchManifestElementShort(bodyOffset = 10, value = 24.toShort())

        val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(mutated) }

        assertThat(error).hasMessageThat().contains("Invalid attribute table bounds")
    }

    @Test
    fun validate_rejectsOutOfBoundsAttributeStringIndices() {
        val baseManifest = Aapt2ManifestCompiler.minimalManifestBytes()
        for (fieldOffset in listOf(0, 4, 8, 16)) {
            val mutated =
                BinaryXmlMutator.patchElementChunk(baseManifest, "manifest") { chunkBytes ->
                    val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val headerSize = buf.getShort(2).toInt() and 0xFFFF
                    val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
                    val attrCount = buf.getShort(headerSize + 12).toInt() and 0xFFFF
                    val attrIdx =
                        (0 until attrCount).first { idx ->
                            val offset = headerSize + attrStart + idx * 20
                            (buf.get(offset + 15).toInt() and 0xFF) == 0x03
                        }
                    val attrOffset = headerSize + attrStart + attrIdx * 20
                    buf.putInt(attrOffset + fieldOffset, 9_999)
                    chunkBytes
                }

            val error = assertThrows(IOException::class.java) { BinaryXmlValidator.validate(mutated) }
            assertThat(error).hasMessageThat().contains("String pool index 9999 out of bounds")
        }
    }

    @Test
    fun validate_rejectsExcessiveElementAndAttributeCounts() {
        val spChunk =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes()).first {
                it.isType(Chunk.Type.STRING_POOL)
            }
        val emptyElementBytes = buildStartElementBytes(attrCount = 0)
        val tooManyElementsXml =
            BinaryXmlMutator.assembleXml(
                listOf(spChunk) +
                    List(16_385) {
                        BinaryXmlMutator.RawChunk(
                            0,
                            Chunk.Type.XML_START_ELEMENT.code().toInt(),
                            emptyElementBytes,
                        )
                    }
            )
        val elError =
            assertThrows(IOException::class.java) {
                BinaryXmlValidator.validate(tooManyElementsXml)
            }
        assertThat(elError)
            .hasMessageThat()
            .contains("exceeds maximum element or attribute count")

        val heavyElementBytes = buildStartElementBytes(attrCount = 2_000)
        val tooManyAttrsXml =
            BinaryXmlMutator.assembleXml(
                listOf(spChunk) +
                    List(33) {
                        BinaryXmlMutator.RawChunk(
                            0,
                            Chunk.Type.XML_START_ELEMENT.code().toInt(),
                            heavyElementBytes,
                        )
                    }
            )
        val attrError =
            assertThrows(IOException::class.java) {
                BinaryXmlValidator.validate(tooManyAttrsXml)
            }
        assertThat(attrError)
            .hasMessageThat()
            .contains("exceeds maximum element or attribute count")
    }

    @Test
    fun validate_rejectsInvalidStringPoolHeaderAndOffsets() {
        val badHeaderXml =
            buildCustomStringPoolXml(
                headerSize = 24,
                totalSize = 28,
                stringCount = 0,
                styleCount = 0,
                stringsStart = 0,
                stylesStart = 0,
            )
        assertThat(
                assertThrows(IOException::class.java) { BinaryXmlValidator.validate(badHeaderXml) }
            )
            .hasMessageThat()
            .contains("Invalid string pool header size")

        val styleGtStringXml =
            buildCustomStringPoolXml(
                headerSize = 28,
                totalSize = 40,
                stringCount = 1,
                styleCount = 2,
                stringsStart = 40,
                stylesStart = 40,
            )
        assertThat(
                assertThrows(IOException::class.java) {
                    BinaryXmlValidator.validate(styleGtStringXml)
                }
            )
            .hasMessageThat()
            .contains("String pool count exceeds maximum limits")

        val overflowOffsetTableXml =
            buildCustomStringPoolXml(
                headerSize = 28,
                totalSize = 36,
                stringCount = 100,
                styleCount = 0,
                stringsStart = 36,
                stylesStart = 0,
            )
        assertThat(
                assertThrows(IOException::class.java) {
                    BinaryXmlValidator.validate(overflowOffsetTableXml)
                }
            )
            .hasMessageThat()
            .contains("String pool offset table exceeds chunk bounds")

        val badStringsStartXml =
            buildCustomStringPoolXml(
                headerSize = 28,
                totalSize = 36,
                stringCount = 1,
                styleCount = 0,
                stringsStart = 28,
                stylesStart = 0,
            )
        assertThat(
                assertThrows(IOException::class.java) {
                    BinaryXmlValidator.validate(badStringsStartXml)
                }
            )
            .hasMessageThat()
            .contains("Invalid stringsStart offset")

        val badStylesStartXml =
            buildCustomStringPoolXml(
                headerSize = 28,
                totalSize = 40,
                stringCount = 1,
                styleCount = 1,
                stringsStart = 36,
                stylesStart = 32,
            )
        assertThat(
                assertThrows(IOException::class.java) {
                    BinaryXmlValidator.validate(badStylesStartXml)
                }
            )
            .hasMessageThat()
            .contains("Invalid stylesStart offset")

        val basePool =
            buildSingleStringPoolXml(
                flags = STRING_POOL_UTF8_FLAG,
                payload = utf8Entry(declaredCharLen = 1, contentBytes = byteArrayOf('a'.code.toByte())),
            )
        val badStringRelOffset =
            basePool.copyOf().also { bytes ->
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(8 + 28, 999)
            }
        assertThat(
                assertThrows(IOException::class.java) {
                    BinaryXmlValidator.validate(badStringRelOffset)
                }
            )
            .hasMessageThat()
            .contains("String offset out of bounds")

        val unterminatedStyleXml = buildUnterminatedStyledStringPoolXml()
        assertThat(
                assertThrows(IOException::class.java) {
                    BinaryXmlValidator.validate(unterminatedStyleXml)
                }
            )
            .hasMessageThat()
            .contains("Unterminated string style")
    }

    private fun insertChunkAfterManifestStart(chunkBytes: ByteArray): ByteArray {
        val chunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val insertIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_START_ELEMENT) } + 1
        val type =
            ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xFFFF
        chunks.add(insertIdx, BinaryXmlMutator.RawChunk(offset = 0, type = type, bytes = chunkBytes))
        return BinaryXmlMutator.assembleXml(chunks)
    }

    private fun buildCdataChunk(dataStringIndex: Int, typedData: Int): ByteArray {
        val payload =
            ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(1) // lineNumber
                putInt(-1) // comment
                putInt(dataStringIndex) // data string index
                putShort(8.toShort()) // Res_value size
                put(0.toByte()) // res0
                put(0x03.toByte()) // TYPE_STRING
                putInt(typedData)
            }
        return BinaryXmlMutator.buildChunk(
            type = Chunk.Type.XML_CDATA.code().toInt(),
            headerSize = 16,
            payload = payload.array(),
            totalSize = 28,
        )
    }

    private fun buildStartElementBytes(attrCount: Int): ByteArray {
        val chunkSize = 36 + attrCount * 20
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(Chunk.Type.XML_START_ELEMENT.code())
        buf.putShort(16.toShort())
        buf.putInt(chunkSize)
        buf.putInt(1) // lineNumber
        buf.putInt(-1) // comment
        buf.putInt(-1) // namespace
        buf.putInt(0) // name
        buf.putShort(20.toShort()) // attributeStart
        buf.putShort(20.toShort()) // attributeSize
        buf.putShort(attrCount.toShort())
        buf.putShort(0.toShort()) // idIndex
        buf.putShort(0.toShort()) // classIndex
        buf.putShort(0.toShort()) // styleIndex
        repeat(attrCount) {
            buf.putInt(-1) // namespace
            buf.putInt(0) // name
            buf.putInt(-1) // rawValue
            buf.putShort(8.toShort()) // size
            buf.put(0.toByte()) // res0
            buf.put(0x10.toByte()) // TYPE_INT_DEC
            buf.putInt(0) // data
        }
        return buf.array()
    }

    private fun buildCustomStringPoolXml(
        headerSize: Int,
        totalSize: Int,
        stringCount: Int,
        styleCount: Int,
        stringsStart: Int,
        stylesStart: Int,
    ): ByteArray {
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(totalSize)
        buf.putInt(stringCount)
        buf.putInt(styleCount)
        buf.putInt(STRING_POOL_UTF8_FLAG)
        buf.putInt(stringsStart)
        buf.putInt(stylesStart)
        return BinaryXmlMutator.assembleXml(
            listOf(BinaryXmlMutator.RawChunk(0, 0x0001, buf.array()))
        )
    }

    private fun buildUnterminatedStyledStringPoolXml(): ByteArray {
        val stringPayload = utf8Entry(declaredCharLen = 1, contentBytes = byteArrayOf('a'.code.toByte()))
        val paddedStrings = (stringPayload.size + 3) and 3.inv()
        val stringsStart = 28 + 8
        val stylesStart = stringsStart + paddedStrings
        val spSize = stylesStart + 12 // 12-byte span with missing -1 terminator
        val buf = ByteBuffer.allocate(spSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001.toShort())
        buf.putShort(28.toShort())
        buf.putInt(spSize)
        buf.putInt(1)
        buf.putInt(1)
        buf.putInt(STRING_POOL_UTF8_FLAG)
        buf.putInt(stringsStart)
        buf.putInt(stylesStart)
        buf.putInt(0)
        buf.putInt(0)
        buf.position(stringsStart)
        buf.put(stringPayload)
        buf.position(stylesStart)
        buf.putInt(0)
        buf.putInt(0)
        buf.putInt(0)
        return BinaryXmlMutator.assembleXml(
            listOf(BinaryXmlMutator.RawChunk(0, 0x0001, buf.array()))
        )
    }

    private fun insertSubChunkBeforeEndElement(type: Int, totalSize: Int): ByteArray {
        val chunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val insertIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_END_ELEMENT) }
        val synthetic =
            BinaryXmlMutator.RawChunk(
                offset = 0,
                type = type,
                bytes = BinaryXmlMutator.buildChunk(type = type, totalSize = totalSize),
            )
        chunks.add(insertIdx, synthetic)
        return BinaryXmlMutator.assembleXml(chunks)
    }

    private fun patchManifestElementShort(bodyOffset: Int, value: Short): ByteArray =
        BinaryXmlMutator.patchElementChunk(
            Aapt2ManifestCompiler.minimalManifestBytes(),
            "manifest",
        ) { chunkBytes ->
            val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
            val headerSize = buf.getShort(2).toInt() and 0xFFFF
            buf.putShort(headerSize + bodyOffset, value)
            chunkBytes
        }

    private fun replaceStringPool(flags: Int, payload: ByteArray, stringCount: Int = 1): ByteArray {
        val stringsStart = 28 + 4 * stringCount
        val paddedDataSize = (payload.size + 3) and 3.inv()
        val chunkSize = stringsStart + paddedDataSize
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001.toShort())
        buf.putShort(28.toShort())
        buf.putInt(chunkSize)
        buf.putInt(stringCount)
        buf.putInt(0) // styleCount
        buf.putInt(flags)
        buf.putInt(stringsStart)
        buf.putInt(0)
        repeat(stringCount) { buf.putInt(0) }
        buf.put(payload)
        val chunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val spIdx = chunks.indexOfFirst { it.isType(Chunk.Type.STRING_POOL) }
        chunks[spIdx] = chunks[spIdx].withBytes(buf.array())
        return BinaryXmlMutator.assembleXml(chunks)
    }

    private fun buildSingleStringPoolXml(
        flags: Int,
        payload: ByteArray,
        stringsStartDelta: Int = 0,
        stringRelOffset: Int = 0,
    ): ByteArray {
        val stringsStart = 28 + 4 + stringsStartDelta
        val spSize = (stringsStart + stringRelOffset + payload.size + 3) and 3.inv()
        val spBuf = ByteBuffer.allocate(spSize).order(ByteOrder.LITTLE_ENDIAN)
        spBuf.putShort(0x0001.toShort())
        spBuf.putShort(28.toShort())
        spBuf.putInt(spSize)
        spBuf.putInt(1) // stringCount
        spBuf.putInt(0) // styleCount
        spBuf.putInt(flags)
        spBuf.putInt(stringsStart)
        spBuf.putInt(0)
        spBuf.putInt(stringRelOffset)
        spBuf.position(stringsStart + stringRelOffset)
        spBuf.put(payload)
        return BinaryXmlMutator.assembleXml(
            listOf(BinaryXmlMutator.RawChunk(0, 0x0001, spBuf.array()))
        )
    }

    private fun buildStyledStringPoolXml(
        spanNameIndex: Int,
        stylesStartDelta: Int = 0,
        styleRelOffset: Int = 0,
    ): ByteArray {
        val stringPayload = utf8Entry(declaredCharLen = 1, contentBytes = byteArrayOf('a'.code.toByte()))
        val paddedStrings = (stringPayload.size + 3) and 3.inv()
        val stringsStart = 28 + 8 // 1 string offset + 1 style offset
        val stylesStart = stringsStart + paddedStrings + stylesStartDelta
        val styleEntrySize = 16 // 12-byte span + 4-byte END sentinel (-1)
        val spSize = (stylesStart + styleRelOffset + styleEntrySize + 3) and 3.inv()
        val buf = ByteBuffer.allocate(spSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001.toShort())
        buf.putShort(28.toShort())
        buf.putInt(spSize)
        buf.putInt(1) // stringCount
        buf.putInt(1) // styleCount
        buf.putInt(STRING_POOL_UTF8_FLAG)
        buf.putInt(stringsStart)
        buf.putInt(stylesStart)
        buf.putInt(0) // string[0] offset
        buf.putInt(styleRelOffset) // style[0] offset
        buf.position(stringsStart)
        buf.put(stringPayload)
        buf.position(stylesStart + styleRelOffset)
        buf.putInt(spanNameIndex)
        buf.putInt(0)
        buf.putInt(0)
        buf.putInt(-1)
        return BinaryXmlMutator.assembleXml(
            listOf(BinaryXmlMutator.RawChunk(0, 0x0001, buf.array()))
        )
    }

    private fun utf16Entry(text: String): ByteArray {
        require(text.length < 0x8000)
        val encoded = text.toByteArray(StandardCharsets.UTF_16LE)
        return ByteBuffer.allocate(2 + encoded.size + 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(text.length.toShort())
            .put(encoded)
            .putShort(0)
            .array()
    }

    private fun utf8Entry(declaredCharLen: Int, contentBytes: ByteArray): ByteArray {
        require(declaredCharLen < 0x80 && contentBytes.size < 0x80)
        val payloadBuf = ByteBuffer.allocate(2 + contentBytes.size + 1)
        payloadBuf.put(declaredCharLen.toByte())
        payloadBuf.put(contentBytes.size.toByte())
        payloadBuf.put(contentBytes)
        payloadBuf.put(0.toByte())
        return payloadBuf.array()
    }

    private fun wrapUtf8StringPool(declaredCharLen: Int, contentBytes: ByteArray): ByteArray =
        replaceStringPool(
            flags = STRING_POOL_UTF8_FLAG,
            payload = utf8Entry(declaredCharLen, contentBytes),
        )
}
