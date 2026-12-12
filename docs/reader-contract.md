# 阅读合同

本机 TXT 阅读使用下列修订与位置约定。用途授权和 HTTP 错误是后续服务的合同草案，本次未新增正文、授权或同步接口。现有书目合同见 [contract.md](contract.md)，操作说明见[本机阅读](local-reader.md)。

## 修订与位置

一个作品可以有多个出版版本。文件修订（`DocumentRevision`）标识一份确定的文件及其解析结构，包含按阅读顺序排列的章节和段落。本机文件可以不关联作品或版本。换文件或校正内容会产生新修订。改变分章或分段规则时，需显式迁移位置，无法确认映射时请读者重新定位。

默认只在当前页面临时阅读。主动选择本机续读后，使用原始文件字节的 SHA-256 小写十六进制摘要作为本机 `revisionId`，放在存储键中。改名不影响匹配，换行、编码或任何字节变化都会匹配到不同的键。保存值不含文件名、原文、标题、摘录、账户资料或凭据。本机记录由该浏览器的同源页面共享，不绑定账户。摘要不作为服务端授权凭据。

位置由修订和 `Anchor = {spineIndex, blockId, graphemeOffset}` 共同确定。三个字段都必须是从 0 开始的非负安全整数。

| 字段 | TXT 规则 |
| --- | --- |
| `spineIndex` | 按阅读顺序计算的章节序号。无标题的单章为 0。 |
| `blockId` | 章内原始正文段落序号。每个非空正文行一段，标题和空白行不占号。跨页不重新编号。 |
| `graphemeOffset` | 段内字素偏移，小于该段字素数。组合字符 `e` 加 U+0301 计为一个字素。仅有标题的章节只接受 `(blockId, graphemeOffset) = (0, 0)`。 |

重排时查找包含原位置的页。每页中段落片段的偏移区间为左闭右开，恰好在分页点的位置归下一页。相同的句子可以出现在不同章节或不同段落，按三元组区分。字号、屏宽和显示页码不参与存储。越界位置返回 `null`，不猜测相似句子。

## v1 页码迁移到 v2

1. 临时阅读不读取或写入续读记录。主动保存时，先查 `loreatlas.reader.v2.<revisionId>`。只有 v2 缺失才尝试同一摘要下的 `loreatlas.reader.v1.<revisionId>`。
2. v1 的 `page` 和 `bookmarks` 均为零基页码。用原分页器重建旧页首，目标 900 字素、上限 1200 字素和每页 60 个段落片。逐个转换为锚点，按阅读顺序排序并去重。同一显示页可有多个不同书签。
3. v2 只保存 `{anchor, bookmarks: Anchor[]}`。先写入 v2，成功后才清理旧键。若记录无法解析、任一位置越界或迁移不确定，保留原记录并提示读者，本次临时阅读。存储或摘要不可用时允许继续阅读。

合成样本按行依次为「第一章」「同一句。」「第二章」「同一句。」。旧分页共两页。第二页开头位于第二章，同一句在第一章出现过也不影响结果。

```json
{"page":1,"bookmarks":[1,0,1]}
```

迁移后，v2 在同一摘要下保存第二章的页首和两个不同的书签。

```json
{
  "anchor": {"spineIndex":1,"blockId":0,"graphemeOffset":0},
  "bookmarks": [
    {"spineIndex":0,"blockId":0,"graphemeOffset":0},
    {"spineIndex":1,"blockId":0,"graphemeOffset":0}
  ]
}
```

同一例中，旧页码 `2`、第二章 `blockId=1` 或 `graphemeOffset=4` 都越界。即使页数相同，也不能跨摘要迁移。单元测试见 [reader-anchor.test.mjs](../apps/web/tests/reader-anchor.test.mjs) 与 [reader-position.test.mjs](../apps/web/tests/reader-position.test.mjs)。

## 后续服务的用途授权草案

服务端位置需显式携带服务端修订 ID，不能依赖显示页码。授权记录 `Grant` 按主体、修订、用途、证据、目的地、有效期和撤销时间判定。以下仅为合成合同样例。

```json
{
  "subject": "account:example",
  "revisionId": "revision-example",
  "uses": ["read"],
  "evidenceRef": "evidence-example",
  "destination": "site",
  "expiresAt": "2030-01-01T00:00:00Z",
  "revokedAt": null
}
```

本人私有、指定用户与站内许可分别核验。可用用途包括 `read`、`host`、`sync`、`ocr`、`translate`、`sendExternal`、`embed`、`context`、`export`。每项单独授权。对上例，只有主体、修订和目的地匹配、依据有效、未到期且未撤销时才允许阅读。翻译和外发均拒绝。到期时刻起、跨账户、缺证据或撤销后拒绝访问。只有书目元数据的作品没有可读修订。显示、入队、派发、取回、索引和导出前均复验相应用途。

错误沿用 `{"error":{"code":"…","message":"…"},"requestId":"…"}`，不能泄露文件、证据原件或他人资源。下表约定后续协议，浏览器本机定位失败不会发起 HTTP 请求。

| HTTP 状态与错误码 | 处理 |
| --- | --- |
| 400 `INVALID_REQUEST` | 位置格式无效或越界，重新选择位置。 |
| 404 `DOCUMENT_NOT_FOUND` | 修订不存在或不属于当前可见范围，不揭示其是否存在。 |
| 403 `USE_NOT_GRANTED` | 可见修订缺少当前用途的有效许可，停止该操作。 |
| 409 `REVISION_MISMATCH` | 位置和当前修订不匹配，重新定位或确认迁移。 |
