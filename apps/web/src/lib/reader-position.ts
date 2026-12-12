export type Position = { page: number; bookmarks: number[] };

// This key versions both the stored shape and the TXT pagination algorithm.
// Only the digest, page indices and schema version may outlive the open tab.
export function positionKey(fingerprint: string) {
  return "loreatlas.reader.v1." + fingerprint;
}

export function parsePosition(raw: string | null, count: number): Position {
  const start = { page: 0, bookmarks: [] };
  if (!raw || raw.length > 128 * 1024) return start;
  const valid = (n: unknown): n is number => typeof n === "number" && Number.isInteger(n) && n >= 0 && n < count;
  try {
    const saved = JSON.parse(raw);
    if (!valid(saved?.page) || !Array.isArray(saved.bookmarks)) return start;
    const marks: number[] = saved.bookmarks.filter(valid);
    return { page: saved.page, bookmarks: [...new Set(marks)].sort((a, b) => a - b) };
  } catch {
    return start;
  }
}

export function toggleBookmark({ page, bookmarks }: Position): Position {
  return { page, bookmarks: bookmarks.includes(page)
    ? bookmarks.filter(value => value !== page)
    : [...bookmarks, page].sort((a, b) => a - b) };
}
