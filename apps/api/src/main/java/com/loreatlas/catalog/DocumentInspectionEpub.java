package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentInspector.*;
import static javax.xml.stream.XMLStreamConstants.*;

import java.io.*;
import java.net.URI;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.stream.*;

/** Parse container, package and ordered spine with a non-resolving XML reader. */
final class DocumentInspectionEpub {
    private static final Set<String> BLOCKS = Set.of("p", "div", "section", "article", "header", "footer", "aside",
        "blockquote", "pre", "li", "dt", "dd", "figure", "figcaption", "tr", "hr", "br", "h1", "h2", "h3", "h4", "h5", "h6");
    private static final Set<String> SKIP = Set.of("script", "style", "iframe", "object", "embed", "svg", "math",
        "template", "noscript", "audio", "video", "canvas", "form");

    private final XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    private final DocumentInspectionArchive archive;
    private final Manifest manifest;

    static String inspect(byte[] data) throws IOException, XMLStreamException {
        return inspect(data,-1);
    }

    static String inspect(byte[] data,int target) throws IOException, XMLStreamException {
        return new DocumentInspectionEpub(data,target).read();
    }

    private DocumentInspectionEpub(byte[] data,int target) throws IOException {
        manifest=new Manifest(target);
        archive = new DocumentInspectionArchive(data);
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setXMLResolver((a, b, c, d) -> { throw invalid(); });
    }

    private interface Visitor { void event(XMLStreamReader xml, int type, String name, int depth); }

    private void scan(String path, String root, Visitor visitor) throws IOException, XMLStreamException {
        var xml = factory.createXMLStreamReader(new StringReader(archive.read(path)));
        int depth = 0, nodes = 0;
        try {
            while (xml.hasNext()) {
                int type = xml.next();
                String name = "";
                if (type == START_ELEMENT || type == END_ELEMENT) {
                    String tag = xml.getLocalName();
                    name = tag.substring(tag.lastIndexOf(':') + 1).toLowerCase(Locale.ROOT);
                }
                if (type == START_ELEMENT) {
                    if (++depth > 128 || ++nodes > 250_000 || xml.getAttributeCount() > 128) throw limit();
                    if (depth == 1 && !name.equals(root)) throw invalid();
                }
                if (type == ENTITY_REFERENCE || (type == DTD && xml.getText().contains("["))) throw invalid();
                visitor.event(xml, type, name, depth);
                if (type == END_ELEMENT) depth--;
            }
            if (nodes == 0 || depth != 0) throw invalid();
        } finally {
            xml.close();
        }
    }

    private static String attr(XMLStreamReader xml, String key) {
        return Objects.toString(xml.getAttributeValue(null, key), "").strip();
    }

    private static String resolve(String base, String href) {
        URI uri = URI.create(href.replace(" ", "%20"));
        String path = uri.getPath();
        if (uri.isAbsolute() || uri.getAuthority() != null || path == null || path.isBlank() || path.startsWith("/")
                || path.contains("\\") || path.contains(":") || href.length() > 2048) throw invalid();
        var parts = new ArrayDeque<String>();
        for (String part : (base.substring(0, base.lastIndexOf('/') + 1) + path).split("/")) {
            if (part.equals("..")) {
                if (parts.isEmpty()) throw invalid();
                parts.removeLast();
            } else if (!part.isEmpty() && !part.equals(".")) parts.add(part);
        }
        return String.join("/", parts);
    }

    private String read() throws IOException, XMLStreamException {
        var packages = new ArrayList<String>();
        scan("META-INF/container.xml", "container", (xml, type, name, depth) -> {
            if (type == START_ELEMENT && name.equals("rootfile") && packages.isEmpty())
                packages.add(resolve("", attr(xml, "full-path")));
        });
        if (packages.isEmpty()) throw invalid();
        String opf = packages.getFirst();
        var items = new HashMap<String, String>();
        var spine = new ArrayList<String>();
        scan(opf, "package", new Visitor() {
            String section = "";
            @Override public void event(XMLStreamReader xml, int type, String name, int depth) {
                if (type != START_ELEMENT) return;
                if (depth == 1 && !attr(xml, "version").matches("[23](\\.\\d+)?")) throw invalid();
                if (depth == 2) section = name;
                if (depth == 3 && section.equals("manifest") && name.equals("item")) {
                    String id = attr(xml, "id"), mime = attr(xml, "media-type");
                    if (items.size() >= 4096) throw limit();
                    if (id.isEmpty() || items.containsKey(id)) throw invalid();
                    items.put(id, mime.equals("application/xhtml+xml") || mime.equals("text/html")
                            ? resolve(opf, attr(xml, "href")) : "");
                }
                if (depth == 3 && section.equals("spine") && name.equals("itemref")) {
                    if (spine.size() >= 2000) throw limit();
                    spine.add(attr(xml, "idref"));
                }
            }
        });
        var visited = new HashSet<String>();
        for (String id : spine) {
            String path = items.get(id);
            if (path == null || path.isEmpty() || !visited.add(path)) throw invalid();
            var chapter = new Chapter();
            scan(path, "html", chapter);
            if (!chapter.hasBody) throw invalid();
        }
        return manifest.json("epub");
    }

    private final class Chapter implements Visitor {
        private final StringBuilder text = new StringBuilder();
        private boolean hasBody, inBody, hasParagraph;
        private int ignored;

        private void flush() {
            String line = text.toString().strip().replaceAll("(?U)\\s+", " ");
            text.setLength(0);
            if (line.isEmpty()) return;
            if (!hasParagraph) manifest.chapter();
            hasParagraph = true;
            manifest.paragraph(line);
        }

        @Override public void event(XMLStreamReader xml, int type, String name, int depth) {
            if (type == START_ELEMENT && name.equals("body") && depth == 2) {
                if (hasBody) throw invalid();
                hasBody = inBody = true;
            }
            if (!inBody) return;
            if (type == START_ELEMENT && (ignored > 0 || SKIP.contains(name)
                    || xml.getAttributeValue(null, "hidden") != null || attr(xml, "aria-hidden").equals("true"))) {
                ignored++;
            } else if (ignored > 0) {
                if (type == END_ELEMENT) ignored--;
            } else if (type == CHARACTERS || type == CDATA) {
                text.append(xml.getText());
            } else if (type == END_ELEMENT && name.equals("body") && depth == 2) {
                flush();
                inBody = false;
            } else if (BLOCKS.contains(name)) flush();
        }
    }
}
