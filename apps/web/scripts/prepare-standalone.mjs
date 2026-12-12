import { cpSync, mkdirSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const dev = process.argv.includes("--pdf-assets");
const publicDir = dev ? `${root}public` : `${root}.next/standalone/public`;
if (!dev) {
  mkdirSync(`${root}.next/standalone/.next`, { recursive: true });
  cpSync(`${root}.next/static`, `${root}.next/standalone/.next/static`, { recursive: true });
  cpSync(`${root}public`, publicDir, { recursive: true });
}

// Ship exactly the installed version next to the web app. No viewer,
// scripting sandbox, external CDN or runtime package downloads.
const pdf = `${root}node_modules/pdfjs-dist`;
const { version } = JSON.parse(readFileSync(`${pdf}/package.json`, "utf8"));
const target = `${publicDir}/pdfjs/${version}`;
mkdirSync(target, { recursive: true });
cpSync(`${pdf}/legacy/build/pdf.worker.min.mjs`, `${target}/pdf.worker.min.mjs`);
for (const name of ["LICENSE", "cmaps", "standard_fonts", "iccs", "wasm"]) {
  cpSync(`${pdf}/${name}`, `${target}/${name}`, { recursive: true, filter: path => !path.includes("/quickjs-eval.") });
}
