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

package com.google.android.clockwork.wff.optimizer

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.xml.sax.SAXParseException

@RunWith(JUnit4::class)
class OptimizerTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun optimize_rejectsExternalEntityAndDoesNotExfiltrateFile() {
        val secretFile =
            tempFolder.newFile("secret.txt").apply { writeText("TOP_SECRET_TOKEN_12345") }
        val sourceDir = tempFolder.newFolder("watchface")
        copyTestResource(
            "partImageCropTest/res/drawable/a.png",
            File(sourceDir, "res/drawable/a.png")
        )
        val xmlFile =
            writeWatchFaceXml(
                sourceDir,
                """
                <?xml version="1.0" encoding="utf-8"?>
                <!DOCTYPE WatchFace [
                  <!ENTITY xxe SYSTEM "${secretFile.toURI()}">
                ]>
                <WatchFace clipShape="CIRCLE" height="450" width="450">
                  <Metadata key="leak" value="&xxe;"/>
                  <Scene backgroundColor="#ff000000">
                    <Group name="one" width="300" height="200" x="0" y="0">
                      <PartImage x="0" y="0" width="100" height="100">
                        <Image resource="a"/>
                      </PartImage>
                    </Group>
                  </Scene>
                </WatchFace>
                """
                    .trimIndent(),
            )

        assertThrows(SAXParseException::class.java) {
            Optimizer.optimize(xmlFile, Settings(sourceDir.absolutePath))
        }
        assertThat(xmlFile.readText()).doesNotContain("TOP_SECRET_TOKEN_12345")
    }

    @Test
    fun optimize_rejectsInternalEntityExpansion() {
        val sourceDir = tempFolder.newFolder("watchface")
        val xmlFile =
            writeWatchFaceXml(
                sourceDir,
                """
                <?xml version="1.0" encoding="utf-8"?>
                <!DOCTYPE WatchFace [
                  <!ENTITY a "aaaa">
                  <!ENTITY b "&a;&a;">
                ]>
                <WatchFace clipShape="CIRCLE" height="450" width="450">
                  <Metadata key="name" value="&b;"/>
                  <Scene backgroundColor="#ff000000"/>
                </WatchFace>
                """
                    .trimIndent(),
            )

        assertThrows(SAXParseException::class.java) {
            Optimizer.optimize(xmlFile, Settings(sourceDir.absolutePath))
        }
    }

    @Test
    fun optimize_rejectsExternalDtd() {
        val sourceDir = tempFolder.newFolder("watchface")
        val xmlFile =
            writeWatchFaceXml(
                sourceDir,
                """
                <?xml version="1.0" encoding="utf-8"?>
                <!DOCTYPE WatchFace SYSTEM "http://127.0.0.1:9/evil.dtd">
                <WatchFace clipShape="CIRCLE" height="450" width="450">
                  <Scene backgroundColor="#ff000000"/>
                </WatchFace>
                """
                    .trimIndent(),
            )

        assertThrows(SAXParseException::class.java) {
            Optimizer.optimize(xmlFile, Settings(sourceDir.absolutePath))
        }
    }

    @Test
    fun optimize_validWatchFace_optimizesAndWritesBackXml() {
        val sourceDir = tempFolder.newFolder("watchface")
        copyTestResource(
            "partImageCropTest/res/drawable/a.png",
            File(sourceDir, "res/drawable/a.png")
        )
        copyTestResource(
            "partImageCropTest/res/drawable/b.png",
            File(sourceDir, "res/drawable/b.png")
        )
        val xmlFile = File(sourceDir, "res/raw/watchface.xml")
        copyTestResource("partImageCropTest/res/raw/watchface.xml", xmlFile)

        Optimizer.optimize(xmlFile, Settings(sourceDir.absolutePath))

        val expectedXml = readTestResource("partImageCropTest/res/raw/watchface_expected.xml")
        assertThat(xmlFile.readText().trimEnd()).isEqualTo(expectedXml)
    }

    private fun writeWatchFaceXml(sourceDir: File, content: String): File =
        File(sourceDir, "res/raw/watchface.xml").apply {
            parentFile.mkdirs()
            writeText(content)
        }

    private fun copyTestResource(resourcePath: String, destination: File) {
        destination.parentFile.mkdirs()
        val stream =
            requireNotNull(this::class.java.classLoader.getResourceAsStream(resourcePath)) {
                "Missing test resource: $resourcePath"
            }
        stream.use { input -> destination.outputStream().use { output -> input.copyTo(output) } }
    }

    private fun readTestResource(resourcePath: String): String =
        requireNotNull(this::class.java.classLoader.getResource(resourcePath)) {
                "Missing test resource: $resourcePath"
            }
            .readText()
            .trimEnd()
}
