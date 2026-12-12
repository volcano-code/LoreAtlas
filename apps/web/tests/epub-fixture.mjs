import { crc32, deflateRawSync } from "node:zlib";

// Independent test ZIP writer. Overrides allow intentionally inconsistent
// declarations without creating huge files or using any private book.
function archive(entries) {
  const local = [], directory = [];
  let offset = 0;
  for (const [name, data, opts = {}] of entries) {
    const path = Buffer.from(name), bytes = Buffer.from(data);
    const method = name === "mimetype" ? 0 : 8;
    const packed = method ? deflateRawSync(bytes) : bytes;
    const header = Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50);
    header.writeUInt16LE(20, 4);
    header.writeUInt16LE(opts.flags ?? 2048, 6);
    header.writeUInt16LE(method, 8);
    header.writeUInt32LE(opts.crc ?? crc32(bytes), 14);
    header.writeUInt32LE(opts.packedSize ?? packed.length, 18);
    header.writeUInt32LE(opts.size ?? bytes.length, 22);
    header.writeUInt16LE(path.length, 26);
    const record = Buffer.alloc(46);
    record.writeUInt32LE(0x02014b50);
    header.copy(record, 6, 4);
    record.writeUInt32LE(offset, 42);
    directory.push(record, path);
    local.push(header, path, packed);
    offset += header.length + path.length + packed.length;
  }
  const central = Buffer.concat(directory);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(central.length, 12);
  end.writeUInt32LE(offset, 16);
  return new File([...local, central, end], "Private-8237.EPUB");
}

export const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=", "base64");
const xhtml = body => `<!DOCTYPE html><html><head><title>文件标题</title></head><body>${body}</body></html>`;

export function book({ body = "<p>段落</p>", v2 = false, extra = [], entry, href = "text/one%20a.xhtml", metadata = "", fragment = "" } = {}) {
  return archive([
    ["mimetype", "application/epub+zip"],
    ["META-INF/container.xml", '<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>'],
    ["OPS/book.opf", `<package version="${v2 ? "2.0" : "3.0"}"><metadata>${metadata}</metadata><manifest>
      <item id="two" href="two.xhtml" media-type="application/xhtml+xml"/>
      <item id="one" href="${href}" media-type="application/xhtml+xml"/>
      <item id="pic" href="dot.png" media-type="image/png"/>
      ${v2 ? '<item id="toc" href="toc.ncx" media-type="application/x-dtbncx+xml"/>'
        : '<item id="nav" href="text/nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>'}
    </manifest><spine toc="toc"><itemref idref="one"/><itemref idref="two"/></spine></package>`],
    ["OPS/two.xhtml", xhtml('<p>第二段</p><aside id="note" epub:type="footnote"><p>注释 <a href="text/one%20a.xhtml#back">返回</a></p></aside>')],
    ["OPS/text/one a.xhtml", xhtml(body), entry],
    ["OPS/text/nav.xhtml", xhtml(`<nav epub:type="landmarks"><a href="../two.xhtml">旁注</a></nav>
      <nav epub:type="toc"><ol><li><a href="../two.xhtml">后篇</a></li>
      <li><a href="one%20a.xhtml${fragment}">前<em>篇</em></a></li>
      <li><a href="../two.xhtml#note">脚注</a></li></ol></nav>`)],
    ["OPS/toc.ncx", `<ncx><navMap><navPoint><navLabel><text>目录甲</text></navLabel><content src="text/one%20a.xhtml${fragment}"/>
      <navPoint><navLabel><text>目录乙</text></navLabel><content src="two.xhtml"/></navPoint></navPoint></navMap></ncx>`],
    ...extra,
  ]);
}
