package com.retail.vector.service;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

public class XmlChunker {

    private final int segmentThreshold;
    private final int charThreshold;

    public XmlChunker() {
        this(5, 1800);
    }

    public XmlChunker(@Value("${qdrant.payload.chunk-segment-threshold}") int segmentThreshold,
                     @Value("${qdrant.payload.chunk-char-threshold}") int charThreshold) {
        this.segmentThreshold = segmentThreshold;
        this.charThreshold = charThreshold;
    }

    /**
     * Default method splitting into 2 chunks.
     */
    public List<String> splitXmlChunks(String xml) {
        return splitXmlChunks(xml, 2);
    }

    /**
     * Unified method where targetChunks decides how many chunks to create
     * while guaranteeing zero tags, attributes, or child nodes are missed or dropped.
     */
    public List<String> splitXmlChunks(String xml, int targetChunks) {
        try {
            DocumentBuilder builder = newSecureDocumentBuilder();
            Document document = builder.parse(new InputSource(new StringReader(xml)));

            Element root = document.getDocumentElement();
            return chunkElementSafely(root, targetChunks);
        } catch (Exception e) {
            return splitRawXmlSafely(xml, targetChunks);
        }
    }

    public List<String> splitTextChunks(String text, int chunkSize) {
        List<String> chunks = new ArrayList<>();
        for (int offset = 0; offset < text.length(); offset += chunkSize) {
            int end = Math.min(offset + chunkSize, text.length());
            chunks.add(text.substring(offset, end));
        }
        return chunks;
    }

