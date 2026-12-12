package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentInspector.*;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipInputStream;

/** In-memory, single-disk ZIP32. Never extract files to the host filesystem. */
final class DocumentInspectionArchive {
    private record Entry(int offset, int size) {}
    private final Map<String, Entry> entries = new HashMap<>();
    private final ByteBuffer data;

    private int u16(int at) { return Short.toUnsignedInt(data.getShort(at)); }
    private int number(int at) {
        int n = data.getInt(at);
        if (n < 0) throw invalid();
        return n;
    }

    DocumentInspectionArchive(byte[] bytes) throws IOException {
        data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int end = bytes.length - 22;
        while (end >= Math.max(0, bytes.length - 65_557)
                && (data.getInt(end) != 0x06054b50 || end + 22 + u16(end + 20) != bytes.length)) end--;
        if (end < 0 || data.getInt(end) != 0x06054b50 || data.getInt(end + 4) != 0
                || u16(end + 8) != u16(end + 10)) throw invalid();
        int count = u16(end + 10), directory = number(end + 16);
        if (count > 4096) throw limit();
        if ((long) directory + number(end + 12) != end) throw invalid();

        // Validate central and local identities together. Check the actual inflated
        // size and CRC of every entry, including unused assets and data descriptors.
        int cursor = directory, expanded = 0;
        var ranges = new TreeMap<Integer, Integer>();
        byte[] chunk = new byte[32 * 1024];
        for (int i = 0; i < count; i++) {
            if (data.getInt(cursor) != 0x02014b50 || u16(cursor + 34) != 0) throw invalid();
            int offset = number(cursor + 42), flags = u16(cursor + 8), names = u16(cursor + 28);
            int packed = number(cursor + 20), size = number(cursor + 24);
            if (names > 1024 || size > 120 * MIB - expanded) throw limit();
            expanded += size;
            if (data.getInt(offset) != 0x04034b50 || flags != u16(offset + 6) || (flags & 0x2041) != 0
                    || u16(cursor + 10) != u16(offset + 8) || names != u16(offset + 26)) throw invalid();
            String name = StandardCharsets.UTF_8.newDecoder().decode(data.slice(cursor + 46, names)).toString();
            String path = name.replaceAll("(?i)%2e", ".").replaceAll("(?i)%2f", "/").replaceAll("(?i)%5c", "/");
            if (path.isEmpty() || path.startsWith("/") || path.matches("(?s).*[:\\\\\\p{Cntrl}].*")
                    || path.equalsIgnoreCase("META-INF/encryption.xml")
                    || entries.put(name, new Entry(offset, size)) != null) throw invalid();
            for (String part : path.split("/")) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) throw invalid();
            }
            long stop = (long) offset + 30 + names + u16(offset + 28) + packed;
            if (stop > directory) throw invalid();
            if ((flags & 8) != 0) stop += data.getInt((int) stop) == 0x08074b50 ? 16 : 12;
            if (stop > directory || ranges.put(offset, (int) stop) != null) throw invalid();
            try (var zip = open(offset)) {
                var entry = zip.getNextEntry();
                if (entry == null || !entry.getName().equals(name)) throw invalid();
                int read = 0;
                for (int n; (n = zip.read(chunk)) != -1;) {
                    if ((read += n) > size) throw invalid();
                }
                if (read != size || entry.getCompressedSize() != packed
                        || (int) entry.getCrc() != data.getInt(cursor + 16)) throw invalid();
            }
            cursor += 46 + names + u16(cursor + 30) + u16(cursor + 32);
        }
        int next = 0;
        for (var range : ranges.entrySet()) {
            if (range.getKey() != next) throw invalid();
            next = range.getValue();
        }
        if (next != directory || cursor != end || !"application/epub+zip".equals(read("mimetype"))) throw invalid();
    }

    private ZipInputStream open(int offset) {
        return new ZipInputStream(new ByteArrayInputStream(data.array(), offset, data.capacity() - offset));
    }

    String read(String name) throws IOException {
        Entry entry = entries.get(name);
        if (entry == null) throw invalid();
        if (entry.size() > 8 * MIB) throw limit();
        try (var zip = open(entry.offset())) {
            zip.getNextEntry();
            byte[] bytes = new byte[entry.size()];
            if (zip.readNBytes(bytes, 0, bytes.length) != bytes.length) throw invalid();
            String result = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return result.startsWith("\uFEFF") ? result.substring(1) : result;
        }
    }
}
