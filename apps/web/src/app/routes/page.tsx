import { Suspense } from "react";
import type { Metadata } from "next";
import { ReadingRoutes } from "@/components/reading-routes";
export const metadata: Metadata = { title: "阅读路线" };
export default function Page() { return <Suspense fallback={<div className="container page-container" aria-busy="true">正在打开阅读路线…</div>}><ReadingRoutes /></Suspense>; }
