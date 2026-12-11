import Link from "next/link";
import { Sigil } from "@/components/art";
export default function NotFound() { return <div className="container page-container state-panel"><Sigil className="placeholder-sigil" /><span className="eyebrow">ARCHIVE NOT FOUND · 404</span><h1>这页档案尚不存在。</h1><p>可能是链接有误，也可能是故事还未被收录。</p><Link href="/catalog" className="button button-primary">返回书库</Link></div>; }
