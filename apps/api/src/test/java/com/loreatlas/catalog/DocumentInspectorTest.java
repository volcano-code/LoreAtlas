package com.loreatlas.catalog;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.junit.jupiter.api.Test;

class DocumentInspectorTest {
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static JsonNode inspect(String format, byte[] input) throws Exception {
        var manifest = DocumentInspector.inspect(format, new ByteArrayInputStream(input), input.length);
        assertThat(manifest).doesNotContain("private-source");
        return new ObjectMapper().readTree(manifest);
    }

    private static void invalid(String format, byte[] input) {
        assertThatThrownBy(() -> inspect(format, input)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("INVALID_DOCUMENT");
            assertThat(e.getMessage()).doesNotContain("private-source");
            assertThat(e.getCause()).isNull();
        });
    }

    @Test void utf8TextCountsGraphemesWithoutSavingText() throws Exception {
        var manifest = inspect("txt", bytes("\uFEFFprivate-source\r\n\n👩🏽‍💻e\u0301\u2028文"));
        assertThat(manifest.path("format").asText()).isEqualTo("txt");
        assertThat(manifest.path("paragraphs").asInt()).isEqualTo(3);
        assertThat(manifest.path("lengths").toString()).isEqualTo("[[14,2,1]]");
    }

    @Test void rejectsEmptyMalformedOrBinaryTextAndIncorrectByteCount() {
        for (byte[] data : new byte[][] {bytes(" \n\t"), bytes("\uFEFF"), bytes("\u0001private-source"),
                bytes("private-source\u0081"), new byte[] {(byte) 0xc3, 0x28}})
            invalid("txt", data);
        for (long length : new long[] {2, 4})
            assertThatThrownBy(() -> DocumentInspector.inspect("txt", new ByteArrayInputStream(bytes("abc")), length))
                    .isInstanceOf(ApiException.class);
    }

    @Test void byteLimitsCheckedBeforeReading() {
        for (var format : new String[] {"txt", "epub", "pdf"}) {
            int max = format.equals("txt") ? 5 : format.equals("epub") ? 30 : 100;
            assertThatThrownBy(() -> DocumentInspector.inspect(format, InputStream.nullInputStream(),
                    1L + max * 1024 * 1024)).isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("DOCUMENT_LIMIT_EXCEEDED"));
        }
    }

    private static byte[] pdf(int count, boolean encrypted) throws IOException {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            doc.getDocumentInformation().setTitle("private-source");
            for (int i = 0; i < count; i++) doc.addPage(new PDPage());
            if (encrypted) doc.protect(new StandardProtectionPolicy("owner", "", new AccessPermission()));
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test void pdfValidatesPageTreeAndRejectsEncryptionTruncationFakesAndExcessPages() throws Exception {
        byte[] valid = pdf(2, false);
        assertThat(inspect("pdf", valid).path("pages").asInt()).isEqualTo(2);
        invalid("pdf", pdf(1, true));
        invalid("pdf", bytes("%PDF-1.7\nprivate-source\n%%EOF"));
        invalid("pdf", Arrays.copyOf(valid, valid.length - 14));
        assertThatThrownBy(() -> inspect("pdf", pdf(1001, false)))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("DOCUMENT_LIMIT_EXCEEDED"));
    }

    private static final String OPF = """
        <package version="3.0"><manifest>
          <item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>
          <item id="two" href="two.xhtml" media-type="application/xhtml+xml"/>
        </manifest><spine><itemref idref="two"/><itemref idref="one"/></spine></package>""";
    private static final String CHAPTER = """
        <!DOCTYPE html><html><body><p>private-<em>source</em></p><p>中</p></body></html>""";

    private static byte[] book(String opf, String chapter, String extra) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            for (String[] item : new String[][] {
                    {"mimetype", "application/epub+zip"},
                    {"META-INF/container.xml", "<container><rootfiles><rootfile full-path=\"OPS/book.opf\"/></rootfiles></container>"},
                    {"OPS/book.opf", opf}, {"OPS/one.xhtml", chapter},
                    {"OPS/two.xhtml", "<html><body><script>ignored</script><p>甲乙</p></body></html>"},
                    {extra, "private-source"}}) {
                zip.putNextEntry(new ZipEntry(item[0]));
                zip.write(bytes(item[1]));
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test void workerExtractsOnlyRequestedSpineItemOrRenderedPage() throws Exception {
        var epub=book(OPF, CHAPTER, "OPS/other");
        var text=DocumentInspector.inspect("epub",new ByteArrayInputStream(epub),epub.length,0);
        assertThat(text).contains("甲乙").doesNotContain("private-source","ignored","OPS/");
        var source=pdf(2,false);
        var page=DocumentInspector.inspect("pdf",new ByteArrayInputStream(source),source.length,1);
        assertThat(page).contains("\"image\":\"/9j/","第 2 页").doesNotContain("private-source","%PDF");
    }

    @Test void epubFollowsSpineAndCountsVisibleParagraphsNotFilenamesOrMarkup() throws Exception {
        var data = book(OPF, CHAPTER, "OPS/other");
        var manifest = inspect("epub", data);
        assertThat(manifest.path("lengths").toString()).isEqualTo("[[2],[14,1]]");
        assertThat(manifest.path("paragraphs").asInt()).isEqualTo(3);
        invalid("epub", Arrays.copyOf(data, data.length - 12));
        invalid("epub", book(OPF.replace("idref=\"two\"", "idref=\"absent\""), CHAPTER, "extra"));
        invalid("epub", book(OPF.replace("one.xhtml", "https://example.invalid/one.xhtml"), CHAPTER, "extra"));
        invalid("epub", book(OPF, "<html><body>broken", "extra"));
        invalid("epub", book(OPF, "<!DOCTYPE html [<!ENTITY x SYSTEM 'file:///never'>]><html><body>&x;</body></html>", "extra"));
    }

    @Test void epubRejectsTraversalEncryptionAndInflatedResources() throws Exception {
        for (String extra : new String[] {"../private-source", "OPS/%2e%2e/hidden", "META-INF/encryption.xml"})
            invalid("epub", book(OPF, CHAPTER, extra));
        var oversized = book(OPF, "A".repeat(8 * 1024 * 1024 + 1), "extra");
        assertThatThrownBy(() -> inspect("epub", oversized))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("DOCUMENT_LIMIT_EXCEEDED"));
    }
}
