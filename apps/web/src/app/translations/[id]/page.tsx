import { notFound } from "next/navigation";
import { TranslationProgress } from "@/components/translation-progress";

export const metadata={title:"对照阅读"};
export default async function Page({params}:{params:Promise<{id:string}>}) {
  const {id}=await params;
  if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(id)) notFound();
  return <TranslationProgress id={id}/>;
}
