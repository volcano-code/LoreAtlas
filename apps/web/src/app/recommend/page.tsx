import { Suspense } from "react";
import type { Metadata } from "next";
import { Recommend } from "@/components/recommend";
export const metadata: Metadata = { title: "寻找下一本" };
export default function Page() { return <Suspense fallback={<div className="container page-container" aria-busy="true">正在打开阅读导航…</div>}><Recommend /></Suspense>; }
