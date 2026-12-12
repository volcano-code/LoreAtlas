import { Suspense } from "react";
import { Glossary } from "@/components/glossary";

export const metadata = { title: "战锤术语库" };

export default function Page() {
  return <Suspense fallback={<p role="status">正在核对术语…</p>}><Glossary /></Suspense>;
}
