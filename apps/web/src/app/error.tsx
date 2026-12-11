"use client";
import { ErrorState } from "@/components/common";
export default function Error({ reset }: { error: Error; reset: () => void }) { return <div className="container page-container"><ErrorState message="页面加载遇到问题，请重试或返回书库。" retry={reset} /></div>; }
