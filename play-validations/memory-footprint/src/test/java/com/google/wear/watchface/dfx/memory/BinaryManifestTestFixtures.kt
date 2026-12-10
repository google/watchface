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
import com.google.devrel.gmscore.tools.apk.arsc.Chunk
import com.google.devrel.gmscore.tools.apk.arsc.ResourceFile
import com.google.devrel.gmscore.tools.apk.arsc.ResourceValue
import com.google.devrel.gmscore.tools.apk.arsc.StringPoolChunk
import com.google.devrel.gmscore.tools.apk.arsc.XmlChunk
import com.google.devrel.gmscore.tools.apk.arsc.XmlStartElementChunk
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.zip.ZipFile

internal class CompiledApk(val manifestBytes: ByteArray, val resourceTableBytes: ByteArray?)

internal object Aapt2ManifestCompiler {
    private data class Toolchain(val aapt2: Path, val androidJar: Path)

    private val toolchain: Toolchain by lazy { resolveToolchain() }

    private val minimalManifestBytesSupplier = Suppliers.memoize {
        compile(
                manifestXml =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="com.example.minimal">
                        <application />
                    </manifest>
                    """
                        .trimIndent()
            )
            .manifestBytes
    }

    fun minimalManifestBytes(): ByteArray = minimalManifestBytesSupplier.get().copyOf()

    fun compile(
        manifestXml: String,
        resources: Map<String, String> = emptyMap(),
        keepRawValues: Boolean = false,
    ): CompiledApk {
        val (aapt2, androidJar) = toolchain
        val tempDir = Files.createTempDirectory("binary-manifest-test-")
        try {
            val manifestFile = tempDir.resolve("AndroidManifest.xml")
            Files.writeString(manifestFile, manifestXml)

            val compiledResZip =
                if (resources.isNotEmpty()) {
                    val resDir = tempDir.resolve("res")
                    for ((relPath, content) in resources) {
                        val target = resDir.resolve(relPath)
                        Files.createDirectories(target.parent)
                        Files.writeString(target, content)
                    }
                    val resZip = tempDir.resolve("compiled-res.zip")
                    runCommand(
                        aapt2.toString(),
                        "compile",
                        "--dir",
                        resDir.toString(),
                        "-o",
                        resZip.toString(),
                    )
                    resZip
                } else {
                    null
                }

            val outApk = tempDir.resolve("out.apk")
            val linkCmd = buildList {
                add(aapt2.toString())
                add("link")
                add("-o")
                add(outApk.toString())
                add("-I")
                add(androidJar.toString())
                add("--manifest")
                add(manifestFile.toString())
                if (keepRawValues) {
                    add("--keep-raw-values")
                }
                if (compiledResZip != null) {
                    add(compiledResZip.toString())
                }
            }
            runCommand(*linkCmd.toTypedArray())

            return ZipFile(outApk.toFile()).use { zip ->
                val manifestEntry =
                    zip.getEntry("AndroidManifest.xml")
                        ?: error("Compiled APK missing AndroidManifest.xml")
                val manifestBytes = zip.getInputStream(manifestEntry).use { it.readBytes() }
                val arscBytes =
                    zip.getEntry("resources.arsc")?.let { entry ->
                        zip.getInputStream(entry).use { it.readBytes() }
                    }
                CompiledApk(manifestBytes, arscBytes)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun resolveToolchain(): Toolchain {
        val explicitAapt2 = System.getProperty("aapt2.path")?.let { Path.of(it) }
        val explicitAndroidJar = System.getProperty("android.jar.path")?.let { Path.of(it) }
        if (
            explicitAapt2 != null &&
                Files.isRegularFile(explicitAapt2) &&
                explicitAndroidJar != null &&
                Files.isRegularFile(explicitAndroidJar)
        ) {
            return Toolchain(explicitAapt2, explicitAndroidJar)
        }

        val sdkRoot = resolveSdkRoot()
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val aapt2Name = if (isWindows) "aapt2.exe" else "aapt2"

        val aapt2 =
            if (explicitAapt2 != null && Files.isRegularFile(explicitAapt2)) {
                explicitAapt2
            } else {
                findHighestVersionedFile(sdkRoot.resolve("build-tools"), aapt2Name) { name ->
                    parseVersionKey(name)
                }
            }

        val androidJar =
            if (explicitAndroidJar != null && Files.isRegularFile(explicitAndroidJar)) {
                explicitAndroidJar
            } else {
                val platformRegex = Regex("^android-(\\d+)$")
                findHighestVersionedFile(sdkRoot.resolve("platforms"), "android.jar") { name ->
                    platformRegex.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()?.let {
                        listOf(it)
                    }
                }
            }

        return Toolchain(aapt2, androidJar)
    }

    private fun resolveSdkRoot(): Path {
        for (envName in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            val envSdk = System.getenv(envName)
            if (!envSdk.isNullOrBlank()) {
                val path = Path.of(envSdk)
                if (Files.isDirectory(path)) return path
            }
        }

        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null) {
            val localProps = dir.resolve("local.properties")
            if (Files.isRegularFile(localProps)) {
                val props = Properties()
                Files.newInputStream(localProps).use { props.load(it) }
                val sdkDir = props.getProperty("sdk.dir")
                if (!sdkDir.isNullOrBlank()) {
                    val path = Path.of(sdkDir)
                    if (Files.isDirectory(path)) return path
                }
            }
            dir = dir.parent
        }
        error(
            "Android SDK not found; set ANDROID_HOME/ANDROID_SDK_ROOT or " +
                "aapt2.path/android.jar.path"
        )
    }

    private fun findHighestVersionedFile(
        parentDir: Path,
        relativeFile: String,
        versionParser: (String) -> List<Int>?,
    ): Path {
        check(Files.isDirectory(parentDir)) { "Missing Android SDK directory: $parentDir" }
        return Files.list(parentDir).use { entries ->
            entries
                .toList()
                .filter { Files.isDirectory(it) }
                .mapNotNull { dir ->
                    val candidate = dir.resolve(relativeFile)
                    val key = versionParser(dir.fileName.toString())
                    if (key != null && Files.isRegularFile(candidate)) key to candidate else null
                }
                .maxWithOrNull(compareByVersionKey())
                ?.second ?: error("Could not locate $relativeFile under $parentDir")
        }
    }

    private fun parseVersionKey(name: String): List<Int>? =
        name.split('.').map { it.toIntOrNull() ?: return null }

    private fun compareByVersionKey(): Comparator<Pair<List<Int>, Path>> =
        Comparator { (a, _), (b, _) ->
            val len = maxOf(a.size, b.size)
            for (i in 0 until len) {
                val cmp = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
                if (cmp != 0) return@Comparator cmp
            }
            0
        }

    private fun runCommand(vararg command: String) {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        check(exitCode == 0) {
            "Command failed (exit $exitCode): ${command.joinToString(" ")}\n$output"
        }
    }
}

internal object BinaryXmlMutator {
    private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    private const val ATTR_SIZE = 20

    class RawChunk(val offset: Int, val type: Int, val bytes: ByteArray) {
        fun isType(chunkType: Chunk.Type): Boolean = type == (chunkType.code().toInt() and 0xFFFF)

        fun withBytes(newBytes: ByteArray): RawChunk = RawChunk(offset, type, newBytes)
    }

    fun splitChunks(binaryXml: ByteArray): List<RawChunk> {
        val buf = ByteBuffer.wrap(binaryXml).order(ByteOrder.LITTLE_ENDIAN)
        return buildList {
            var pos = 8
            while (pos < binaryXml.size) {
                val type = buf.getShort(pos).toInt() and 0xFFFF
                val size = buf.getInt(pos + 4)
                check(size >= 8 && pos + size <= binaryXml.size) {
                    "Invalid chunk size $size at offset $pos"
                }
                add(RawChunk(pos, type, binaryXml.copyOfRange(pos, pos + size)))
                pos += size
            }
        }
    }

    fun assembleXml(chunks: List<RawChunk>): ByteArray {
        val totalSize = 8 + chunks.sumOf { it.bytes.size }
        val out = ByteArrayOutputStream(totalSize)
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(Chunk.Type.XML.code())
        header.putShort(8.toShort())
        header.putInt(totalSize)
        out.write(header.array())
        for (chunk in chunks) {
            out.write(chunk.bytes)
        }
        return out.toByteArray()
    }

    fun buildChunk(
        type: Int,
        headerSize: Int = 8,
        payload: ByteArray = ByteArray(0),
        totalSize: Int = headerSize + payload.size,
    ): ByteArray {
        val out = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(type.toShort())
        out.putShort(headerSize.toShort())
        out.putInt(totalSize)
        out.put(payload)
        return out.array()
    }

    private fun findStringIndex(binaryXml: ByteArray, value: String): Int {
        val stringPool =
            findXmlChunk(binaryXml).chunks.values.filterIsInstance<StringPoolChunk>().first()
        return (0 until stringPool.stringCount).firstOrNull { stringPool.getString(it) == value }
            ?: error("String '$value' not found in string pool")
    }

    fun patchPropertyValueAttribute(
        binaryXml: ByteArray,
        propertyName: String,
        newType: ResourceValue.Type? = null,
        newData: Int? = null,
        newRawValueString: String? = null,
    ): ByteArray {
        val xmlChunk = findXmlChunk(binaryXml)
        var targetOffset = -1
        var valueAttrIdx = -1
        for ((offset, chunk) in xmlChunk.chunks) {
            if (chunk !is XmlStartElementChunk || chunk.name != "property") continue
            val nameAttr =
                chunk.attributes.firstOrNull {
                    it.namespace() == ANDROID_NAMESPACE && it.name() == "name"
                } ?: continue
            val attrNameVal =
                if (nameAttr.typedValue().type() == ResourceValue.Type.STRING) {
                    xmlChunk.getString(nameAttr.typedValue().data())
                } else {
                    nameAttr.rawValue()
                }
            if (attrNameVal == propertyName) {
                targetOffset = offset
                valueAttrIdx =
                    chunk.attributes.indexOfFirst {
                        it.namespace() == ANDROID_NAMESPACE && it.name() == "value"
                    }
                break
            }
        }
        check(targetOffset >= 0 && valueAttrIdx >= 0) {
            "Property '$propertyName' with android:value not found"
        }

        val chunks = splitChunks(binaryXml).toMutableList()
        val chunkIdx = chunks.indexOfFirst { it.offset == targetOffset }
        check(chunkIdx >= 0) { "Chunk at offset $targetOffset not found" }

        val chunkBytes = chunks[chunkIdx].bytes.copyOf()
        val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = buf.getShort(2).toInt() and 0xFFFF
        val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
        val attrOffset = headerSize + attrStart + valueAttrIdx * ATTR_SIZE
        if (newRawValueString != null) {
            buf.putInt(attrOffset + 8, findStringIndex(binaryXml, newRawValueString))
        }
        val code = newType?.code()
        if (code != null) {
            buf.put(attrOffset + 15, code)
        }
        if (newData != null) {
            buf.putInt(attrOffset + 16, newData)
        }
        chunks[chunkIdx] = chunks[chunkIdx].withBytes(chunkBytes)
        return assembleXml(chunks)
    }

    fun patchElementChunk(
        binaryXml: ByteArray,
        elementName: String,
        mutator: (ByteArray) -> ByteArray,
    ): ByteArray {
        val xmlChunk = findXmlChunk(binaryXml)
        val targetOffset =
            xmlChunk.chunks.entries
                .firstOrNull { (_, c) -> c is XmlStartElementChunk && c.name == elementName }
                ?.key ?: error("Element <$elementName> not found")
        val chunks = splitChunks(binaryXml).toMutableList()
        val idx = chunks.indexOfFirst { it.offset == targetOffset }
        check(idx >= 0) { "Chunk at offset $targetOffset not found" }
        chunks[idx] = chunks[idx].withBytes(mutator(chunks[idx].bytes.copyOf()))
        return assembleXml(chunks)
    }

    fun patchResourceMapEntry(
        binaryXml: ByteArray,
        targetResId: Int,
        replacementResId: Int = 0,
    ): ByteArray {
        val chunks = splitChunks(binaryXml).toMutableList()
        val idx = chunks.indexOfFirst { it.isType(Chunk.Type.XML_RESOURCE_MAP) }
        check(idx >= 0) { "XmlResourceMapChunk not found" }
        val bytes = chunks[idx].bytes.copyOf()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = buf.getShort(2).toInt() and 0xFFFF
        var updated = false
        for (pos in headerSize until bytes.size step 4) {
            if (buf.getInt(pos) == targetResId) {
                buf.putInt(pos, replacementResId)
                updated = true
            }
        }
        check(updated) { "Resource ID 0x${targetResId.toString(16)} not found in resource map" }
        chunks[idx] = chunks[idx].withBytes(bytes)
        return assembleXml(chunks)
    }

    fun duplicateFirstAttribute(chunkBytes: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = buf.getShort(2).toInt() and 0xFFFF
        val origSize = buf.getInt(4)
        val attrStart = buf.getShort(headerSize + 8).toInt() and 0xFFFF
        val attrCount = buf.getShort(headerSize + 12).toInt() and 0xFFFF
        check(attrCount >= 1) { "Expected at least 1 attribute" }
        val firstAttrOffset = headerSize + attrStart
        val newBytes = ByteArray(origSize + ATTR_SIZE)
        System.arraycopy(chunkBytes, 0, newBytes, 0, origSize)
        System.arraycopy(chunkBytes, firstAttrOffset, newBytes, origSize, ATTR_SIZE)
        val outBuf = ByteBuffer.wrap(newBytes).order(ByteOrder.LITTLE_ENDIAN)
        outBuf.putInt(4, newBytes.size)
        outBuf.putShort(headerSize + 12, (attrCount + 1).toShort())
        return newBytes
    }

    private fun findXmlChunk(binaryXml: ByteArray): XmlChunk =
        ResourceFile(binaryXml).chunks.filterIsInstance<XmlChunk>().firstOrNull()
            ?: error("Binary XML missing XmlChunk")
}
