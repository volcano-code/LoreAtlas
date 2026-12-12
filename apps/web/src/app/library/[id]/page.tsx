import { DocumentLibrary } from "@/components/document-library";

export const metadata = { title: "授权原件" };
export default async function Page({ params }: { params: Promise<{ id: string }> }) {
  const { id } = await params;
  return <DocumentLibrary workId={id} />;
}
