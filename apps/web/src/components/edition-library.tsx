"use client";

import Link from "next/link";
import { useApi } from "@/lib/use-api";
import type { Work } from "@/lib/types";
import { Account } from "./account";
import { useAuth } from "./auth-provider";
import { DocumentLibrary } from "./document-library";

export function EditionLibrary({workId, editionId}: {workId:string; editionId:string}) {
  const auth = useAuth();
  const {data,loading} = useApi<Work>("/api/v1/works/" + workId);
  if (loading) return <p className="container" role="status">正在核对版次…</p>;
  const edition = data?.editions.find(item => item.id === editionId);
  if (!edition) return <p className="container" role="alert">未找到该版次。<Link href="/library">返回私有书库</Link></p>;
  if (auth.status === "guest") return <>
    <p className="container">登录后继续导入《{edition.title}》的自有原件。</p>
    <Account />
  </>;
  return <DocumentLibrary binding={{workId,editionId,title:edition.title}} />;
}
