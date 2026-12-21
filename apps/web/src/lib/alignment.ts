type Pair = { sourceIds:number[]; targetIds:number[]; alignmentVersion:number };
const valid = (values:number[]) => values.length > 0 && values.length <= 32 &&
  values.every((v,i) => Number.isSafeInteger(v) && v >= 0 && v === values[0]+i);

export function mapAnchor(ordinal:number, version:number, side:"source"|"target", pairs:Pair[]) {
  for (const row of pairs) {
    if (row.alignmentVersion !== version || !valid(row.sourceIds) || !valid(row.targetIds)) continue;
    const [from,to] = side === "source" ? [row.sourceIds,row.targetIds] : [row.targetIds,row.sourceIds];
    if (from.includes(ordinal)) return to;
  }
  return null;
}

export function mergeIds(first:number,last:number) {
  if (!Number.isSafeInteger(first) || !Number.isSafeInteger(last) || first<0 || last<first || last-first>=32)
    throw new RangeError("请在一章内连续选择 1 至 32 段。");
  return Array.from({length:last-first+1},(_,i)=>first+i);
}

export function ranges(values:number[]) {
  const ordered = Array.from(new Set(values)).sort((a,b)=>a-b);
  const labels:string[] = [];
  for (let i=0;i<ordered.length;i++) {
    const from=ordered[i]+1;
    while (ordered[i+1]===ordered[i]+1) i++;
    const to=ordered[i]+1;
    labels.push(from===to?String(from):from+"–"+to);
  }
  return labels.join("、");
}
