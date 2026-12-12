# 战锤术语库

`/glossary` 的首版 `warhammer-1` 取自 `data/catalogue.v1.json` 的 2026-10-22.m5 快照。共 24 个人物和派系，按世界拆为 26 条。高崔克和死亡守卫各有两组出处。每条引用对应世界中已核对的实体关联证据。中文名、别名只供参考，不代表出版方核定译名。无资料支持的人物阵营留空。派系条目的 faction 使用派系自身编号。当前网页浏览首版，其他发布版本和个人选择通过 API 使用。

## 发布与锁定

- `GET /api/v1/glossaries/{version}` 按版本读取。私人版本仅本人可见，其他读者得到 404。可用 X-CSRF-Token 绑定当前会话。
- `POST /api/v1/admin/glossaries` 需要独立的 X-Admin-Token。提交 version 和 1–256 条完整 terms。版本名不能以 personal- 开头。单次至多引用 256 个有元数据许可的来源。管理员须人工复核来源与译名的关系。状态 working 表示参考，reviewed 表示经过编辑审核。书卷限定必须同时给出所属世界。既有版本不可覆盖，重复编号返回 409。
- `POST /api/v1/me/glossaries` 的请求示例为 ${"baseVersion":"warhammer-1","preferredIds":["horus-lupercal-30k"]}`。仅允许选择指定公开版本中已有的 1–64 个词条。返回以 personal- 开头的新版本号，重复选择相同集合返回原编号。每个账户最多 256 个版本，只存选择的编号和基准版本。个人接口均要求登录、允许的 Origin 和 CSRF 校验。

## 文档匹配

`POST /api/v1/me/documents/{id}/terms` 的 id 为托管文件修订号。请求只传定位和词表版本，服务端按 read 与 host 授权读取，返回前复查。当前操作只查词，未提供翻译、导出或模型外发许可。

```json
{
  "glossaryVersion": "warhammer-1",
  "sourceIds": [{"spineIndex": 0, "blockId": 0}]
}
```

每次 1–32 个同章不重复段落，总长最多 65536 个 UTF-16 单元。返回数组中每项包含 sourceId、start、end、status、translation、termIds。区间左闭右开，使用原段 UTF-16 偏移，不能直接当作阅读器字素坐标。最多 256 个命中，每处最多 32 个候选。超限返回 413，不截掉歧义项。

1. 按修订绑定时的世界、书卷过滤候选。V10 为历史修订补记当前世界。未绑定书目的文件仅用全局条目。
2. 从左到右选择最长且不重叠的原名或别名。忽略拉丁字母大小写，并检查单词边界。Sons of Horus 优先于 Horus。
3. 同一处依次采用个人明确选择、作品限定、世界限定、全局。同级存在不同译名时，状态为 review_required，translation 为 null，保留候选编号。相同译名合并出处。
4. 新任务须固定修订号、段落位置和确切的词表版本号。重新发布或修改偏好不改变旧版本。授权失效后，旧版本号不能绕过文档权限。

[OpenAPI](openapi/catalogue.json)　·　[阅读器契约](reader-contract.md)　·　[备份与恢复](backup-restore.md)
