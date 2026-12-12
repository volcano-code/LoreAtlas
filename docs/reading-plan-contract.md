# M5 阅读路线与保存计划合同

本文件扩展 M4。Java 拥有目录读取、计划写入和账户权限；Python 的五种检索策略保持兼容。路线是有出处的编辑整理，不是模型生成的剧情时间线，也不承诺必须按唯一顺序阅读。

## 路线定义

`data/reading-routes.v1.json` 随应用作为只读资源打包：

```json
{
  "schemaVersion": 1,
  "datasetVersion": "2026-10-22.m5",
  "routes": [{
    "id": "horus-opening",
    "title": "荷鲁斯之乱：开篇三部",
    "category": "30k",
    "entityIds": ["horus"],
    "summary": "原创的书目范围说明。",
    "orderBasis": "publisher_series",
    "orderExplanation": "顺序依据说明；不称作剧情年代顺序。",
    "sourceIds": ["existing-source-id"],
    "steps": [{"workId": "horus-rising", "reason": "原创的本步骤说明。", "evidenceIds": ["existing-source-id"]}]
  }]
}
```

以上仅为格式示例，实际ID和来源以数据文件为准。`orderBasis` 为 `publisher_series`、`publisher_collection` 或 `editorial`。最多20条路线，每条2–12个唯一作品，固定列表顺序就是本路线的阅读顺序。所有来源必须存在、允许metadata；步骤证据必须属于该作品来源；作品类别与路线一致。实体标签只声明路线主题，不要求每一步均以该角色为主角。

路由修订 `revision` 为规范化路线定义、所引用的完整作品、展开实体及来源的 SHA-256；无关书目变化不改变该路线修订。目录导入或纠错使引用不再有效时，路线不可预览和保存，不能忽略失效步骤。

## 公开读取和访客预览

- `GET /api/v1/reading-routes?category=&entity=`：`{items:RouteSummary[],total}`。无效分类返回400，未知实体返回空列表。`RouteSummary={id,title,category,entityIds,summary,orderBasis,orderExplanation,stepCount,available,unavailableReason,revision}`；不可用路线保留并明确原因，revision可为null。
- `GET /api/v1/reading-routes/{id}`：`RouteDetail`，等于摘要加`steps:[{position,work,reason,evidenceIds}]`、`sources:Source[]`。未知404；已知但引用失效409 `ROUTE_UNAVAILABLE`。
- `POST /api/v1/reading-plans/preview`：`{routeId,targetWorkId?,chineseOnly?,completedWorkIds?}`。仅计算、没有写入；访客已读ID最多500个，合法slug且去重。未知已读ID不参与当前路线进度。目标必须是路线中的作品；省略时为最后一部。目标之后的步骤不进入计划。

`PlanPreview={routeId,routeTitle,category,orderBasis,orderExplanation,revision,targetWorkId,chineseOnly,status,steps,sources,nextWorkId,completedCount,totalSteps,blockers,warnings}`。

`steps=[{position,work,reason,evidenceIds,state}]`；state为 `read`、`next`、`pending`、`unavailable_zh`。`blockers=[{workId,code,message}]`。status为 `ready`、`blocked`、`completed`。

已读步骤保留可见并计入completedCount。只看已核实中文时，任何未读步骤没有已核实中文版本，整条目标路线为blocked，nextWorkId为null，不删除步骤以伪装完整计划。全部读完为completed；其余无阻碍为ready，第一个未读步骤为next。中文版本核实不代表站内全文可读。

## 账户计划

所有`/me`接口要求有效会话、no-store。POST/DELETE同时执行现有Origin与CSRF检查。所有读取、删除按account_id隔离；其他账户ID返回404。

- `POST /api/v1/me/reading-plans/preview`：`{routeId,targetWorkId?,chineseOnly?}`；已读状态只从服务端书架读取；客户端completedWorkIds不可覆盖。
- `POST /api/v1/me/reading-plans`：`{routeId,targetWorkId?,chineseOnly?,expectedRevision}`；要求与预览相同的64位SHA修订；变化409 `READING_PLAN_STALE`；blocked返回422 `READING_PLAN_BLOCKED`。返回`{created:boolean,plan:SavedPlan}`，200；同账户、路线、目标、中文条件、修订的相同请求返回已有计划，不重复创建。
- `GET /api/v1/me/reading-plans`：`{items:SavedPlan[],total}`，每账户最多20条，以createdAt倒序、ID稳定次序。
- `GET /api/v1/me/reading-plans/{id}`：`SavedPlan`。
- `DELETE /api/v1/me/reading-plans/{id}`：204；删除后允许重新保存同一路线。

`SavedPlan={id,createdAt,stale,plan:PlanPreview}`。数据库保存创建时的路线、作品及来源快照（最多256KiB）；读取时按当前服务端书架重新计算步骤进度，不能用创建时已读状态冒充当前状态。`stale`比较当前路线修订，引用失效也为true；过期计划保留历史书目和来源并展示重新预览入口，不静默改写历史。计划本身不可修改，进度通过现有书架修改；immutable计划删除无版本竞争。最大20条校验和去重在同一账户行锁保护的事务内完成；容量422 `READING_PLAN_LIMIT`。

## 前端与验收

新增`/routes`、`/routes/[id]`、`/plans`；导航可通过书库、推荐页或书架进入，保留现有视觉语言和移动布局。访客可以预览，保存明确要求登录。登录切换时清除/取消旧账户计划请求，不写浏览器持久存储。所有状态、来源和顺序依据显示实际API结果。

有意义的验证包括：严格目标前缀、中文阻碍不删除、已读进度、来源失效、修订敏感性、跨账户不可读、Origin/CSRF、并发去重与容量、保存后来源变化标记过期、重启持久性、移动端以及会话切换。
