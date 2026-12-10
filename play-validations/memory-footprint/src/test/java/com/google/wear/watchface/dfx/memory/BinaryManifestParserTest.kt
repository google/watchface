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

import com.google.common.base.Suppliers
import com.google.common.truth.Truth.assertThat
import com.google.devrel.gmscore.tools.apk.arsc.Chunk
import com.google.devrel.gmscore.tools.apk.arsc.ResourceFile
import com.google.devrel.gmscore.tools.apk.arsc.ResourceTableChunk
import com.google.devrel.gmscore.tools.apk.arsc.ResourceValue
import com.google.devrel.gmscore.tools.apk.arsc.StringPoolChunk
import com.google.devrel.gmscore.tools.apk.arsc.XmlChunk
import com.google.devrel.gmscore.tools.apk.arsc.XmlStartElementChunk
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.w3c.dom.Document
import org.w3c.dom.Element

@RunWith(JUnit4::class)
class BinaryManifestParserTest {

    @Test
    fun parseDom_parsesManifestAttributesAndIntegratesWithAndroidManifest() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.watchfacepush.wf">
                    <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="35" />
                    <application android:hasCode="false">
                        <property
                            android:name="$WFF_VERSION_PROPERTY"
                            android:value="2" />
                    </application>
                </manifest>
                """
                    .trimIndent()
            )
        val input = ByteArrayInputStream(compiled.manifestBytes)

        val doc = BinaryManifestParser.parseDom(input)

        val manifestEl = doc.getElementsByTagName("manifest").item(0) as Element
        assertThat(manifestEl.attributes.getNamedItem("package")?.nodeValue)
            .isEqualTo("com.example.watchfacepush.wf")
        assertThat(manifestEl.attributes.getNamedItemNS(null, "package")?.nodeValue)
            .isEqualTo("com.example.watchfacepush.wf")

        val usesSdkEl = doc.getElementsByTagName("uses-sdk").item(0) as Element
        assertThat(usesSdkEl.attributes.getNamedItem("android:minSdkVersion")?.nodeValue)
            .isEqualTo("34")
        assertThat(usesSdkEl.attributes.getNamedItemNS(ANDROID_NS, "minSdkVersion")?.nodeValue)
            .isEqualTo("34")
        assertThat(usesSdkEl.attributes.getNamedItemNS(ANDROID_NS, "targetSdkVersion")?.nodeValue)
            .isEqualTo("35")

        val propertyEl = doc.getElementsByTagName("property").item(0) as Element
        assertThat(propertyEl.attributes.getNamedItem("android:name")?.nodeValue)
            .isEqualTo(WFF_VERSION_PROPERTY)
        assertThat(propertyEl.attributes.getNamedItemNS(ANDROID_NS, "value")?.nodeValue)
            .isEqualTo("2")

        val parsed = AndroidManifest.loadFromDocument(doc)
        assertThat(parsed.wffVersion).isEqualTo(2)
        assertThat(parsed.minSdkVersion).isEqualTo(34)
        assertThat(parsed.targetSdkVersion).isEqualTo(35)
    }

    @Test
    fun parseDom_preservesAllElementTagsAndOmitsUnneededAttributes() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:custom="http://example.com/custom"
                    package="com.example.app"
                    android:versionCode="7"
                    custom:package="wrong.ns">
                    <uses-sdk minSdkVersion="99" />
                    <application android:label="My Watch Face">
                        <activity android:name=".EvilActivity" />
                        <custom:manifest package="ignored" />
                    </application>
                </manifest>
                """
                    .trimIndent()
            )
        val input = ByteArrayInputStream(compiled.manifestBytes)

        val doc = BinaryManifestParser.parseDom(input)

        val tags =
            (0 until doc.getElementsByTagName("*").length).map {
                doc.getElementsByTagName("*").item(it).nodeName
            }
        assertThat(tags)
            .containsExactly("manifest", "uses-sdk", "application", "activity", "ns:manifest")
            .inOrder()

        val manifestEl = doc.documentElement
        assertThat(manifestEl.attributes.getNamedItem("package")?.nodeValue)
            .isEqualTo("com.example.app")
        assertThat(manifestEl.attributes.getNamedItemNS(ANDROID_NS, "versionCode")).isNull()
        assertThat(manifestEl.attributes.length).isEqualTo(1)

        val usesSdkEl = doc.getElementsByTagName("uses-sdk").item(0) as Element
        assertThat(usesSdkEl.attributes.length).isEqualTo(0)

        val appEl = doc.getElementsByTagName("application").item(0) as Element
        assertThat(appEl.attributes.length).isEqualTo(0)

        val activityEl = doc.getElementsByTagName("activity").item(0) as Element
        assertThat(activityEl.attributes.length).isEqualTo(0)
    }

    @Test
    fun parseDom_decodesCompiledTypedAttributeValues() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                manifestXml =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.typedvalues">
                        <uses-sdk
                            android:minSdkVersion="0x21"
                            android:targetSdkVersion="@integer/target_sdk" />
                        <application>
                            <property android:name="prop.bool" android:value="true" />
                            <property android:name="prop.float" android:value="1.5" />
                            <property android:name="prop.string" android:value="hello" />
                            <property android:name="prop.nullRef" android:value="@null" />
                            <property android:name="prop.colorInt" android:value="#ff00ff" />
                        </application>
                    </manifest>
                    """
                        .trimIndent(),
                resources =
                    mapOf(
                        "values/integers.xml" to
                            """
                            <?xml version="1.0" encoding="utf-8"?>
                            <resources>
                                <integer name="target_sdk">35</integer>
                            </resources>
                            """
                                .trimIndent()
                    ),
            )
        val table =
            AndroidResourceLoader.loadResourceTable(
                ByteArrayInputStream(compiled.resourceTableBytes!!)
            )
        val targetSdkResIdHex =
            getResourceId(table, "integer", "target_sdk")
                .toUInt()
                .toString(16)
                .uppercase()
                .padStart(8, '0')
        val expectedRef = "@id/0x$targetSdkResIdHex"
        val input = ByteArrayInputStream(compiled.manifestBytes)

        val doc = BinaryManifestParser.parseDom(input)

        val usesSdkEl = doc.getElementsByTagName("uses-sdk").item(0) as Element
        assertThat(usesSdkEl.attributes.getNamedItemNS(ANDROID_NS, "minSdkVersion")?.nodeValue)
            .isEqualTo("33")
        assertThat(usesSdkEl.attributes.getNamedItemNS(ANDROID_NS, "targetSdkVersion")?.nodeValue)
            .isEqualTo(expectedRef)

        assertThat(readPropertiesMap(doc))
            .containsExactly(
                "prop.bool",
                "true",
                "prop.float",
                "1.5",
                "prop.string",
                "hello",
                "prop.nullRef",
                null,
                "prop.colorInt",
                0xFFFF00FF.toInt().toString(),
            )
    }

    @Test
    fun parseDom_handlesMutatedCornerCaseTypedValuesAndIgnoresRawFallback() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.cornercases">
                    <application>
                        <property android:name="prop.dynref" android:value="1" />
                        <property android:name="prop.nullType" android:value="1" />
                        <property android:name="prop.colorSpoof" android:value="#ff00ff" />
                        <!-- Seeds "34" into the string pool for newRawValueString below. -->
                        <meta-data android:name="34" android:value="1" />
                    </application>
                </manifest>
                """
                    .trimIndent()
            )

        var mutated =
            BinaryXmlMutator.patchPropertyValueAttribute(
                compiled.manifestBytes,
                propertyName = "prop.dynref",
                newType = ResourceValue.Type.DYNAMIC_REFERENCE,
                newData = 0x7F010001,
            )
        mutated =
            BinaryXmlMutator.patchPropertyValueAttribute(
                mutated,
                propertyName = "prop.nullType",
                newType = ResourceValue.Type.NULL,
                newData = 0,
            )
        mutated =
            BinaryXmlMutator.patchPropertyValueAttribute(
                mutated,
                propertyName = "prop.colorSpoof",
                newType = ResourceValue.Type.INT_COLOR_RGB8,
                newData = 21,
                newRawValueString = "34",
            )
        val input = ByteArrayInputStream(mutated)

        val doc = BinaryManifestParser.parseDom(input)

        assertThat(readPropertiesMap(doc))
            .containsExactly(
                "prop.dynref",
                "@id/0x7F010001",
                "prop.nullType",
                null,
                "prop.colorSpoof",
                "21",
            )
    }

    @Test
    fun parseDom_leavesInputStreamOpen() {
        var closed = false
        val stream =
            object :
                FilterInputStream(
                    ByteArrayInputStream(Aapt2ManifestCompiler.minimalManifestBytes())
                ) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }

        BinaryManifestParser.parseDom(stream)

        assertThat(closed).isFalse()
    }

    @Test
    fun parseDom_rejectsEmptyStream() {
        val input = ByteArrayInputStream(ByteArray(0))

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("truncated before XML header")
    }

    @Test
    fun parseDom_rejectsXmlWithoutRootElement() {
        val chunks = BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val noRoot =
            BinaryXmlMutator.assembleXml(
                chunks.filter {
                    !it.isType(Chunk.Type.XML_START_ELEMENT) &&
                        !it.isType(Chunk.Type.XML_END_ELEMENT)
                }
            )
        val input = ByteArrayInputStream(noRoot)

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("Incomplete binary XML manifest")
    }

    @Test
    fun parseDom_rejectsUnclosedRootElement() {
        val chunks = BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val lastEndIdx = chunks.indexOfLast { it.isType(Chunk.Type.XML_END_ELEMENT) }
        val unclosed =
            BinaryXmlMutator.assembleXml(chunks.filterIndexed { i, _ -> i != lastEndIdx })
        val input = ByteArrayInputStream(unclosed)

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("Incomplete binary XML manifest")
    }

    @Test
    fun parseDom_rejectsUnexpectedClosingTag() {
        val chunks = BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val lastEndIdx = chunks.indexOfLast { it.isType(Chunk.Type.XML_END_ELEMENT) }
        val unexpectedClose =
            BinaryXmlMutator.assembleXml(
                chunks.subList(0, lastEndIdx + 1) +
                    listOf(chunks[lastEndIdx]) +
                    chunks.subList(lastEndIdx + 1, chunks.size)
            )
        val input = ByteArrayInputStream(unexpectedClose)

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("Unexpected closing tag")
    }

    @Test
    fun parseDom_rejectsMismatchedClosingTag() {
        val nestedChunks =
            BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
                .toMutableList()
        val endIndices =
            nestedChunks.indices.filter { nestedChunks[it].isType(Chunk.Type.XML_END_ELEMENT) }
        check(endIndices.size >= 2)
        val firstEnd = nestedChunks[endIndices[endIndices.size - 2]]
        val secondEnd = nestedChunks[endIndices[endIndices.size - 1]]
        nestedChunks[endIndices[endIndices.size - 2]] = secondEnd
        nestedChunks[endIndices[endIndices.size - 1]] = firstEnd
        val mismatchedClose = BinaryXmlMutator.assembleXml(nestedChunks)
        val input = ByteArrayInputStream(mismatchedClose)

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("Mismatched closing tag")
    }

    @Test
    fun parseDom_rejectsMultipleRootElements() {
        val chunks = BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val firstStartIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_START_ELEMENT) }
        val lastEndIdx = chunks.indexOfLast { it.isType(Chunk.Type.XML_END_ELEMENT) }
        val rootPair = listOf(chunks[firstStartIdx], chunks[lastEndIdx])
        val multipleRoots =
            BinaryXmlMutator.assembleXml(
                chunks.subList(0, lastEndIdx + 1) +
                    rootPair +
                    chunks.subList(lastEndIdx + 1, chunks.size)
            )
        val input = ByteArrayInputStream(multipleRoots)

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("multiple root elements")
    }

    @Test
    fun parseDom_rejectsExcessiveElementNestingDepth() {
        val chunks = BinaryXmlMutator.splitChunks(Aapt2ManifestCompiler.minimalManifestBytes())
        val startIndices = chunks.indices.filter { chunks[it].isType(Chunk.Type.XML_START_ELEMENT) }
        val endIndices = chunks.indices.filter { chunks[it].isType(Chunk.Type.XML_END_ELEMENT) }
        check(startIndices.size >= 2 && endIndices.size >= 2)
        val appStart = chunks[startIndices[1]]
        val appEnd = chunks[endIndices[0]]
        val repeated =
            chunks.subList(0, startIndices[1] + 1) +
                List(135) { appStart } +
                List(135) { appEnd } +
                chunks.subList(endIndices[0], chunks.size)
        val deepManifest = BinaryXmlMutator.assembleXml(repeated)
        val input = ByteArrayInputStream(deepManifest)

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("exceeds maximum nesting depth")
    }

    @Test
    fun parseDom_rejectsCloakedFrameworkAttributeResourceIds() {
        val baseManifest = frameworkAttrManifestBytesSupplier.get()
        val zeroedMinSdkMap =
            BinaryXmlMutator.patchResourceMapEntry(baseManifest, targetResId = RES_ID_MIN_SDK)
        val missingResIdError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(zeroedMinSdkMap))
            }
        assertThat(missingResIdError).hasMessageThat().contains("missing canonical resource ID")

        val cloakedLabelId =
            BinaryXmlMutator.patchResourceMapEntry(
                baseManifest,
                targetResId = RES_ID_LABEL,
                replacementResId = RES_ID_MIN_SDK,
            )
        val mismatchError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(cloakedLabelId))
            }
        assertThat(mismatchError).hasMessageThat().contains("mismatches")
    }

    @Test
    fun parseDom_rejectsNonNullIndexForEmptyNamespace() {
        val manifestWithEmptyStr =
            Aapt2ManifestCompiler.compile(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.emptynstest">
                        <application android:label="" />
                    </manifest>
                    """
                        .trimIndent()
                )
                .manifestBytes
        val emptyStrIdx = findStringIndexInXml(manifestWithEmptyStr, "")
        val spoofed =
            BinaryXmlMutator.patchElementChunk(manifestWithEmptyStr, "manifest") { chunkBytes ->
                val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val headerSize = buf.getShort(2).toInt() and 0xFFFF
                val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
                buf.putInt(headerSize + attrStart, emptyStrIdx)
                chunkBytes
            }

        val error =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(spoofed))
            }

        assertThat(error).hasMessageThat().contains("uses non-null index for empty namespace")
    }

    @Test
    fun parseDom_rejectsMissingCanonicalResourceIdsOnPropertyAndAbsentResourceMap() {
        val propertyManifest =
            Aapt2ManifestCompiler.compile(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.propresid">
                        <application>
                            <property
                                android:name="$WFF_VERSION_PROPERTY"
                                android:value="2" />
                        </application>
                    </manifest>
                    """
                        .trimIndent()
                )
                .manifestBytes

        val zeroedNameId =
            BinaryXmlMutator.patchResourceMapEntry(propertyManifest, targetResId = RES_ID_NAME)
        val missingNameIdErr =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(zeroedNameId))
            }
        assertThat(missingNameIdErr)
            .hasMessageThat()
            .contains("Attribute android:name on <property> missing canonical resource ID")

        val zeroedValueId =
            BinaryXmlMutator.patchResourceMapEntry(propertyManifest, targetResId = RES_ID_VALUE)
        val missingValueIdErr =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(zeroedValueId))
            }
        assertThat(missingValueIdErr)
            .hasMessageThat()
            .contains("Attribute android:value on <property> missing canonical resource ID")

        val noResourceMap =
            BinaryXmlMutator.assembleXml(
                BinaryXmlMutator.splitChunks(propertyManifest).filterNot {
                    it.isType(Chunk.Type.XML_RESOURCE_MAP)
                }
            )
        val noMapErr =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(noResourceMap))
            }
        assertThat(noMapErr).hasMessageThat().contains("missing canonical resource ID")
    }

    @Test
    fun parseDom_rejectsEmptyElementOrAttributeName() {
        val manifestWithEmptyStr =
            Aapt2ManifestCompiler.compile(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.emptynames">
                        <application android:label="" />
                    </manifest>
                    """
                        .trimIndent()
                )
                .manifestBytes
        val emptyStrIdx = findStringIndexInXml(manifestWithEmptyStr, "")

        val emptyElement =
            BinaryXmlMutator.patchElementChunk(manifestWithEmptyStr, "application") { chunkBytes ->
                val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val headerSize = buf.getShort(2).toInt() and 0xFFFF
                buf.putInt(headerSize + 4, emptyStrIdx)
                chunkBytes
            }
        val elError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(emptyElement))
            }
        assertThat(elError).hasMessageThat().contains("element with empty name")

        val emptyAttr =
            BinaryXmlMutator.patchElementChunk(manifestWithEmptyStr, "manifest") { chunkBytes ->
                val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val headerSize = buf.getShort(2).toInt() and 0xFFFF
                val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
                buf.putInt(headerSize + attrStart + 4, emptyStrIdx)
                chunkBytes
            }
        val attrError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(emptyAttr))
            }
        assertThat(attrError).hasMessageThat().contains("Attribute with empty name")
    }

    @Test
    fun parseDom_rejectsNamespaceOnlyEndTagMismatch() {
        val minimal = Aapt2ManifestCompiler.minimalManifestBytes()
        val androidNsIdx = findStringIndexInXml(minimal, ANDROID_NS)
        val chunks = BinaryXmlMutator.splitChunks(minimal).toMutableList()
        val firstEndIdx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_END_ELEMENT) }
        val endBytes = chunks[firstEndIdx].bytes.copyOf()
        val buf = ByteBuffer.wrap(endBytes).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = buf.getShort(2).toInt() and 0xFFFF
        buf.putInt(headerSize, androidNsIdx)
        chunks[firstEndIdx] = chunks[firstEndIdx].withBytes(endBytes)
        val mismatchedNs = BinaryXmlMutator.assembleXml(chunks)

        val error =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(mismatchedNs))
            }

        assertThat(error).hasMessageThat().contains("Mismatched closing tag")
    }

    private fun findStringIndexInXml(binaryXml: ByteArray, target: String): Int {
        val xmlChunk = ResourceFile(binaryXml).chunks.filterIsInstance<XmlChunk>().first()
        val stringPool = xmlChunk.chunks.values.filterIsInstance<StringPoolChunk>().first()
        return (0 until stringPool.stringCount).first { stringPool.getString(it) == target }
    }

    @Test
    fun parseDom_rejectsDuplicateAttributes() {
        val dupPackage =
            BinaryXmlMutator.patchElementChunk(
                Aapt2ManifestCompiler.minimalManifestBytes(),
                "manifest",
                BinaryXmlMutator::duplicateFirstAttribute,
            )
        val pkgError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(dupPackage))
            }
        assertThat(pkgError).hasMessageThat().contains("Duplicate attribute")

        val collidingResIds =
            BinaryXmlMutator.patchResourceMapEntry(
                frameworkAttrManifestBytesSupplier.get(),
                targetResId = RES_ID_HAS_CODE,
                replacementResId = RES_ID_LABEL,
            )
        val resIdError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(collidingResIds))
            }
        assertThat(resIdError).hasMessageThat().contains("Duplicate attribute resource ID")
    }

    @Test
    fun parseDom_wrapsMalformedInputRuntimeExceptionsAsIoException() {
        val badType =
            BinaryXmlMutator.patchElementChunk(
                Aapt2ManifestCompiler.minimalManifestBytes(),
                "manifest",
            ) { chunkBytes ->
                val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val headerSize = buf.getShort(2).toInt() and 0xFFFF
                val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
                buf.put(headerSize + attrStart + 15, 0x7F.toByte())
                chunkBytes
            }
        val input = ByteArrayInputStream(badType)

        val error = assertThrows(IOException::class.java) { BinaryManifestParser.parseDom(input) }

        assertThat(error).hasMessageThat().contains("Malformed binary XML manifest")
    }

    @Test
    fun parseDom_acceptsAapt2KeepRawValuesOnNonStringAttributes() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                manifestXml =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.keepraw">
                        <uses-sdk android:minSdkVersion="30" android:targetSdkVersion="30" />
                        <application>
                            <property
                                android:name="$WFF_VERSION_PROPERTY"
                                android:value="1" />
                        </application>
                    </manifest>
                    """
                        .trimIndent(),
                keepRawValues = true,
            )

        val doc = BinaryManifestParser.parseDom(ByteArrayInputStream(compiled.manifestBytes))
        val parsed = AndroidManifest.loadFromDocument(doc)

        assertThat(parsed.minSdkVersion).isEqualTo(30)
        assertThat(parsed.targetSdkVersion).isEqualTo(30)
        assertThat(parsed.wffVersion).isEqualTo(1)
    }

    @Test
    fun parseDom_rejectsPackageAttributeWithMismatchedRawValueOrNonStringType() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.real">
                    <uses-permission android:name="com.example.spoof" />
                    <application />
                </manifest>
                """
                    .trimIndent()
            )
        val xmlChunk = ResourceFile(compiled.manifestBytes).chunks.single() as XmlChunk
        val stringPool = xmlChunk.chunks.values.filterIsInstance<StringPoolChunk>().first()
        val spoofIndex =
            (0 until stringPool.stringCount).first {
                stringPool.getString(it) == "com.example.spoof"
            }
        val manifestChunk =
            xmlChunk.chunks.values.filterIsInstance<XmlStartElementChunk>().first {
                it.name == "manifest"
            }
        val packageAttrIdx =
            manifestChunk.attributes.indexOfFirst {
                it.namespace().isEmpty() && it.name() == "package"
            }
        check(packageAttrIdx >= 0)

        val rawMismatch =
            BinaryXmlMutator.patchElementChunk(compiled.manifestBytes, "manifest") { chunkBytes ->
                val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val headerSize = buf.getShort(2).toInt() and 0xFFFF
                val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
                val attrOffset = headerSize + attrStart + packageAttrIdx * 20
                buf.putInt(attrOffset + 8, spoofIndex)
                chunkBytes
            }
        val rawMismatchError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(rawMismatch))
            }
        assertThat(rawMismatchError).hasMessageThat().contains("raw value mismatches")

        val nonStringType =
            BinaryXmlMutator.patchElementChunk(compiled.manifestBytes, "manifest") { chunkBytes ->
                val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val headerSize = buf.getShort(2).toInt() and 0xFFFF
                val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
                val attrOffset = headerSize + attrStart + packageAttrIdx * 20
                buf.put(attrOffset + 15, ResourceValue.Type.INT_DEC.code())
                chunkBytes
            }
        val nonStringError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(nonStringType))
            }
        assertThat(nonStringError).hasMessageThat().contains("must have STRING type")
    }

    @Test
    fun parseDom_acceptsPropertyWithAndroidResourceOnly() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                manifestXml =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.previewprop">
                        <application>
                            <property
                                android:name="com.google.wear.watchface.format.definition.info.preview"
                                android:resource="@drawable/preview" />
                        </application>
                    </manifest>
                    """
                        .trimIndent(),
                resources =
                    mapOf(
                        "drawable/preview.xml" to
                            """<shape xmlns:android="http://schemas.android.com/apk/res/android" />"""
                    ),
            )

        val doc = BinaryManifestParser.parseDom(ByteArrayInputStream(compiled.manifestBytes))
        val propertyEl = doc.getElementsByTagName("property").item(0) as Element

        assertThat(propertyEl.attributes.getNamedItemNS(ANDROID_NS, "value")).isNull()
        assertThat(propertyEl.attributes.getNamedItemNS(ANDROID_NS, "resource")?.nodeValue)
            .startsWith("@id/0x")
    }

    @Test
    fun parseDom_rejectsPropertyWithBothValueAndResource() {
        val compiled =
            Aapt2ManifestCompiler.compile(
                manifestXml =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.dualprop">
                        <application>
                            <property
                                android:name="$WFF_VERSION_PROPERTY"
                                android:value="1" />
                            <property
                                android:name="com.google.wear.watchface.format.definition.info.preview"
                                android:resource="@drawable/preview" />
                        </application>
                    </manifest>
                    """
                        .trimIndent(),
                resources =
                    mapOf(
                        "drawable/preview.xml" to
                            """<shape xmlns:android="http://schemas.android.com/apk/res/android" />"""
                    ),
            )
        val xmlChunk = ResourceFile(compiled.manifestBytes).chunks.single() as XmlChunk
        val propertyEntries =
            xmlChunk.chunks.entries.filter { (_, chunk) ->
                chunk is XmlStartElementChunk && chunk.name == "property"
            }
        check(propertyEntries.size == 2)
        val firstPropOffset = propertyEntries[0].key
        val secondPropOffset = propertyEntries[1].key
        val secondPropChunk = propertyEntries[1].value as XmlStartElementChunk
        val resourceAttrIdx =
            secondPropChunk.attributes.indexOfFirst {
                it.namespace() == ANDROID_NS && it.name() == "resource"
            }
        check(resourceAttrIdx >= 0)

        val chunks = BinaryXmlMutator.splitChunks(compiled.manifestBytes).toMutableList()
        val firstChunkIdx = chunks.indexOfFirst { it.offset == firstPropOffset }
        val secondChunkIdx = chunks.indexOfFirst { it.offset == secondPropOffset }
        val secondBytes = chunks[secondChunkIdx].bytes
        val secondBuf = ByteBuffer.wrap(secondBytes).order(ByteOrder.LITTLE_ENDIAN)
        val secondHeaderSize = secondBuf.getShort(2).toInt() and 0xFFFF
        val secondAttrStart = secondBuf.getShort(secondHeaderSize + 8).toInt() and 0xFFFF
        val resourceAttrOffset = secondHeaderSize + secondAttrStart + resourceAttrIdx * 20
        val resourceAttrBytes = secondBytes.copyOfRange(resourceAttrOffset, resourceAttrOffset + 20)

        val firstBytes = chunks[firstChunkIdx].bytes
        val firstBuf = ByteBuffer.wrap(firstBytes).order(ByteOrder.LITTLE_ENDIAN)
        val firstHeaderSize = firstBuf.getShort(2).toInt() and 0xFFFF
        val firstAttrStart = firstBuf.getShort(firstHeaderSize + 8).toInt() and 0xFFFF
        val firstAttrCount = firstBuf.getShort(firstHeaderSize + 12).toInt() and 0xFFFF
        val insertPos = firstHeaderSize + firstAttrStart + firstAttrCount * 20
        val expanded = ByteArray(firstBytes.size + 20)
        System.arraycopy(firstBytes, 0, expanded, 0, insertPos)
        System.arraycopy(resourceAttrBytes, 0, expanded, insertPos, 20)
        System.arraycopy(
            firstBytes,
            insertPos,
            expanded,
            insertPos + 20,
            firstBytes.size - insertPos,
        )
        val expandedBuf = ByteBuffer.wrap(expanded).order(ByteOrder.LITTLE_ENDIAN)
        expandedBuf.putInt(4, firstBytes.size + 20)
        expandedBuf.putShort(firstHeaderSize + 12, (firstAttrCount + 1).toShort())
        chunks[firstChunkIdx] = chunks[firstChunkIdx].withBytes(expanded)
        val mutated = BinaryXmlMutator.assembleXml(chunks)

        val error =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(mutated))
            }

        assertThat(error)
            .hasMessageThat()
            .contains("cannot specify both android:value and android:resource")
    }

    @Test
    fun parseDom_allowsBundletoolMetaDataResourceIdQuirkButRejectsItOnProperty() {
        val metaDataApk =
            Aapt2ManifestCompiler.compile(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.metadataquirk">
                    <application>
                        <meta-data
                            android:name="com.android.vending.splits"
                            android:value="1" />
                    </application>
                </manifest>
                """
                    .trimIndent()
            )
        val metaDataWithResourceId =
            BinaryXmlMutator.patchResourceMapEntry(
                metaDataApk.manifestBytes,
                targetResId = RES_ID_VALUE,
                replacementResId = RES_ID_RESOURCE,
            )
        val metaDataDoc =
            BinaryManifestParser.parseDom(ByteArrayInputStream(metaDataWithResourceId))
        assertThat(
                (metaDataDoc.getElementsByTagName("manifest").item(0) as Element)
                    .attributes
                    .getNamedItem("package")
                    ?.nodeValue
            )
            .isEqualTo("com.example.metadataquirk")

        val propertyApk =
            Aapt2ManifestCompiler.compile(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.propertyquirk">
                    <application>
                        <property
                            android:name="$WFF_VERSION_PROPERTY"
                            android:value="1" />
                    </application>
                </manifest>
                """
                    .trimIndent()
            )
        val propertyWithMismatchedId =
            BinaryXmlMutator.patchResourceMapEntry(
                propertyApk.manifestBytes,
                targetResId = RES_ID_VALUE,
                replacementResId = RES_ID_RESOURCE,
            )
        val propertyError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(propertyWithMismatchedId))
            }
        assertThat(propertyError).hasMessageThat().contains("mismatches")

        val otherMetaDataApk =
            Aapt2ManifestCompiler.compile(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.othermetadataquirk">
                    <application>
                        <meta-data
                            android:name="com.example.other"
                            android:value="1" />
                    </application>
                </manifest>
                """
                    .trimIndent()
            )
        val otherMetaDataWithMismatchedId =
            BinaryXmlMutator.patchResourceMapEntry(
                otherMetaDataApk.manifestBytes,
                targetResId = RES_ID_VALUE,
                replacementResId = RES_ID_RESOURCE,
            )
        val otherMetaDataError =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(ByteArrayInputStream(otherMetaDataWithMismatchedId))
            }
        assertThat(otherMetaDataError).hasMessageThat().contains("mismatches")
    }

    @Test
    fun parseDom_allowsInputAtExactByteLimit() {
        val manifestBytes = Aapt2ManifestCompiler.minimalManifestBytes()
        val input = ByteArrayInputStream(manifestBytes)

        val doc = BinaryManifestParser.parseDom(input, maxBytes = manifestBytes.size)

        val manifestEl = doc.getElementsByTagName("manifest").item(0) as Element
        assertThat(manifestEl.attributes.getNamedItem("package")?.nodeValue)
            .isEqualTo("com.example.minimal")
    }

    @Test
    fun parseDom_rejectsInputExceedingByteLimit() {
        val manifestBytes = Aapt2ManifestCompiler.minimalManifestBytes()
        val oversizedInput = ByteArrayInputStream(manifestBytes)

        val error =
            assertThrows(IOException::class.java) {
                BinaryManifestParser.parseDom(oversizedInput, maxBytes = manifestBytes.size - 1)
            }

        assertThat(error).hasMessageThat().contains("exceeds maximum size")
    }

    @Test
    fun parseDom_rejectsNegativeMaxBytes() {
        val input = ByteArrayInputStream(ByteArray(0))

        assertThrows(IllegalArgumentException::class.java) {
            BinaryManifestParser.parseDom(input, maxBytes = -1)
        }
    }

    private fun readPropertiesMap(doc: Document): Map<String, String?> =
        (0 until doc.getElementsByTagName("property").length).associate { idx ->
            val el = doc.getElementsByTagName("property").item(idx) as Element
            val name = el.attributes.getNamedItemNS(ANDROID_NS, "name").nodeValue
            val value = el.attributes.getNamedItemNS(ANDROID_NS, "value")?.nodeValue
            name to value
        }

    private fun getResourceId(table: ResourceTableChunk, typeName: String, entryName: String): Int {
        for (pkg in table.packages) {
            for (typeChunk in pkg.typeChunks) {
                if (typeChunk.typeName != typeName) continue
                val entryId =
                    typeChunk.entries.entries.firstOrNull { it.value.key() == entryName }?.key
                        ?: continue
                return (pkg.id shl 24) or (typeChunk.id shl 16) or entryId
            }
        }
        error("Resource not found: $typeName/$entryName")
    }

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private const val WFF_VERSION_PROPERTY = "com.google.wear.watchface.format.version"
        private const val RES_ID_LABEL = 0x01010001
        private const val RES_ID_NAME = 0x01010003
        private const val RES_ID_HAS_CODE = 0x0101000c
        private const val RES_ID_VALUE = 0x01010024
        private const val RES_ID_RESOURCE = 0x01010025
        private const val RES_ID_MIN_SDK = 0x0101020c

        private val frameworkAttrManifestBytesSupplier = Suppliers.memoize {
            Aapt2ManifestCompiler.compile(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.resids">
                        <uses-sdk android:minSdkVersion="34" />
                        <application android:label="foo" android:hasCode="false" />
                    </manifest>
                    """
                        .trimIndent()
                )
                .manifestBytes
        }
    }
}
