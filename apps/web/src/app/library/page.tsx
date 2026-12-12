import { DocumentLibrary } from "@/components/document-library";
import { EditionLibrary } from "@/components/edition-library";

export const metadata = { title: "私有书库" };
export default async function Page({searchParams}: {searchParams:Promise<{workId?:string;editionId?:string;access?:string}>}) {
  const {workId,editionId,access} = await searchParams;
  if (access==="expired") return <>
    <p className="container alert" role="alert">阅读权限已失效或无法确认，请重新选择文件。</p>
    <DocumentLibrary key="expired"/>
  </>;
  const slug = /^[a-z0-9][a-z0-9-]{0,119}$/;
  return typeof workId === "string" && typeof editionId === "string" && slug.test(workId) && slug.test(editionId)
    ? <EditionLibrary key={workId + "/" + editionId} workId={workId} editionId={editionId} /> : <DocumentLibrary />;
}