    /**
     * Creates a DocumentBuilder with secure processing enabled and external
     * entity resolution / DOCTYPE declarations disabled to prevent XXE attacks.
     */
    private static DocumentBuilder newSecureDocumentBuilder() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder();
    }

    private List<String> chunkElementSafely(Element element, int targetChunks) throws Exception {
        List<Element> elementChunks = chunkElementVariants(element, targetChunks);
        List<String> chunks = new ArrayList<>(elementChunks.size());
        for (Element elementChunk : elementChunks) {
            chunks.add(serializeNode(elementChunk));
        }
        return chunks;
    }

    private List<Element> chunkElementVariants(Element element, int targetChunks) throws Exception {
        List<Node> childNodes = getChildNodes(element);
        if (childNodes.isEmpty() || targetChunks <= 1) {
            return List.of(cloneElement(element));
        }

        List<List<Node>> groups = childNodes.size() > targetChunks
                ? partitionNodesEvenly(childNodes, targetChunks)
                : List.of(childNodes);
        List<Element> chunks = new ArrayList<>();

        for (List<Node> group : groups) {
            Element wrappedElement = createWrappedElement(element, group);
            chunks.addAll(expandOversizedChildren(wrappedElement, targetChunks));
        }

        return chunks;
    }

    private List<Element> expandOversizedChildren(Element element, int targetChunks) throws Exception {
        List<Element> variants = new ArrayList<>(List.of(element));
        List<Node> childNodes = getChildNodes(element);
        int textChunkSize = Math.max(1, charThreshold);

        for (int childIndex = 0; childIndex < childNodes.size(); childIndex++) {
            Node child = childNodes.get(childIndex);
            List<Node> replacements = new ArrayList<>();

            if (child.getNodeType() == Node.TEXT_NODE && child.getNodeValue().length() > textChunkSize) {
                for (String textChunk : splitTextChunks(child.getNodeValue(), textChunkSize)) {
                    replacements.add(element.getOwnerDocument().createTextNode(textChunk));
                }
            } else if (child.getNodeType() == Node.ELEMENT_NODE) {
                List<Element> nestedChunks = chunkElementVariants((Element) child, targetChunks);
                if (nestedChunks.size() > 1) {
                    replacements.addAll(nestedChunks);
                }
            }

            if (replacements.size() <= 1) {
                continue;
            }

            List<Element> expandedVariants = new ArrayList<>();
            for (Element variant : variants) {
                for (Node replacement : replacements) {
                    Element expanded = cloneElement(variant);
                    Node existingChild = expanded.getChildNodes().item(childIndex);
                    Node importedReplacement = replacement.getNodeType() == Node.ELEMENT_NODE
                            ? expanded.getOwnerDocument().importNode(replacement, true)
                            : expanded.getOwnerDocument().createTextNode(replacement.getNodeValue());
                    expanded.replaceChild(importedReplacement, existingChild);
                    expandedVariants.add(expanded);
                }
            }
            variants = expandedVariants;
        }

        return variants;
    }

    private List<Node> getChildNodes(Element element) {
        List<Node> childNodes = new ArrayList<>();
        NodeList nodeList = element.getChildNodes();
        for (int i = 0; i < nodeList.getLength(); i++) {
            childNodes.add(nodeList.item(i));
        }
        return childNodes;
    }

    private Element cloneElement(Element element) throws Exception {
        Document document = newSecureDocumentBuilder().newDocument();
        Element clone = (Element) document.importNode(element, true);
        document.appendChild(clone);
        return clone;
    }

    private Element createWrappedElement(Element root, List<Node> childNodes) throws Exception {
        Document document = newSecureDocumentBuilder().newDocument();
        Element wrappedRoot = document.createElementNS(root.getNamespaceURI(), root.getNodeName());
        copyAttributes(root, wrappedRoot);
        document.appendChild(wrappedRoot);

        for (Node child : childNodes) {
            wrappedRoot.appendChild(document.importNode(child, true));
        }

        return wrappedRoot;
    }

    private List<List<Node>> partitionNodesEvenly(List<Node> nodes, int targetChunks) {
        List<List<Node>> groups = new ArrayList<>();
        int totalNodes = nodes.size();

        int actualChunks = Math.min(targetChunks, totalNodes);
        int baseSize = totalNodes / actualChunks;
        int remainder = totalNodes % actualChunks;

        int currentIndex = 0;
        for (int i = 0; i < actualChunks; i++) {
            int currentChunkSize = baseSize + (i < remainder ? 1 : 0);
            List<Node> group = new ArrayList<>();
            for (int j = 0; j < currentChunkSize; j++) {
                group.add(nodes.get(currentIndex++));
            }
            groups.add(group);
        }

        return groups;
    }

    private String serializeNode(Node node) throws TransformerException {
        Transformer transformer = TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
        StringWriter writer = new StringWriter();
        transformer.transform(new DOMSource(node), new StreamResult(writer));
        return writer.toString();
    }

    private void copyAttributes(Element source, Element target) {
        NamedNodeMap attrs = source.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Node attr = attrs.item(i);
            if (attr.getNamespaceURI() != null) {
                target.setAttributeNS(attr.getNamespaceURI(), attr.getNodeName(), attr.getNodeValue());
            } else {
                target.setAttribute(attr.getNodeName(), attr.getNodeValue());
            }
        }
    }

    private List<String> splitRawXmlSafely(String xml, int targetChunks) {
        List<String> segments = splitXmlSegments(xml);
        if (segments.size() <= targetChunks) {
            return List.of(xml);
        }

        List<List<String>> partitionedSegments = new ArrayList<>();
        int totalSegments = segments.size();
        int baseSize = totalSegments / targetChunks;
        int remainder = totalSegments % targetChunks;

        int currentIndex = 0;
        for (int i = 0; i < targetChunks; i++) {
            int currentSize = baseSize + (i < remainder ? 1 : 0);
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < currentSize; j++) {
                sb.append(segments.get(currentIndex++));
            }
            partitionedSegments.add(List.of(sb.toString()));
        }

        List<String> result = new ArrayList<>();
        for (List<String> group : partitionedSegments) {
            result.add(String.join("", group));
        }
        return result;
    }

    private List<String> splitXmlSegments(String xml) {
        List<String> segments = new ArrayList<>();
        int start = 0;

        for (int i = 0; i < xml.length(); i++) {
            if (xml.charAt(i) == '>') {
                segments.add(xml.substring(start, i + 1));
                start = i + 1;
            }
        }

        if (start < xml.length()) {
            segments.add(xml.substring(start));
        }

        return segments;
    }
}