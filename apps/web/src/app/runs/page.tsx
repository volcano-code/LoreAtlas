import type { Metadata } from "next";
import { RecommendationRuns } from "@/components/recommendation-runs";
export const metadata: Metadata = { title: "我的运行记录" };
export default function Page() { return <RecommendationRuns />; }
