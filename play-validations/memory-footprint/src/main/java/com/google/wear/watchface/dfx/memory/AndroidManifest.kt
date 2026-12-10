package com.google.wear.watchface.dfx.memory

import com.android.aapt.Resources
import com.android.aapt.Resources.XmlNode
import com.google.common.io.ByteStreams
import com.google.devrel.gmscore.tools.apk.arsc.ResourceFile
import com.google.devrel.gmscore.tools.apk.arsc.ResourceTableChunk
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * Class that represents important properties of the AndroidManifest.xml file, for use in working
 * with watch face packages.
 */
class AndroidManifest private constructor(
    val wffVersion: Int,
    val minSdkVersion: Int,
    val targetSdkVersion: Int,
) {
    companion object {
        private const val ANDROID_MANIFEST_FILE_NAME = "AndroidManifest.xml"
        private const val RESOURCES_ARSC_FILE_NAME = "resources.arsc"
        private const val MAX_MOKKA_MANIFEST_BYTES = 10L * 1024L * 1024L
        private const val MAX_RESOURCES_BYTES = 300L * 1024L * 1024L
        private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        private const val DWF_PROPERTY_NAME = "com.google.wear.watchface.format.version"

        private fun Resources.XmlElement.getAndroidAttribute(attrName: String) =
            attributeList.firstOrNull { it.name == attrName && it.namespaceUri == "http://schemas.android.com/apk/res/android" }?.value

        private fun Resources.XmlElement.findChild(name: String): Resources.XmlElement? =
            childList.firstOrNull { it.element.name == name }?.element

        private fun Resources.XmlElement.findProperty(propertyName: String): Resources.XmlElement? =
            childList.asSequence()
                .filter { it.element.name == "property" }
                .map { it.element }
                .firstOrNull { it.getAndroidAttribute("name") == propertyName }

        @JvmStatic
        fun loadFromAab(zipFile: ZipFile): AndroidManifest {
            val baseManifestEntry = zipFile.entries().asSequence()
                .first { it.name.startsWith("base") && it.name.endsWith("AndroidManifest.xml") }
            val manifestXmlNode = zipFile.getInputStream(baseManifestEntry).use {
                XmlNode.parseFrom(it)
            }

            // Load resources.pb if present
            val resourcesEntry = zipFile.entries().asSequence()
                .firstOrNull { it.name.endsWith("resources.pb") }
            val resourceTable: Resources.ResourceTable? = resourcesEntry?.let { entry ->
                zipFile.getInputStream(entry).use { stream ->
                    Resources.ResourceTable.parseFrom(stream)
                }
            }

            val rootElement = manifestXmlNode.element
            val usesSdkNode = rootElement.findChild("uses-sdk")

            val minSdkStr = usesSdkNode?.getAndroidAttribute("minSdkVersion") ?: "1"
            val minSdk = AndroidResourceResolver.resolveProtoAttribute(resourceTable, minSdkStr).toIntOrNull() ?: 1

            val targetSdkStr = usesSdkNode?.getAndroidAttribute("targetSdkVersion") ?: minSdkStr
            val targetSdkVersion = AndroidResourceResolver.resolveProtoAttribute(resourceTable, targetSdkStr).toIntOrNull() ?: minSdk

            val wffVersionStr = rootElement.findChild("application")
                ?.findProperty(DWF_PROPERTY_NAME)
                ?.getAndroidAttribute("value")
                ?: throw java.lang.RuntimeException("Watch Face Manifest must specify format version")

            val resolvedWffVersion = AndroidResourceResolver.resolveProtoAttribute(resourceTable, wffVersionStr)
            val wffVersion = resolvedWffVersion.toIntOrNull()
                ?: throw NumberFormatException("Failed to parse wffVersion: '$resolvedWffVersion'")

            return AndroidManifest(
                wffVersion = wffVersion,
                minSdkVersion = minSdk,
                targetSdkVersion = targetSdkVersion
            )
        }

        @JvmStatic
        private fun loadFromBinaryXml(
            inputStream: InputStream,
            resourceTable: ResourceTableChunk? = null,
        ): AndroidManifest =
            loadFromDocument(BinaryManifestParser.parseDom(inputStream), resourceTable)

        @JvmStatic
        private fun loadFromPlainXml(bytes: ByteArray, resDir: Path? = null): AndroidManifest =
            loadFromDocument(XmlParsers.parseDocument(bytes), resDir = resDir)

        private fun getResolvedAttribute(
            element: Element?,
            attributeName: String,
            resourceTable: ResourceTableChunk?,
            resDir: Path?,
        ): String? {
            val rawValue = element?.androidAttributeValue(attributeName) ?: return null
            return AndroidResourceResolver.resolveAttributeValue(rawValue, resourceTable, resDir)
        }

        @JvmStatic
        internal fun loadFromDocument(
            doc: Document,
            resourceTable: ResourceTableChunk? = null,
            resDir: Path? = null,
        ): AndroidManifest {
            val (usesSdkElement, wffVersionProperty) = validateUniqueManifestHierarchy(doc)
            val minSdk =
                getResolvedAttribute(usesSdkElement, "minSdkVersion", resourceTable, resDir)
                    ?.toIntOrNull() ?: 1
            val targetSdk =
                getResolvedAttribute(usesSdkElement, "targetSdkVersion", resourceTable, resDir)
                    ?.toIntOrNull() ?: minSdk
            val resolvedWffVersion =
                getResolvedAttribute(wffVersionProperty, "value", resourceTable, resDir)
            val wffVersion =
                resolvedWffVersion?.toIntOrNull()
                    ?: throw NumberFormatException(
                        "Failed to parse wffVersion: '$resolvedWffVersion'"
                    )
            return AndroidManifest(wffVersion, minSdk, targetSdk)
        }

        @JvmStatic
        fun loadFromApk(zipFile: ZipFile): AndroidManifest {
            var manifestEntry: ZipEntry? = null
            var resourcesEntry: ZipEntry? = null
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                when (entry.name) {
                    ANDROID_MANIFEST_FILE_NAME -> {
                        if (manifestEntry != null) {
                            throw IOException("Duplicate $ANDROID_MANIFEST_FILE_NAME entry")
                        }
                        manifestEntry = entry
                    }
                    RESOURCES_ARSC_FILE_NAME -> {
                        if (resourcesEntry != null) {
                            throw IOException("Duplicate $RESOURCES_ARSC_FILE_NAME entry")
                        }
                        resourcesEntry = entry
                    }
                }
            }
            val resolvedManifestEntry =
                manifestEntry ?: throw IOException("Android Manifest not found")

            val resourceTable = resourcesEntry?.let { entry ->
                if (entry.size > MAX_RESOURCES_BYTES) {
                    throw IOException(
                        "$RESOURCES_ARSC_FILE_NAME exceeds maximum size of $MAX_RESOURCES_BYTES bytes"
                    )
                }
                checkNotNull(zipFile.getInputStream(entry)) {
                    "Failed to open ${entry.name}"
                }.use { stream ->
                    AndroidResourceLoader.loadResourceTable(
                        BoundedInputStream(stream, MAX_RESOURCES_BYTES)
                    )
                }
            }
            return checkNotNull(zipFile.getInputStream(resolvedManifestEntry)) {
                    "Failed to open ${resolvedManifestEntry.name}"
                }
                .use { inputStream -> loadFromBinaryXml(inputStream, resourceTable) }
        }

        @JvmStatic
        fun loadFromAabDirectory(aabPath: Path): AndroidManifest? {
            val childrenFiles = aabPath.toFile().walk()
            val manifestFile =
                childrenFiles.firstOrNull { p -> p.toPath().endsWith(ANDROID_MANIFEST_FILE_NAME) }
                    ?: return null
            val resDir = manifestFile.toPath().parent.parent.resolve("res")
            return loadFromPlainXml(manifestFile.readBytes(), resDir)
        }

        @JvmStatic
        fun loadFromMokkaZip(baseSplitZipStream: ZipInputStream): AndroidManifest {
            var manifestBytes: ByteArray? = null
            var resourcesBytes: ByteArray? = null
            var entry = baseSplitZipStream.nextEntry
            while (entry != null) {
                when (entry.name) {
                    ANDROID_MANIFEST_FILE_NAME -> {
                        if (manifestBytes != null) {
                            throw IOException("Duplicate $ANDROID_MANIFEST_FILE_NAME entry")
                        }
                        manifestBytes = ByteStreams.toByteArray(
                            BoundedInputStream(baseSplitZipStream, MAX_MOKKA_MANIFEST_BYTES)
                        )
                    }
                    RESOURCES_ARSC_FILE_NAME -> {
                        if (resourcesBytes != null) {
                            throw IOException("Duplicate $RESOURCES_ARSC_FILE_NAME entry")
                        }
                        resourcesBytes = ByteStreams.toByteArray(
                            BoundedInputStream(baseSplitZipStream, MAX_RESOURCES_BYTES)
                        )
                    }
                }
                entry = baseSplitZipStream.nextEntry
            }
            if (manifestBytes == null) {
                throw java.lang.RuntimeException("Android Manifest not found")
            }
            val resourceTable = resourcesBytes?.let { bytes -> loadResourceTable(bytes) }
            return loadFromBinaryXml(ByteArrayInputStream(manifestBytes), resourceTable)
        }

        private fun loadResourceTable(bytes: ByteArray): ResourceTableChunk =
            ResourceFile(bytes).chunks.firstOrNull() as? ResourceTableChunk
                ?: throw IOException("no res table chunk")

        private fun validateUniqueManifestHierarchy(doc: Document): Pair<Element?, Element?> {
            val manifest = doc.manifestElement() ?: return null to null
            val usesSdks = manifest.directChildElements("uses-sdk")
            require(usesSdks.size <= 1) {
                "Manifest must not contain multiple <uses-sdk> elements"
            }
            val applications = manifest.directChildElements("application")
            require(applications.size <= 1) {
                "Manifest must not contain multiple <application> elements"
            }
            val application =
                applications.singleOrNull() ?: return usesSdks.singleOrNull() to null
            val wffVersionProps =
                application.directChildElements("property").filter { element ->
                    element.androidAttributeValue("name") == DWF_PROPERTY_NAME
                }
            require(wffVersionProps.size <= 1) {
                "Manifest must not contain duplicate $DWF_PROPERTY_NAME properties"
            }
            return usesSdks.singleOrNull() to wffVersionProps.singleOrNull()
        }

        private fun Element.androidAttributeValue(attributeName: String): String? =
            attributes?.getNamedItemNS(ANDROID_NAMESPACE, attributeName)?.nodeValue

        private fun Document.manifestElement(): Element? {
            var child = firstChild
            while (child != null) {
                if (child is Element) {
                    return child.takeIf {
                        it.namespaceURI == null && (it.localName ?: it.tagName) == "manifest"
                    }
                }
                child = child.nextSibling
            }
            return null
        }

        private fun Element.directChildElements(tagName: String): List<Element> = buildList {
            var child = firstChild
            while (child != null) {
                if (
                    child is Element &&
                        child.namespaceURI == null &&
                        (child.localName ?: child.tagName) == tagName
                ) {
                    add(child)
                }
                child = child.nextSibling
            }
        }
    }
}