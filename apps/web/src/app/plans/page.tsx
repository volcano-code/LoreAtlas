import type { Metadata } from "next";
import { ReadingPlans } from "@/components/reading-plans";
export const metadata: Metadata = { title: "我的阅读计划" };
export default function Page() { return <ReadingPlans />; }
