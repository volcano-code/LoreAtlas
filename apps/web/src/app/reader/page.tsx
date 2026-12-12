import type { Metadata } from "next";
import { LocalReader } from "@/components/local-reader";

export const metadata: Metadata = { title: "本机阅读" };

export default function Page() {
  return <LocalReader />;
}
