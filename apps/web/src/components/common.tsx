import Link from "next/link";
import { Icon } from "./icon";
export function ErrorState({ message, retry }: { message: string; retry?: () => void }) {
  return <div className="state-panel error-panel" role="alert"><Icon name="info" size={30} /><h3>暂时无法读取档案</h3><p>{message}</p>{retry && <button className="button button-secondary" onClick={retry}><Icon name="refresh" size={16} />重试</button>}</div>;
}
export function EmptyState({ title = "没有找到符合条件的作品", message = "试试减少筛选条件，或换一个人物、派系和作品名称。", action = true }: { title?: string; message?: string; action?: boolean }) {
  return <div className="state-panel"><Icon name="book" size={34} /><h3>{title}</h3><p>{message}</p>{action && <Link href="/catalog" className="button button-secondary">浏览全部书目<Icon name="arrow" size={16} /></Link>}</div>;
}
export function LoadingCards({ count = 6 }: { count?: number }) {
  return <div className="book-grid" aria-label="正在加载作品" aria-busy="true">{Array.from({ length: count }, (_, i) => <div className="skeleton-card" key={i}><div className="skeleton cover" /><div className="skeleton line" /><div className="skeleton line short" /></div>)}</div>;
}
export function SectionTitle({ eyebrow, title, description, link }: { eyebrow: string; title: string; description?: string; link?: { href: string; label: string } }) {
  return <div className="section-heading"><div><span className="eyebrow">{eyebrow}</span><h2>{title}</h2>{description && <p>{description}</p>}</div>{link && <Link href={link.href} className="text-link">{link.label}<Icon name="arrow" size={17} /></Link>}</div>;
}
