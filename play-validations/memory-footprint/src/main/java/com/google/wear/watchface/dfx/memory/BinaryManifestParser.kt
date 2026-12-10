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

import com.google.common.io.ByteStreams
import com.google.devrel.gmscore.tools.apk.arsc.ResourceFile
import com.google.devrel.gmscore.tools.apk.arsc.ResourceIdentifier
import com.google.devrel.gmscore.tools.apk.arsc.ResourceValue
import com.google.devrel.gmscore.tools.apk.arsc.XmlAttribute
import com.google.devrel.gmscore.tools.apk.arsc.XmlChunk
import com.google.devrel.gmscore.tools.apk.arsc.XmlEndElementChunk
import com.google.devrel.gmscore.tools.apk.arsc.XmlResourceMapChunk
import com.google.devrel.gmscore.tools.apk.arsc.XmlStartElementChunk
import java.io.IOException
import java.io.InputStream
import java.nio.BufferUnderflowException
import org.w3c.dom.DOMException
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Minimal binary `AndroidManifest.xml` parser backed by `binary-resources` ([ResourceFile]).
 *
 * Pre-validates raw binary XML framing and string-pool integrity via [BinaryXmlValidator], then
 * validates attribute resource IDs, attribute uniqueness, and nesting depth before building a
 * namespace-aware DOM [Document] that preserves all element tags while decoding only the manifest
 * attributes required for Watch Face Format validation and memory footprint evaluation
 * (`manifest/@package`, `uses-sdk/@android:minSdkVersion`, `uses-sdk/@android:targetSdkVersion`,
 * `property/@android:name`, `property/@android:value`, and `property/@android:resource`).
 */
object BinaryManifestParser {
    private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    private const val ANDROID_PREFIX = "android"
    private const val MAX_MANIFEST_BYTES = 10 * 1024 * 1024
    private const val MAX_ELEMENT_DEPTH = 128
    private const val RES_ID_NAME = 0x01010003
    private const val RES_ID_RESOURCE = 0x01010025
    private const val BUNDLETOOL_SPLITS_METADATA_NAME = "com.android.vending.splits"

    private val CANONICAL_ANDROID_ATTR_IDS =
        mapOf(
            0x0101020c to "minSdkVersion",
            0x01010270 to "targetSdkVersion",
            RES_ID_NAME to "name",
            0x01010024 to "value",
            RES_ID_RESOURCE to "resource",
        )
    private val CANONICAL_ANDROID_ATTR_NAMES =
        CANONICAL_ANDROID_ATTR_IDS.entries.associate { (id, name) -> name to id }
    private val USES_SDK_ANDROID_ATTRS = setOf("minSdkVersion", "targetSdkVersion")
    private val PROPERTY_ANDROID_ATTRS = setOf("name", "value", "resource")

