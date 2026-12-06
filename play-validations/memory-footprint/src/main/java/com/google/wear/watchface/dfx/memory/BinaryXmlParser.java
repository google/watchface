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

package com.google.wear.watchface.dfx.memory;

import com.google.devrel.gmscore.tools.apk.arsc.Chunk;
import com.google.devrel.gmscore.tools.apk.arsc.ResourceFile;
import com.google.devrel.gmscore.tools.apk.arsc.ResourceValue;
import com.google.devrel.gmscore.tools.apk.arsc.XmlAttribute;
import com.google.devrel.gmscore.tools.apk.arsc.XmlCdataChunk;
import com.google.devrel.gmscore.tools.apk.arsc.XmlChunk;
import com.google.devrel.gmscore.tools.apk.arsc.XmlEndElementChunk;
import com.google.devrel.gmscore.tools.apk.arsc.XmlNamespaceEndChunk;
import com.google.devrel.gmscore.tools.apk.arsc.XmlNamespaceStartChunk;
import com.google.devrel.gmscore.tools.apk.arsc.XmlStartElementChunk;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Package-private binary Android XML (AXML) parser backed by {@code binary-resources} ({@link
 * ResourceFile} / {@link XmlChunk}).
 */
final class BinaryXmlParser {
    private static final String[] DIMENSION_UNITS = {"px", "dp", "sp", "pt", "in", "mm"};
    private static final int MAX_BINARY_XML_BYTES = 10 * 1024 * 1024;
    private static final int DEFAULT_MAX_ELEMENT_DEPTH = 1024;
    private static final int READ_BUFFER_SIZE = 8192;

    private BinaryXmlParser() {}

    static Document parseDom(InputStream inputStream)
            throws IOException, ParserConfigurationException {
        return parseDom(inputStream, MAX_BINARY_XML_BYTES, DEFAULT_MAX_ELEMENT_DEPTH);
    }

    static Document parseDom(InputStream inputStream, int maxElementDepth)
            throws IOException, ParserConfigurationException {
        return parseDom(inputStream, MAX_BINARY_XML_BYTES, maxElementDepth);
    }

