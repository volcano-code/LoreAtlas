package com.loreatlas.catalog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Inspect the authenticated bytes before publishing. Persist only structural numbers. */
final class DocumentInspector {
    static final int MIB = 1024 * 1024;
    private static final Pattern LINES = Pattern.compile("[^\\r\\n\\u2028\\u2029]++");
    private static final Pattern GRAPHEME = Pattern.compile("\\X");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f-\\x9f]");
    // Match the short, standalone heading rules in local-text.ts.
    private static final Pattern HEADING = Pattern.compile(
        "(?:第\\s*[零〇一二三四五六七八九十百千万两壹贰叁肆伍陆柒捌玖拾佰仟0-9０-９]{1,16}\\s*[章回卷部篇节](?:[^\\s，。！？；]{1,24})?"
        + "|序章|序言|前言|楔子|引子|序幕|尾声|终章|后记|番外)(?:[\\s:：—·-].*)?"
        + "|(?:prologue|epilogue|preface|foreword|afterword|introduction|(?:chapter|book|part)\\s+"
        + "(?:\\d+|[ivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty))(?:[\\s.:：—–-].*)?",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private DocumentInspector() {}

    static ApiException invalid() {
        return new ApiException(422, "INVALID_DOCUMENT", "Document format is invalid or unsupported.");
    }

    static ApiException limit() {
        return new ApiException(413, "DOCUMENT_LIMIT_EXCEEDED", "Document exceeds inspection limits.");
    }

    static String inspect(String format, InputStream content, long length) throws IOException {
        return inspect(format,content,length,-1);
    }

    static String inspect(String format, InputStream content, long length,int target) throws IOException {
        if (length < 1 || format == null) throw invalid();
        int maximum = switch (format) {
            case "txt" -> 5;
            case "epub" -> 30;
            case "pdf" -> 100;
            default -> throw invalid();
        };
        if (length > maximum * MIB) throw limit();
        if (!format.equals("txt")) return DocumentInspectionWorker.inspect(format, content, (int) length,target);
        byte[] data = new byte[(int) length];
        if (content.readNBytes(data, 0, data.length) != length || content.read() != -1) throw invalid();
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
            if (CONTROL.matcher(text).find()) throw invalid();
            var manifest = new Manifest(target);
            var lines = LINES.matcher(text.startsWith("\uFEFF") ? text.substring(1) : text);
            int count = 0;
            while (lines.find()) {
                String line = lines.group(), title = line.strip();
                if (title.isEmpty()) continue;
                if (++count > 200_000) throw limit();
                if (title.length() <= 100 && HEADING.matcher(title).matches()) manifest.chapter(title);
                else manifest.paragraph(line);
            }
            return manifest.json(format);
        } catch (java.nio.charset.CharacterCodingException e) {
            throw invalid();
        }
    }

    static final class Manifest {
        private final StringBuilder lengths = new StringBuilder();
        private int chapters, paragraphs;

        private final int target;
        private String title="";
        private final java.util.List<String> lines=new java.util.ArrayList<>();

        Manifest(int target) { this.target=target; }

        void chapter() { chapter(""); }
        void chapter(String heading) {
            if (chapters==target) title=heading;
            if (++chapters > 2000) throw limit();
            lengths.append(chapters == 1 ? "[" : "],[");
        }

        void paragraph(String text) {
            if (chapters == 0) chapter();
            if (chapters-1==target) lines.add(text);
            if (++paragraphs > 200_000) throw limit();
            int count = 0;
            var matcher = GRAPHEME.matcher(text);
            while (matcher.find()) {
                if (matcher.end() - matcher.start() > 64) throw limit();
                count++;
            }
            if (lengths.charAt(lengths.length() - 1) != '[') lengths.append(',');
            lengths.append(count);
        }

        String json(String format) throws IOException {
            if (paragraphs == 0) throw invalid();
            if (target>=0) {
                if (target>=chapters) throw invalid();
                String heading=title.isBlank() ? "第 "+(target+1)+" 章" : title;
                var data=new DocumentContentService.Extract(format,chapters,heading,lines,null);
                return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(data);
            }
            return "{\"version\":1,\"format\":\"" + format + "\",\"chapters\":" + chapters
                + ",\"paragraphs\":" + paragraphs + ",\"lengths\":[" + lengths + "]]}";
        }
    }
}