    /**
     * Parses a binary `AndroidManifest.xml` stream into a namespace-aware DOM [Document], reading
     * at most [maxBytes] bytes (defaulting to [MAX_MANIFEST_BYTES]) and throwing an [IOException]
     * if the stream exceeds [maxBytes] or if the binary XML structure violates canonical container
     * or bounds checks.
     *
     * Leaves [inputStream] open.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun parseDom(inputStream: InputStream, maxBytes: Int = MAX_MANIFEST_BYTES): Document {
        require(maxBytes >= 0) { "maxBytes must be non-negative: $maxBytes" }
        val bytes = ByteStreams.toByteArray(BoundedInputStream(inputStream, maxBytes.toLong()))

        try {
            return parseXmlDocument(bytes)
        } catch (e: RuntimeException) {
            when (e) {
                is BufferUnderflowException,
                is IndexOutOfBoundsException,
                is IllegalArgumentException,
                is IllegalStateException,
                is NegativeArraySizeException,
                is NullPointerException,
                is DOMException ->
                    throw IOException("Malformed binary XML manifest: ${e.message}", e)
                else -> throw e
            }
        }
    }

    private fun parseXmlDocument(bytes: ByteArray): Document {
        BinaryXmlValidator.validate(bytes)
        val resourceFile = ResourceFile(bytes)
        val xmlChunk =
            resourceFile.chunks.singleOrNull() as? XmlChunk
                ?: throw IOException("Binary manifest does not contain a single XML chunk")
        val resourceMap =
            xmlChunk.chunks.values.filterIsInstance<XmlResourceMapChunk>().singleOrNull()

        val document = XmlParsers.newDocument()
        val stack = ArrayDeque<Node>().apply { addLast(document) }

        for (chunk in xmlChunk.chunks.values) {
            when (chunk) {
                is XmlStartElementChunk ->
                    handleStartElement(document, xmlChunk, resourceMap, chunk, stack)
                is XmlEndElementChunk -> handleEndElement(chunk, stack)
            }
        }

        if (document.documentElement == null || stack.size != 1) {
            throw IOException("Incomplete binary XML manifest")
        }
        return document
    }

    private fun handleStartElement(
        document: Document,
        xmlChunk: XmlChunk,
        resourceMap: XmlResourceMapChunk?,
        chunk: XmlStartElementChunk,
        stack: ArrayDeque<Node>,
    ) {
        if (stack.size == 1 && document.documentElement != null) {
            throw IOException("Binary manifest contains multiple root elements")
        }
        if (stack.size > MAX_ELEMENT_DEPTH) {
            throw IOException("Binary manifest exceeds maximum nesting depth of $MAX_ELEMENT_DEPTH")
        }
        if (chunk.name.isEmpty()) {
            throw IOException("Binary manifest contains element with empty name")
        }
        validateElementAttributes(xmlChunk, chunk, resourceMap)
        val element = createElement(document, chunk)
        copyManifestAttributes(xmlChunk, chunk, element)
        stack.last().appendChild(element)
        stack.addLast(element)
    }

    private fun handleEndElement(chunk: XmlEndElementChunk, stack: ArrayDeque<Node>) {
        if (stack.size <= 1) {
            throw IOException("Unexpected closing tag </${chunk.name}>")
        }
        val open = stack.removeLast() as Element
        val expectedNamespace = chunk.namespace.ifEmpty { null }
        if (open.localName != chunk.name || open.namespaceURI != expectedNamespace) {
            throw IOException("Mismatched closing tag </${chunk.name}> for <${open.localName}>")
        }
    }

    private fun validateElementAttributes(
        xmlChunk: XmlChunk,
        chunk: XmlStartElementChunk,
        resourceMap: XmlResourceMapChunk?,
    ) {
        val seenNames = mutableSetOf<Pair<String, String>>()
        val seenResIds = mutableSetOf<Int>()
        for (attr in chunk.attributes) {
            val attrName = attr.name()
            if (attrName.isEmpty()) {
                throw IOException("Attribute with empty name on <${chunk.name}>")
            }
            if (attr.namespace().isEmpty() && attr.namespaceIndex() != -1) {
                throw IOException(
                    "Attribute '$attrName' on <${chunk.name}> uses non-null index for empty namespace"
                )
            }
            val key = attr.namespace() to attrName
            if (!seenNames.add(key)) {
                throw IOException("Duplicate attribute '$attrName' on <${chunk.name}>")
            }

            val resId = resolveResourceId(resourceMap, attr.nameIndex())
            if (resId != null) {
                if (!seenResIds.add(resId)) {
                    throw IOException(
                        "Duplicate attribute resource ID 0x${resId.toString(16)} on <${chunk.name}>"
                    )
                }
                val canonicalName = CANONICAL_ANDROID_ATTR_IDS[resId]
                // Older bundletool versions injected <meta-data
                // android:name="com.android.vending.splits" .../> with attribute name "value"
                // paired with android.R.attr.resource (0x01010025) instead of
                // android.R.attr.value (0x01010024). Exempt only that exact pair.
                val isLegacyBundletoolSplitsValue =
                    resId == RES_ID_RESOURCE &&
                        attr.namespace() == ANDROID_NAMESPACE &&
                        attrName == "value" &&
                        isBundletoolSplitsMetaData(xmlChunk, chunk, resourceMap)
                if (
                    canonicalName != null &&
                        !isLegacyBundletoolSplitsValue &&
                        (attr.namespace() != ANDROID_NAMESPACE || attrName != canonicalName)
                ) {
                    throw IOException(
                        "Resource ID 0x${resId.toString(16)} mismatches " +
                            "${attr.namespace()}:$attrName on <${chunk.name}>"
                    )
                }
            }

            if (
                chunk.namespace.isEmpty() &&
                    chunk.name == "manifest" &&
                    attr.namespace().isEmpty() &&
                    attrName == "package" &&
                    attr.typedValue().type() != ResourceValue.Type.STRING
            ) {
                throw IOException("Attribute 'package' on <manifest> must have STRING type")
            }

            if (chunk.namespace.isEmpty() && attr.namespace() == ANDROID_NAMESPACE) {
                val requiresCanonicalId =
                    when (chunk.name) {
                        "uses-sdk" -> attrName in USES_SDK_ANDROID_ATTRS
                        "property" -> attrName in PROPERTY_ANDROID_ATTRS
                        else -> false
                    }
                if (
                    requiresCanonicalId && resId != CANONICAL_ANDROID_ATTR_NAMES.getValue(attrName)
                ) {
                    throw IOException(
                        "Attribute android:$attrName on <${chunk.name}> missing " +
                            "canonical resource ID"
                    )
                }
            }
        }
        if (
            chunk.namespace.isEmpty() &&
                chunk.name == "property" &&
                (ANDROID_NAMESPACE to "value") in seenNames &&
                (ANDROID_NAMESPACE to "resource") in seenNames
        ) {
            throw IOException(
                "Element <property> cannot specify both android:value and android:resource"
            )
        }
    }

    private fun isBundletoolSplitsMetaData(
        xmlChunk: XmlChunk,
        chunk: XmlStartElementChunk,
        resourceMap: XmlResourceMapChunk?,
    ): Boolean =
        chunk.namespace.isEmpty() &&
            chunk.name == "meta-data" &&
            chunk.attributes.any { attr ->
                attr.namespace() == ANDROID_NAMESPACE &&
                    attr.name() == "name" &&
                    resolveResourceId(resourceMap, attr.nameIndex()) == RES_ID_NAME &&
                    attr.typedValue().type() == ResourceValue.Type.STRING &&
                    xmlChunk.getString(attr.typedValue().data()) == BUNDLETOOL_SPLITS_METADATA_NAME
            }

    private fun resolveResourceId(resourceMap: XmlResourceMapChunk?, nameIndex: Int): Int? {
        if (resourceMap == null || !resourceMap.hasResourceId(nameIndex)) return null
        val id = resourceMap.getResourceId(nameIndex)
        val packed = ResourceIdentifier.asInt(id.packageId(), id.typeId(), id.entryId())
        return packed.takeIf { it != 0 }
    }

    private fun createElement(document: Document, chunk: XmlStartElementChunk): Element =
        if (chunk.namespace.isEmpty()) {
            document.createElementNS(null, chunk.name)
        } else {
            document.createElementNS(chunk.namespace, "ns:${chunk.name}")
        }

    private fun copyManifestAttributes(
        xmlChunk: XmlChunk,
        chunk: XmlStartElementChunk,
        element: Element,
    ) {
        if (chunk.namespace.isNotEmpty()) return
        when (chunk.name) {
            "manifest" ->
                copyAttributes(xmlChunk, chunk, element, namespace = "", prefix = null, "package")
            "uses-sdk" ->
                copyAttributes(
                    xmlChunk,
                    chunk,
                    element,
                    namespace = ANDROID_NAMESPACE,
                    prefix = ANDROID_PREFIX,
                    "minSdkVersion",
                    "targetSdkVersion",
                )
            "property" ->
                copyAttributes(
                    xmlChunk,
                    chunk,
                    element,
                    namespace = ANDROID_NAMESPACE,
                    prefix = ANDROID_PREFIX,
                    "name",
                    "value",
                    "resource",
                )
        }
    }

    private fun copyAttributes(
        xmlChunk: XmlChunk,
        chunk: XmlStartElementChunk,
        element: Element,
        namespace: String,
        prefix: String?,
        vararg attributeNames: String,
    ) {
        for (attr in chunk.attributes) {
            val attrName = attr.name()
            if (attr.namespace() != namespace || attrName !in attributeNames) continue
            val value = formatAttributeValue(xmlChunk, attr) ?: continue
            if (prefix == null) {
                element.setAttributeNS(null, attrName, value)
            } else {
                element.setAttributeNS(namespace, "$prefix:$attrName", value)
            }
        }
    }

    private fun formatAttributeValue(xmlChunk: XmlChunk, attr: XmlAttribute): String? {
        val typedValue = attr.typedValue()
        val type = typedValue.type()
        return when {
            type == ResourceValue.Type.NULL -> null
            type == ResourceValue.Type.STRING -> {
                val value = xmlChunk.getString(typedValue.data())
                if (attr.rawValueIndex() != -1 && attr.rawValue() != value) {
                    throw IOException(
                        "Attribute '${attr.name()}' raw value mismatches typed string value"
                    )
                }
                value
            }
            type == ResourceValue.Type.INT_DEC ||
                type == ResourceValue.Type.INT_HEX ||
                type == ResourceValue.Type.INT_COLOR_ARGB8 ||
                type == ResourceValue.Type.INT_COLOR_RGB8 ||
                type == ResourceValue.Type.INT_COLOR_ARGB4 ||
                type == ResourceValue.Type.INT_COLOR_RGB4 -> typedValue.data().toString()
            type == ResourceValue.Type.INT_BOOLEAN -> (typedValue.data() != 0).toString()
            type == ResourceValue.Type.FLOAT -> Float.fromBits(typedValue.data()).toString()
            type == ResourceValue.Type.REFERENCE || type == ResourceValue.Type.DYNAMIC_REFERENCE ->
                if (typedValue.data() == 0) {
                    null
                } else {
                    "@id/0x${typedValue.data().toUInt().toString(16).uppercase().padStart(8, '0')}"
                }
            else -> null
        }
    }
}