    static Document parseDom(InputStream inputStream, int maxBytes, int maxElementDepth)
            throws IOException, ParserConfigurationException {
        byte[] bytes = readBoundedBytes(inputStream, maxBytes);
        if (bytes.length == 0) {
            throw new IOException("Binary XML input is empty");
        }

        final ResourceFile resourceFile;
        try {
            resourceFile = new ResourceFile(bytes);
        } catch (RuntimeException e) {
            throw new IOException("Failed to parse binary XML", e);
        }

        XmlChunk xmlChunk = null;
        for (Chunk chunk : resourceFile.getChunks()) {
            if (chunk instanceof XmlChunk) {
                xmlChunk = (XmlChunk) chunk;
                break;
            }
        }
        if (xmlChunk == null) {
            throw new IOException("No XML chunk found in binary XML");
        }

        Document document = XmlParsers.newEmptyDocument();
        Deque<Node> nodeStack = new ArrayDeque<>();
        nodeStack.push(document);
        Map<String, Deque<String>> namespacePrefixes = new HashMap<>();

        try {
            for (Chunk chunk : xmlChunk.getChunks().values()) {
                if (chunk instanceof XmlNamespaceStartChunk nsStart) {
                    namespacePrefixes
                            .computeIfAbsent(nsStart.getUri(), k -> new ArrayDeque<>())
                            .push(nsStart.getPrefix());
                } else if (chunk instanceof XmlNamespaceEndChunk nsEnd) {
                    Deque<String> prefixes = namespacePrefixes.get(nsEnd.getUri());
                    if (prefixes != null && !prefixes.isEmpty()) {
                        prefixes.pop();
                        if (prefixes.isEmpty()) {
                            namespacePrefixes.remove(nsEnd.getUri());
                        }
                    }
                } else if (chunk instanceof XmlStartElementChunk startElement) {
                    if (nodeStack.size() > maxElementDepth) {
                        throw new IOException(
                                "Binary XML exceeds maximum nesting depth of " + maxElementDepth);
                    }
                    Element element =
                            createElement(document, startElement, namespacePrefixes, xmlChunk);
                    nodeStack.peek().appendChild(element);
                    nodeStack.push(element);
                } else if (chunk instanceof XmlEndElementChunk) {
                    if (nodeStack.size() > 1) {
                        nodeStack.pop();
                    }
                } else if (chunk instanceof XmlCdataChunk cdata) {
                    if (nodeStack.size() > 1) {
                        nodeStack.peek().appendChild(document.createTextNode(cdata.getRawValue()));
                    }
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Failed to build DOM from binary XML", e);
        }

        if (document.getDocumentElement() == null) {
            throw new IOException("Binary XML did not contain a root element");
        }

        return document;
    }

    private static byte[] readBoundedBytes(InputStream inputStream, int maxBytes)
            throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        int totalRead = 0;
        int read;
        while ((read = inputStream.read(buffer)) != -1) {
            totalRead += read;
            if (totalRead > maxBytes) {
                throw new IOException(
                        "Binary XML exceeds maximum allowed size of " + maxBytes + " bytes");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static Element createElement(
            Document document,
            XmlStartElementChunk startElement,
            Map<String, Deque<String>> namespacePrefixes,
            XmlChunk xmlChunk) {
        String namespace = startElement.getNamespace();
        String name = startElement.getName();
        Element element =
                namespace.isEmpty()
                        ? document.createElement(name)
                        : document.createElementNS(
                                namespace, qualifiedName(namespacePrefixes, namespace, name));

        for (XmlAttribute attribute : startElement.getAttributes()) {
            String attrNamespace = attribute.namespace();
            String attrName = attribute.name();
            String attrValue = formatAttributeValue(attribute, xmlChunk);
            if (attrNamespace.isEmpty()) {
                element.setAttribute(attrName, attrValue);
            } else {
                element.setAttributeNS(
                        attrNamespace,
                        qualifiedName(namespacePrefixes, attrNamespace, attrName),
                        attrValue);
            }
        }
        return element;
    }

    private static String qualifiedName(
            Map<String, Deque<String>> namespacePrefixes, String namespaceUri, String localName) {
        Deque<String> prefixes = namespacePrefixes.get(namespaceUri);
        String prefix = prefixes != null ? prefixes.peek() : null;
        return (prefix != null && !prefix.isEmpty()) ? prefix + ":" + localName : localName;
    }

    static String formatAttributeValue(XmlAttribute attribute, XmlChunk xmlChunk) {
        ResourceValue typedValue = attribute.typedValue();
        int rawValueIndex = attribute.rawValueIndex();
        String rawValue = rawValueIndex != -1 ? attribute.rawValue() : null;
        if (typedValue.type() == ResourceValue.Type.STRING) {
            return rawValue != null ? rawValue : xmlChunk.getString(typedValue.data());
        }
        return formatTypedValue(typedValue, rawValue);
    }

    static String formatTypedValue(ResourceValue typedValue, String rawValue) {
        int data = typedValue.data();
        return switch (typedValue.type()) {
            case STRING -> rawValue != null ? rawValue : "";
            case REFERENCE, DYNAMIC_REFERENCE -> String.format(Locale.US, "@id/0x%08X", data);
            case ATTRIBUTE, DYNAMIC_ATTRIBUTE -> String.format(Locale.US, "?id/0x%08X", data);
            case INT_DEC, INT_HEX -> Integer.toString(data);
            case INT_BOOLEAN -> Boolean.toString(data != 0);
            case FLOAT -> Float.toString(Float.intBitsToFloat(data));
            case INT_COLOR_ARGB8, INT_COLOR_RGB8, INT_COLOR_ARGB4, INT_COLOR_RGB4 ->
                    String.format(Locale.US, "#%08X", data);
            case DIMENSION -> {
                int unitIndex = data & 0xFF;
                String unit = unitIndex < DIMENSION_UNITS.length ? DIMENSION_UNITS[unitIndex] : "";
                yield Integer.toString(data >> 8) + unit;
            }
            case FRACTION -> {
                double frac = (double) data / (double) Integer.MAX_VALUE;
                DecimalFormat df = new DecimalFormat("#.##%", new DecimalFormatSymbols(Locale.US));
                yield df.format(frac);
            }
            case NULL -> rawValue != null ? rawValue : "";
        };
    }
}
