import { Suspense } from "react";
import { ReadingRouteDetail } from "@/components/reading-route-detail";
export default async function Page({ params }: { params: Promise<{ id: string }> }) { const { id } = await params; return <Suspense fallback={<div className="container page-container" aria-busy="true">正在打开阅读路线…</div>}><ReadingRouteDetail id={id} /></Suspense>; }
