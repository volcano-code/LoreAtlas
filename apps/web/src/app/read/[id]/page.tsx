import { LibraryReader } from "@/components/library-reader";

export const metadata = { title: "阅读与续读" };
export default async function Page({params}: {params: Promise<{id:string}>}) {
  const {id}=await params;
  return <LibraryReader key={id} workId={id}/>;
}
