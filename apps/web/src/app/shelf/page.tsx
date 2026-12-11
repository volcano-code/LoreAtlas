import type { Metadata } from "next";
import { Bookshelf } from "@/components/bookshelf";
export const metadata: Metadata = { title: "我的书架" };
export default function Page() { return <Bookshelf />; }
