import { RecommendationRunDetail } from "@/components/recommendation-run-detail";
export default async function Page({ params }: { params: Promise<{ id: string }> }) { const { id } = await params; return <RecommendationRunDetail id={id} />; }
