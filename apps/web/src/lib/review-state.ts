import type { Source } from "./types";

export type EditableValues = {
  title: string; author: string; series: string | null; year: number | null;
  intro: string; aliases: string[];
};
export type Changes = Partial<EditableValues>;
export type ReviewContext = { workId: string; baseRevision: string; values: EditableValues; sources: Source[] };
export type EvidenceInput = { sourceId: string; locator: string; note: string };
export type Evidence = { source: Source; locator: string; note: string };
export type CorrectionStatus = "pending" | "approved" | "rejected";
export type Correction = {
  id: string; workId: string; workTitle: string; baseRevision: string;
  previousValues: Changes; changes: Changes; reason: string; evidence: Evidence[];
  status: CorrectionStatus; reviewNote: string | null; createdAt: string; reviewedAt: string | null;
};
export type CorrectionPage = { items: Correction[]; total: number; limit: number; offset: number };
export type ReviewDetail = { correction: Correction; current: ReviewContext; stale: boolean };
export type PublicChange = Pick<Correction, "id" | "workId" | "previousValues" | "changes" | "evidence"> & { reviewedAt: string };
export type ChangePage = { items: PublicChange[]; total: number; limit: number; offset: number };
export type EditableDraft = Omit<EditableValues, "year" | "series" | "aliases"> & { year: string; series: string; aliases: string };
export type CorrectionInput = { workId: string; baseRevision: string; changes: Changes; reason: string; evidence: EvidenceInput[] };

export const FIELD_LABELS: Record<keyof EditableValues, string> = {
  title: "原文书名", author: "作者", series: "所属系列", year: "出版年份", intro: "书目简介", aliases: "检索别名",
};
export const STATUS_LABELS: Record<CorrectionStatus, string> = { pending: "待审核", approved: "已通过", rejected: "已驳回" };
export const EDITABLE_FIELDS = Object.keys(FIELD_LABELS) as (keyof EditableValues)[];

export function editableDraft(values: EditableValues): EditableDraft {
  return { ...values, series: values.series ?? "", year: values.year === null ? "" : String(values.year), aliases: values.aliases.join("\n") };
}

export function buildCorrectionInput(context: ReviewContext, draft: EditableDraft, reason: string, evidence: EvidenceInput[]): CorrectionInput {
  const title = draft.title.trim(), author = draft.author.trim(), intro = draft.intro.trim();
  if (!title || title.length > 300 || !author || author.length > 300) throw new Error("原文书名和作者必须为 1–300 个字符。");
  if (draft.series.length > 300) throw new Error("所属系列最多 300 个字符。");
  if (!intro || intro.length > 1200) throw new Error("书目简介必须为 1–1200 个字符。");
  const yearText = draft.year.trim();
  if (yearText && (!/^\d{4}$/.test(yearText) || Number(yearText) < 1900 || Number(yearText) > 2100)) throw new Error("出版年份请输入 1900–2100 之间的整数，或留空表示未收录。");
  const aliases = draft.aliases.split(/\r?\n/).map(value => value.trim()).filter(Boolean);
  if (aliases.length > 50 || aliases.some(value => value.length > 300) || new Set(aliases).size !== aliases.length) throw new Error("检索别名最多 50 项，每项不超过 300 个字符，且不能重复。");
  const values: EditableValues = { title, author, intro, series: draft.series.trim() || null, year: yearText ? Number(yearText) : null, aliases };
  const changes: Changes = {};
  for (const field of EDITABLE_FIELDS) {
    if (JSON.stringify(values[field]) !== JSON.stringify(context.values[field])) Object.assign(changes, { [field]: values[field] });
  }
  if (Object.keys(changes).length === 0) throw new Error("请至少修改一项书目信息后再提交。");
  if (!reason.trim() || reason.trim().length > 2000) throw new Error("请填写 1–2000 个字符的纠错说明。");
  if (evidence.length < 1 || evidence.length > 5 || new Set(evidence.map(item => item.sourceId)).size !== evidence.length) throw new Error("请选择 1–5 项不同来源作为依据。");
  const allowed = new Set(context.sources.map(source => source.id));
  const checked = evidence.map(item => {
    if (!allowed.has(item.sourceId)) throw new Error("来源已发生变化，请重新读取作品后选择。");
    if (!item.locator.trim() || item.locator.trim().length > 300 || !item.note.trim() || item.note.trim().length > 1000) throw new Error("每项依据都需要位置说明（最多 300 字符）和依据说明（最多 1000 字符）。");
    return { sourceId: item.sourceId, locator: item.locator.trim(), note: item.note.trim() };
  });
  return { workId: context.workId, baseRevision: context.baseRevision, changes, reason: reason.trim(), evidence: checked };
}

/** Preserve an uncertain submission's key while changing it for any new payload or owner. */
export function submissionIdentity(previous: { body: string; owner: string; key: string } | null, owner: string, body: string, createKey: () => string) {
  return previous?.body === body && previous.owner === owner ? previous : { owner, body, key: createKey() };
}

export function displayValue(value: unknown): string {
  if (value === null || value === undefined || value === "") return "未收录";
  if (Array.isArray(value)) return value.length ? value.join("、") : "无";
  return String(value);
}

export function reviewDate(value: string) {
  return new Intl.DateTimeFormat("zh-CN", { timeZone: "Asia/Shanghai", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false }).format(new Date(value));
}
