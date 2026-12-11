import { cpSync, mkdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
const root = fileURLToPath(new URL("../", import.meta.url));
mkdirSync(`${root}.next/standalone/.next`, { recursive: true });
cpSync(`${root}.next/static`, `${root}.next/standalone/.next/static`, { recursive: true });
cpSync(`${root}public`, `${root}.next/standalone/public`, { recursive: true });
