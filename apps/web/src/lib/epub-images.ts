import { MiB, type Archive } from "./epub-archive.ts";
import type { EpubDocument, EpubPosition } from "./epub-reader.ts";

export type ImageRef = EpubPosition & { path: string, alt: string };

function pixelCount(width: number, height: number) {
  if (width > 4096 || height > 4096 || width * height > 6_000_000) return 0;
  return width * height;
}

// Check the encoded dimensions before handing bytes to the browser's image
// decoder. Only static PNG and baseline/progressive JPEG are eligible.
function dimensions(bytes: Uint8Array, type: string) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  if (bytes.length < 24) return 0;
  if (type === "image/png") {
    if (view.getUint32(0) !== 0x89504e47 || view.getUint32(4) !== 0x0d0a1a0a
        || view.getUint32(8) !== 13 || view.getUint32(12) !== 0x49484452) return 0;
    for (let i = 33; i + 12 <= bytes.length; i += view.getUint32(i) + 12) {
      const chunk = view.getUint32(i + 4);
      if (chunk === 0x6163544c) return 0; // acTL (animated PNG)
      if (chunk === 0x49444154) return pixelCount(view.getUint32(16), view.getUint32(20)); // IDAT
    }
  } else if (type === "image/jpeg" && view.getUint16(0) === 0xffd8) {
    for (let i = 2; i + 9 <= bytes.length && bytes[i] === 255;) {
      const marker = bytes[i + 1], size = view.getUint16(i + 2);
      if (size < 2 || i + size + 2 > bytes.length || marker === 0xda || marker === 0xd9) return 0;
      if (marker === 0xc0 || marker === 0xc2) return pixelCount(view.getUint16(i + 7), view.getUint16(i + 5));
      i += size + 2;
    }
  }
  return 0;
}

export async function readImages(archive: Archive, pictures: Map<string, string>, refs: ImageRef[]) {
  const images: EpubDocument["images"] = [];
  const loaded = new Map<string, { blob: Blob, pixels: number } | null>();
  let remainingBytes = 12 * MiB, remainingPixels = 32_000_000;
  for (const { path, ...position } of refs) {
    if (images.length >= 128) break;
    const type = pictures.get(path), size = archive.size(path);
    if (!type || !size || size > 3 * MiB) continue;
    if (!loaded.has(path)) {
      if (size > remainingBytes) continue;
      remainingBytes -= size;
      const bytes = await archive.read(path, 3 * MiB);
      const pixels = dimensions(bytes, type);
      loaded.set(path, pixels && pixels <= remainingPixels ? { blob: new Blob([bytes], { type }), pixels } : null);
    }
    // Each occurrence can have a distinct object URL and decoded bitmap.
    const image = loaded.get(path);
    if (!image || image.pixels > remainingPixels) continue;
    remainingPixels -= image.pixels;
    images.push({ ...position, blob: image.blob });
  }
  return images;
}
