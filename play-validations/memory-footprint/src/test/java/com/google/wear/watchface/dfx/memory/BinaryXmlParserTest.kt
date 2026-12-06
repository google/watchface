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
import com.google.devrel.gmscore.tools.apk.arsc.ResourceValue
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Path
import java.util.zip.ZipFile
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.w3c.dom.Element

@RunWith(JUnit4::class)
class BinaryXmlParserTest {

    @Test
    fun parseDom_debugApkManifest_parsesElementsAndAndroidNamespaceAttributes() {
        val doc = parseZipEntry(DEBUG_APK_PATH, "AndroidManifest.xml")

        assertThat(doc.documentElement.tagName).isEqualTo("manifest")
        assertThat(doc.documentElement.getAttribute("package")).isNotEmpty()

        val usesSdk = doc.getElementsByTagName("uses-sdk").item(0) as Element
        assertThat(usesSdk.getAttributeNS(ANDROID_NS, "minSdkVersion")).isEqualTo("33")
        assertThat(usesSdk.getAttributeNS(ANDROID_NS, "targetSdkVersion")).isEqualTo("33")
        assertThat(usesSdk.getAttribute("android:minSdkVersion")).isEqualTo("33")
        assertThat(usesSdk.getAttribute("android:targetSdkVersion")).isEqualTo("33")

        val properties = doc.getElementsByTagName("property")
        val wffProperty =
            (0 until properties.length)
                .map { properties.item(it) as Element }
                .firstOrNull {
                    it.getAttributeNS(ANDROID_NS, "name") ==
                        "com.google.wear.watchface.format.version"
                }
        assertThat(wffProperty).isNotNull()
        assertThat(wffProperty!!.getAttributeNS(ANDROID_NS, "value")).matches("@id/0x[0-9A-F]{8}")
    }

    @Test
    fun parseDom_releaseApkManifest_parsesValidDocument() {
        val doc = parseZipEntry(RELEASE_APK_PATH, "AndroidManifest.xml")

        assertThat(doc.documentElement.tagName).isEqualTo("manifest")
        val usesSdk = doc.getElementsByTagName("uses-sdk").item(0) as Element
        assertThat(usesSdk.getAttributeNS(ANDROID_NS, "minSdkVersion")).isEqualTo("33")
        assertThat(usesSdk.getAttributeNS(ANDROID_NS, "targetSdkVersion")).isEqualTo("33")
    }

