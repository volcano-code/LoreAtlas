import { WorkDetail } from "@/components/work-detail";
export default async function Page({ params,searchParams }: { params: Promise<{ id:string }>; searchParams:Promise<{access?:string}> }) {
  const {id}=await params;
  const {access}=await searchParams;
  return <>
    {access==="expired" && <p className="container alert" role="alert">阅读权限已失效或无法确认，请重新选择可用版本。</p>}
    <WorkDetail id={id}/>
  </>;
}
