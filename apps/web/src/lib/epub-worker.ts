import { readEpub } from "./epub-content.ts";

self.onmessage = async (event: MessageEvent<File>) => {
  try {
    self.postMessage({ book: await readEpub(event.data) });
  } catch (error) {
    self.postMessage({ error: error instanceof Error ? error.message : "EPUB 解析失败。" });
  }
};