    @Test
    fun formatTypedValue_formatsAllResourceValueTypes() {
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.STRING, 0),
                    "hello",
                )
            )
            .isEqualTo("hello")
        assertThat(
                BinaryXmlParser.formatTypedValue(resourceValue(ResourceValue.Type.STRING, 0), null)
            )
            .isEqualTo("")

        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.REFERENCE, 0x7f0a0001),
                    null,
                )
            )
            .isEqualTo("@id/0x7F0A0001")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.DYNAMIC_REFERENCE, 0x00000001),
                    null,
                )
            )
            .isEqualTo("@id/0x00000001")

        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.ATTRIBUTE, 0x01010001),
                    null,
                )
            )
            .isEqualTo("?id/0x01010001")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.DYNAMIC_ATTRIBUTE, 0x01010002),
                    null,
                )
            )
            .isEqualTo("?id/0x01010002")

        assertThat(
                BinaryXmlParser.formatTypedValue(resourceValue(ResourceValue.Type.INT_DEC, 33), null)
            )
            .isEqualTo("33")
        assertThat(
                BinaryXmlParser.formatTypedValue(resourceValue(ResourceValue.Type.INT_DEC, -5), null)
            )
            .isEqualTo("-5")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_HEX, 0x10),
                    null,
                )
            )
            .isEqualTo("16")

        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_BOOLEAN, 0),
                    null,
                )
            )
            .isEqualTo("false")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_BOOLEAN, 1),
                    null,
                )
            )
            .isEqualTo("true")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_BOOLEAN, -1),
                    null,
                )
            )
            .isEqualTo("true")

        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.FLOAT, java.lang.Float.floatToIntBits(1.5f)),
                    null,
                )
            )
            .isEqualTo("1.5")

        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_COLOR_ARGB8, 0xff112233.toInt()),
                    null,
                )
            )
            .isEqualTo("#FF112233")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_COLOR_RGB8, 0x00112233),
                    null,
                )
            )
            .isEqualTo("#00112233")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_COLOR_ARGB4, 0x00001234),
                    null,
                )
            )
            .isEqualTo("#00001234")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.INT_COLOR_RGB4, 0x00000123),
                    null,
                )
            )
            .isEqualTo("#00000123")

        val expectedUnits = listOf("px", "dp", "sp", "pt", "in", "mm")
        expectedUnits.forEachIndexed { unitIndex, unit ->
            assertThat(
                    BinaryXmlParser.formatTypedValue(
                        resourceValue(ResourceValue.Type.DIMENSION, (16 shl 8) or unitIndex),
                        null,
                    )
                )
                .isEqualTo("16$unit")
        }
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.DIMENSION, (16 shl 8) or 0x0F),
                    null,
                )
            )
            .isEqualTo("16")

        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.FRACTION, 0),
                    null,
                )
            )
            .isEqualTo("0%")
        assertThat(
                BinaryXmlParser.formatTypedValue(
                    resourceValue(ResourceValue.Type.FRACTION, Int.MAX_VALUE),
                    null,
                )
            )
            .isEqualTo("100%")

        assertThat(
                BinaryXmlParser.formatTypedValue(resourceValue(ResourceValue.Type.NULL, 0), "raw")
            )
            .isEqualTo("raw")
        assertThat(
                BinaryXmlParser.formatTypedValue(resourceValue(ResourceValue.Type.NULL, 0), null)
            )
            .isEqualTo("")
    }

    @Test
    fun parseDom_emptyInput_throwsIOException() {
        assertThrows(IOException::class.java) {
            BinaryXmlParser.parseDom(ByteArrayInputStream(ByteArray(0)))
        }
    }

    @Test
    fun parseDom_malformedBytes_throwsIOException() {
        val malformed = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        assertThrows(IOException::class.java) {
            BinaryXmlParser.parseDom(ByteArrayInputStream(malformed))
        }
    }

    @Test
    fun parseDom_nonXmlResourceFile_throwsIOException() {
        assertThrows(IOException::class.java) { parseZipEntry(RELEASE_APK_PATH, "resources.arsc") }
    }

    @Test
    fun parseDom_exceedsMaxBytes_throwsIOException() {
        val oversized = ByteArray(1025)
        val exception =
            assertThrows(IOException::class.java) {
                BinaryXmlParser.parseDom(ByteArrayInputStream(oversized), 1024, 10)
            }
        assertThat(exception).hasMessageThat().contains("exceeds maximum allowed size")
    }

    @Test
    fun parseDom_exceedsMaxElementDepth_throwsIOException() {
        val exception =
            assertThrows(IOException::class.java) {
                ZipFile(DEBUG_APK_PATH.toFile()).use { zip ->
                    zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use {
                        BinaryXmlParser.parseDom(it, 2)
                    }
                }
            }
        assertThat(exception).hasMessageThat().contains("exceeds maximum nesting depth of 2")
    }

    private fun resourceValue(type: ResourceValue.Type, data: Int): ResourceValue =
        ResourceValue.builder().size(ResourceValue.SIZE).type(type).data(data).build()

    private fun parseZipEntry(apkPath: Path, entryName: String) =
        ZipFile(apkPath.toFile()).use { zip ->
            zip.getInputStream(zip.getEntry(entryName)).use { BinaryXmlParser.parseDom(it) }
        }

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private val SAMPLE_WF_BASE_ARTIFACTS_PATH =
            Path.of("test-samples/sample-wf/build/outputs")
        private val DEBUG_APK_PATH =
            SAMPLE_WF_BASE_ARTIFACTS_PATH.resolve("apk/debug/sample-wf-debug.apk")
        private val RELEASE_APK_PATH =
            SAMPLE_WF_BASE_ARTIFACTS_PATH.resolve("apk/release/sample-wf-release.apk")
    }
}
