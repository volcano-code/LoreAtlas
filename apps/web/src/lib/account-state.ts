import type { ReadingStatus, ShelfEntry } from "./shelf-store";
import type { RecommendationStrategy, Work } from "./types";

export type AccountUser = { id: string; username: string; displayName: string };
export type AccountSession = {
  user: AccountUser | null;
  csrfToken: string | null;
  expiresAt: string | null;
};
export type ServerShelfItem = {
  work: Work;
  status: ReadingStatus;
  version: number;
  addedAt: string;
  updatedAt: string;
};
export type AccountShelfEntry = ShelfEntry & { version: number; updatedAt: string };
export type ShelfImportResult = { created: number; preserved: number; total: number };

/** Shared by auth and its consumers: invalidation happens before React renders. */
export class RequestScope {
  private generation = 0;

  capture(): number { return this.generation; }
  invalidate(): number { return ++this.generation; }
  isCurrent(ticket: number): boolean { return ticket === this.generation; }
}

export function validateSession(session: AccountSession): AccountSession {
  if (!session || typeof session !== "object") throw new Error("无法确认登录状态，请重试。");
  if (session.user === null && session.csrfToken === null && session.expiresAt === null) return session;
  if (
    !session.user || typeof session.user.id !== "string" || !session.user.id ||
    typeof session.user.username !== "string" || typeof session.user.displayName !== "string" ||
    typeof session.csrfToken !== "string" || !session.csrfToken ||
    typeof session.expiresAt !== "string" || Number.isNaN(Date.parse(session.expiresAt))
  ) throw new Error("无法确认登录状态，请重试。");
  return session;
}

export function accountShelfEntries(items: ServerShelfItem[]): AccountShelfEntry[] {
  if (!Array.isArray(items) || items.length > 500) throw new Error("书架数据暂时无法读取，请重试。");
  const seen = new Set<string>();
  return items.map(item => {
    const work = item?.work;
    if (!work || typeof work.id !== "string" || seen.has(work.id) ||
      !Number.isSafeInteger(item.version) || item.version <= 0 ||
      !["want", "reading", "read"].includes(item.status) ||
      Number.isNaN(Date.parse(item.addedAt)) || Number.isNaN(Date.parse(item.updatedAt))) {
      throw new Error("书架数据暂时无法读取，请重试。");
    }
    seen.add(work.id);
    return {
      id: work.id, title: work.title, chineseTitle: work.chineseTitle,
      chineseTitleStatus: work.chineseTitleStatus, category: work.category,
      author: work.author, status: item.status, version: item.version,
      addedAt: item.addedAt, updatedAt: item.updatedAt,
    };
  });
}

/** Only catalogue IDs and reading states cross the explicit import boundary. */
export function guestImportItems(entries: ShelfEntry[]) {
  const seen = new Set<string>();
  return entries.filter(entry => {
    if (seen.has(entry.id)) return false;
    seen.add(entry.id);
    return true;
  }).map(entry => ({ workId: entry.id, status: entry.status }));
}

export function shelfConflictMessage(refreshed: boolean): string {
  return refreshed
    ? "这部作品的书架记录已在其他页面更新。已刷新当前书架，请确认最新状态后再操作。"
    : "这部作品的书架记录已在其他页面更新，当前书架刷新失败。请重试读取后再操作。";
}

export function recommendationRequest(input: {
  query: string; category?: string; entityId?: string; chineseOnly: boolean;
  limit: number; excludeRead: boolean; account: boolean; csrfToken: string | null;
  guestEntries: ShelfEntry[];
  strategy?: RecommendationStrategy;
}) {
  if (input.account && !input.csrfToken) throw new Error("请重新确认登录状态后再推荐。");
  return {
    url: input.account ? "/api/v1/me/recommendations" : "/agent/v1/recommendations",
    headers: {
      "Content-Type": "application/json",
      ...(input.account ? { "X-CSRF-Token": input.csrfToken! } : {}),
    },
    body: {
      query: input.query.trim(),
      ...(input.strategy !== undefined ? { strategy: input.strategy } : {}),
      ...(input.category ? { category: input.category } : {}),
      ...(input.entityId ? { entityId: input.entityId } : {}),
      chineseOnly: input.chineseOnly,
      excludeWorkIds: input.account || !input.excludeRead
        ? [] : input.guestEntries.filter(entry => entry.status === "read").map(entry => entry.id),
      ...(input.account ? { excludeRead: input.excludeRead } : {}),
      limit: input.limit,
    },
  };
}
