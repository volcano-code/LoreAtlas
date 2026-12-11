import { CorrectionForm } from "@/components/correction-form";
export default async function Page({ params }: { params: Promise<{ id: string }> }) {
  const { id } = await params;
  return <CorrectionForm id={id} />;
}
