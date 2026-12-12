# 阅读合同

本机 TXT 与 EPUB 采用同一套修订与位置约定。新增文档授权摘要只返回当前可见的修订及获准用途。[上传与授权原件](document-import.md)使用独立接口。跨设备同步见下文，须由读者主动启用。现有书目合同见 [contract.md](contract.md)，操作说明见[本机阅读](local-reader.md)。

## 修订与位置

一个作品可以有多个出版版本。文件修订（`DocumentRevision`）标识一份确定的文件及其解析结构，包含按阅读顺序排列的章节和段落。本机文件可以不关联作品或版本。换文件或校正内容会产生新修订。改变分章或分段规则时，需显式迁移位置，无法确认映射时请读者重新定位。

默认只在当前页面临时阅读。访客主动选择本机续读后，使用原始文件字节的 SHA-256 小写十六进制摘要作为本机 `revisionId`，放在存储键中。改名不影响匹配，换行、编码或任何字节变化都会匹配到不同的键。保存值不含文件名、原文、标题、摘录、账户资料或凭据。本机记录由该浏览器的同源页面共享，不绑定账户。已登录用户可临时阅读，确认登录后会关闭先前的访客续读。摘要不作为服务端授权凭据。

位置由修订和 `Anchor = {spineIndex, blockId, graphemeOffset}` 共同确定。三个字段都必须是从 0 开始的非负安全整数。

| 字段 | TXT 规则 |
| --- | --- |
| `spineIndex` | 按阅读顺序计算的章节序号。无标题的单章为 0。 |
| `blockId` | 章内原始正文段落序号。每个非空正文行一段，标题和空白行不占号。跨页不重新编号。 |
| `graphemeOffset` | 段内字素偏移，小于该段字素数。组合字符 `e` 加 U+0301 计为一个字素。仅有标题的章节只接受 `(blockId, graphemeOffset) = (0, 0)`。 |

PDF 以原页为定位单位，`spineIndex` 取原页号减一，`blockId` 与 `graphemeOffset` 均为零。框选坐标相对于显示页归一化，只在当前页面内存使用。

EPUB 的 `spineIndex` 按实际保留的书脊章节排序，`blockId` 来自提取的正文段落，目录与脚注通过同一三元组定位。若旧 TXT 含 U+302A 至 U+302F 组合声调符，旧分页器和新字素计数可能不同，保留旧记录并提示重新定位。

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

## 文档授权摘要

`GET /api/v1/works/{id}/access` 支持匿名请求和已有的会话 Cookie。服务端从会话判断账户，客户端不提供账户编号。无会话或失效会话只能看公开授权。响应禁止缓存。已存在作品无可见正文时返回 HTTP 200 和 `[]`，这也是现有元数据种子的预期结果。

以下为合成响应样例。

```json
[{"workId":"work-a","editionId":"edition-a","revisionId":"01234567-1234-4567-89ab-0123456789ab","uses":["read","translate"]}]
```

- 每个修订只返回一次，按服务端随机生成的 `revisionId` 升序排列。仅返回当前可读修订。每项的 `uses` 按 `read`、`host`、`sync`、`ocr`、`translate`、`sendExternal`、`embed`、`context`、`export` 的顺序列出实际获准用途。响应不包含文件地址、摘要、账户标识、授权材料、凭据或外发目标。
- `400 INVALID_REQUEST` 表示作品编号格式有误，`404 WORK_NOT_FOUND` 表示作品不存在。单一作品对当前访问者可见的修订超过 100 时返回 `413 ACCESS_CAPACITY_EXCEEDED`，不静默截断。错误体沿用 `{"error":{"code":"…","message":"…"},"requestId":"…"}`。
- 摘要只用于发现可用操作。读取、处理、导出及向外部发送时必须分别复核修订与授权。`sendExternal` 还要求明确匹配目标标识。翻译不蕴含外发、导出或向量化权限。

### 数据与授权生命周期

Flyway V6 追加 `document_revisions`、`document_grants` 和 `document_grant_uses`，初始均为空。`DocumentGrantService.register` 只向受控的内部代码开放。V7 通过导入完成事务登记新修订及其许可。录入方负责事先人工核实许可，`evidenceRef` 只做非空、格式检查及追踪，服务不会验证许可文件真实性。任何录入失败均回滚。

私有修订限文件所有者，非私有修订可以明确授予特定账户或公开访问者。授权从 `grantedAt` 生效，达到 `expiresAt` 或被撤销后立即失效。关联版本的作品、语言、书名、出版方、译者和 ISBN 必须仍与登记时一致。重导元数据不会给其他版本带来权限。只读用途不自动产生其他用途。

[恢复到新库](backup-restore.md)时，旧快照中尚未撤销的授权全部隔离，保留已撤销的原时间。重新开放须按当前授权证据复核后重新登记。目录继续保持 `siteReadable=false`，公开来源仍仅允许元数据。正式中文版本标记也保持独立。

## V8 跨设备状态

必须配置文档密钥。登录读者请求 `POST /api/v1/me/documents/links` 时发送 `consent: true` 与以下一项。响应为随机私有修订 ID 或原托管修订 ID。

- 本机 `matchKey` 为 UTF-8 字符串 `loreatlas:v1:<accountId>:<fileSHA256>` 的 SHA-256。两次摘要均使用小写十六进制。每个账户最多 500 个本机引用，同一引用复用，无上传记录。服务端只校验坐标范围，不持有本机原件，重新选书后浏览器校验实际位置。
- 托管 `revisionId` 限本人导入且可读、可托管和可取回的修订。仅对有效的所有者授权增加 sync。公开版本不参与。启用同步不授权模型或识别处理。

`GET /api/v1/me/documents/{id}/state` 返回 version、anchor、annotations 和 deleted。首版为 0，位置为空。每次读写复验 read 和 sync。网页读请求附会话 CSRF 令牌以防串号。两种写请求均要求会话、Origin 和 CSRF。

`PUT` 同路径提交 expectedVersion、随机 mutationId、当前位置和 changes 数组。TXT、EPUB 使用章、段、字素偏移，PDF 使用从零开始的原页序号，另两项为零。托管文件还校验上传时记录的清单。每次最多提交 128 个不同 ID 的增量，整个请求最多 64 KiB。bookmark 含位置，note 还包含最多 2000 个 UTF-16 单元的非空文本，delete 只带 ID 和类型。本机引用的 changes 必须为空。

按账户与修订加行锁，保存加密状态、单调版本和最近 256 个操作摘要回执。相同写入重放只返回最新状态。版本落后、复用回执 ID 改写内容或试图复活已删标注时返回 409 与当前状态，禁止自动覆盖。每个修订最多 500 条有效标注、4096 个删除标记，序列化状态最多 512 KiB。删除修订级联删除状态和回执，恢复演练隔离旧授权。

本机扫描页校正按原始摘要、原页号及校正块数组生成独立 SHA-256 修订号。块记录归一化框、文本、引擎、语言和分数。仅在页面内使用，原件进度仍指向原 PDF 页码。下载的 TXT 是独立文件，不迁移或上传旧标注。
