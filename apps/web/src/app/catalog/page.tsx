import { Suspense } from "react";
import type { Metadata } from "next";
import { Catalogue } from "@/components/catalogue";
export const metadata: Metadata = { title: "探索书库" };
export default function Page() { return <Suspense fallback={<div className="container page-container" aria-busy="true">正在打开书库…</div>}><Catalogue /></Suspense>; }
