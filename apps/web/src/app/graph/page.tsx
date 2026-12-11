import { Suspense } from "react";
import type { Metadata } from "next";
import { BibliographicGraphExplorer } from "@/components/bibliographic-graph";

export const metadata: Metadata = { title: "书目图谱" };

export default function Page() {
  return <Suspense fallback={<div className="container page-container" aria-busy="true">正在打开书目图谱…</div>}><BibliographicGraphExplorer /></Suspense>;
}
