package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentInspector.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.PDFParser;

/** Limit parser memory and elapsed time independently of the server JVM.
 * Only anonymous pipes carry input and structural output. No file paths or secrets. */
public final class DocumentInspectionWorker {
    private static final Semaphore SLOTS = new Semaphore(2);
    private static final int MAX_MANIFEST = 2 * MIB;

    static String inspect(String format, InputStream input, int length,int target) throws IOException {
        int bound=target<0 ? MAX_MANIFEST : 12*MIB;
        if (!SLOTS.tryAcquire()) throw new IOException("Document inspection busy");
        try {
            String worker = DocumentInspectionWorker.class.getName();
            // Tests and exploded builds run directly. The executable Boot jar needs its nested class loader.
            boolean packaged = DocumentInspectionWorker.class.getResource("DocumentInspectionWorker.class")
                    .toExternalForm().contains("BOOT-INF/classes");
            var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "-XX:MaxDirectMemorySize=16m", "-XX:+UseSerialGC", "-XX:-UsePerfData",
                "-Djava.awt.headless=true", "-Dloader.main=" + worker, "-cp", System.getProperty("java.class.path"),
                packaged ? "org.springframework.boot.loader.launch.PropertiesLauncher" : worker,
                format, Integer.toString(length), Integer.toString(target));
            command.environment().clear();
            Process child = command.redirectError(ProcessBuilder.Redirect.DISCARD).start();
            CompletableFuture.delayedExecutor(20, TimeUnit.SECONDS).execute(() -> {
                if (child.isAlive()) child.destroyForcibly();
            });
            try (var fromChild = child.getInputStream()) {
                try (var toChild = child.getOutputStream()) {
                    byte[] buffer = new byte[32 * 1024];
                    int remaining = length;
                    while (remaining > 0) {
                        int n = input.read(buffer, 0, Math.min(remaining, buffer.length));
                        if (n <= 0) throw invalid();
                        toChild.write(buffer, 0, n);
                        remaining -= n;
                    }
                    if (input.read() != -1) throw invalid();
                }
                byte[] result = fromChild.readNBytes(bound + 1);
                if (result.length > bound) throw limit();
                int status = child.waitFor();
                if (status == 13 || status == 137) throw limit();
                if (status != 0 || result.length == 0 || result[0] != '{') throw invalid();
                return new String(result, StandardCharsets.UTF_8);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Document inspection interrupted");
            } finally {
                child.destroyForcibly();
            }
        } finally {
            SLOTS.release();
        }
    }

    public static void main(String[] args) {
        PrintStream output = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        try {
            int length = Integer.parseInt(args[1]);
            if (length < 1 || length > 100 * MIB) throw invalid();
            byte[] input = new byte[length];
            if (System.in.readNBytes(input, 0, length) != length || System.in.read() != -1) throw invalid();
            int target=Integer.parseInt(args[2]);
            String result = switch (args[0]) {
                case "pdf" -> pdf(input,target);
                case "epub" -> DocumentInspectionEpub.inspect(input,target);
                default -> throw invalid();
            };
            byte[] encoded=result.getBytes(StandardCharsets.UTF_8);
            if (encoded.length > (target<0 ? MAX_MANIFEST : 12*MIB)) throw limit();
            output.write(encoded);
            output.flush();
        } catch (ApiException e) {
            System.exit(e.status() == 413 ? 13 : 22);
        } catch (OutOfMemoryError | StackOverflowError e) {
            System.exit(13);
        } catch (Exception e) {
            System.exit(22);
        }
    }

    private static String pdf(byte[] bytes,int target) throws IOException {
        if (bytes.length < 8 || !new String(bytes, 0, 8, StandardCharsets.US_ASCII).matches("%PDF-(1\\.[0-7]|2\\.0)"))
            throw invalid();
        try (var source = new RandomAccessReadBuffer(bytes);
             var doc = new PDFParser(source).parse(false)) {
            if (doc.isEncrypted() || doc.getNumberOfPages() < 1) throw invalid();
            if (doc.getNumberOfPages() > 1000) throw limit();
            int pages = 0;
            for (var page : doc.getPages()) {
                if (++pages > 1000) throw limit();
                var box = page.getMediaBox();
                if (!(box.getWidth() > 0 && box.getHeight() > 0)
                        || !Float.isFinite(box.getWidth()) || !Float.isFinite(box.getHeight())) throw invalid();
            }
            if (pages != doc.getNumberOfPages()) throw invalid();
            if (target>=0) {
                if (target>=pages) throw invalid();
                var box=doc.getPage(target).getCropBox();
                float edge=Math.max(box.getWidth(),box.getHeight());
                if (!(edge>0 && edge<=20000)) throw limit();
                float scale=Math.min(3f,1800f/edge);
                var renderer=new org.apache.pdfbox.rendering.PDFRenderer(doc);
                renderer.setSubsamplingAllowed(true);
                renderer.setAnnotationsFilter(annotation->false);
                var image=renderer.renderImage(target,scale);
                var buffer=new ByteArrayOutputStream();
                try (var stream=new javax.imageio.stream.MemoryCacheImageOutputStream(buffer)) {
                    if (!javax.imageio.ImageIO.write(image,"jpg",stream)) throw invalid();
                }
                var text=new org.apache.pdfbox.text.PDFTextStripper();
                text.setStartPage(target+1);
                text.setEndPage(target+1);
                var lines=text.getText(doc).lines().filter(line->!line.isBlank()).toList();
                var data=new DocumentContentService.Extract("pdf",pages,"第 "+(target+1)+" 页",lines,
                        java.util.Base64.getEncoder().encodeToString(buffer.toByteArray()));
                return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(data);
            }
            return "{\"version\":1,\"format\":\"pdf\",\"pages\":" + pages + "}";
        }
    }
}
