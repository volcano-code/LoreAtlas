# OpenAPI 契约与验证

当前分支在 M7 / v0.7.0 的基础上增加书目图谱、文档授权摘要和分片导入接口，业务端点使用 [OpenAPI 3.1.0](https://spec.openapis.org/oas/v3.1.0.html) 描述。

| 文件 | 内容 | 生成方式 |
|---|---|---|
| `openapi/catalogue.json` | Java 共 78 项操作，涵盖目录、完整快照、书目图谱、文档授权摘要、分片导入和取回、阅读状态与标注、术语版本与匹配、账号、书架、管理导入、纠错、审核、公开历史、阅读路线、保存计划与持久运行 | `scripts/export-openapi.py` 显式构建，配套控制器路由与实栈响应检查 |
| `openapi/agent.json` | Python 共 6 项业务操作，包括存活和依赖就绪、推荐能力配置、各用途模型配置、同步推荐与 NDJSON 执行流 | 从实际 `create_app().openapi()` 导出 |

文件可导入支持 OpenAPI 的 API 客户端。Java 文件当前随源码分发，没有单独托管 Swagger UI；Python 自带 `/openapi.json`，与导出文件来自同一个应用。
两份导出文件的 `info.version` 均为 `0.7.0`。操作数由提交文件中的 HTTP 方法统计，测试通过数量另由本轮验收报告记录。

## 本机翻译与双语校订

[翻译任务](translation.md)包括预估、确认、任务控制、计量、断点事件及独立管理员回执核对。[双语译审](translation-review.md)包括对齐、改译、历史、重译预览与授权导出。[个人词表](glossary.md)支持 CSV 预览和私有保存。内部翻译进程单独监听回环地址，未挂载在公开 Agent 或 Web 代理上。

## 原件导入和取回

阅读器通过 `POST /api/v1/me/documents/links` 明确启用同步，`GET` 和 `PUT /api/v1/me/documents/{id}/state` 读取或保存当前版本。写入须校验会话、Origin 和 CSRF。状态写入的 409 直接返回当前 ReadingState，客户端须显式解决冲突。字段和容量见[阅读器合同](reader-contract.md)。

`/api/v1/imports` 下的六项操作与书目管理的 `/api/v1/admin/imports` 隔离。分片 PUT 和 GET 的成功文件内容为 `application/octet-stream`，用 `X-Part-SHA256` 校验。PUT 成功返回 JSON 上传进度。私有列表和原件 GET 可附当前会话的 `X-CSRF-Token` 绑定读取账户。参见[文件合同](document-import.md)。

## 逐章阅读与删除

`GET /api/v1/documents/{id}/chapters/{n}` 的 id 是文件修订编号。n 从 0 开始。返回 DocumentChapter，含当前章的段落、标题、格式、索引、总数、私有标志和最晚取阅时间。PDF 的 image 字段是单页 JPEG 的 Base64 数据，其他格式为 null。`GET /api/v1/documents/{id}/permit` 只返回当前权限到期时间与私有标志。两个读取端点支持匿名公开授权，携带 X-CSRF-Token 时会话必须匹配。不可见、越界和失效均返回 404，解析容量超限为 413，文档异常为 422，解析器忙或密钥缺失为 503。

`DELETE /api/v1/me/documents/{id}` 使用会话、Origin 和 CSRF。成功返回 200 与 purgeId。仅所有者可删除或重放。清理完成后相同请求仍返回原回执。详细边界见[阅读合同](reader-contract.md)。

## 文档授权摘要

`GET /api/v1/works/{id}/access` 返回 `DocumentAccessList`。未登录或会话失效时按匿名请求判断。返回范围及错误码见[阅读合同](reader-contract.md)。`scripts/check-contracts.py` 检查必须具有 `read`、禁止私有字段、限制可见条数和用途去重。`scripts/smoke.py` 校验默认无授权、错误作品编号和不存在的作品。新增接口不影响源数据的元数据限制。

## 书目图谱

公开只读端点 `GET /api/v1/graph?entity=horus-lupercal&category=30k&depth=2&limit=20` 返回 `BibliographicGraph`。`entity` 必填，`category` 省略或为空时不限制分类。深度 1 仅返回根实体及关联作品，默认深度 2 增加所选作品中的其他实体。`limit` 仅限制作品数，范围 1–40，默认 20。

`GraphNode` 区分 `entity:` 和 `work:` 两类节点。实体的 `category`、`chineseTitleStatus`、`verifiedChinese` 必须存在且为 null。作品保留译名状态和中文版本核实结果。`GraphEdge` 的 ID 为 `relation:<作品 ID>:<实体 ID>`，方向从实体到作品，证据引用随响应返回的 `sources`。同书关联不能证明情节关系。

参数错误或分类不匹配返回 400，根实体不存在返回 404，证据失效返回 409，完整快照超限返回 413，内部异常返回 500。响应均沿用统一错误结构。具体错误码、截断规则与示例见[图谱合同](graph-contract.md)。

## M7 就绪与存活

新增 Java `GET /api/v1/health/live` 和 `GET /api/v1/health/ready`、Python `GET /ready`。
原有 Java `/api/v1/health` 与 Python `/health` 保持兼容。Java 版本来自 Maven 构建信息；缺失时明确为 `unknown`。
`live` 不访问数据库；`ready` 在应用完成启动、数据库和核心表可用时返回 200，否则返回 503。
这两种 `ready` HTTP 状态都返回各自就绪 schema，不返回通用错误体；不附带 SQL、内部地址或凭据。

Java ready 的 `checks` 为 `startup/database/schema/backgroundWorker/agentStartup`，字段枚举见导出的 `ServiceReadiness`。
前三项决定 API 是否可用；后台任务开关和 Agent 启动状态单独展示，避免 API 与 Agent 健康检查互相等待。
Python `/ready` 通过限定大小和总时限的请求检查 Java 同版本就绪，返回 `checks.catalogue=up|down|busy`；不执行推荐图，不调用模型。

Java 后台 worker 在每次 Java 进程启动后先等待 Agent 同版本就绪，首次通过才认领 queued。
门槛通过后仍按 M6 的执行失败与租约恢复语义处理，不把运行中依赖故障无限期变成队列等待。
`LOREATLAS_RUN_WORKER_ENABLED=false` 是明确的维护模式，此时就绪接口显示 worker 与 gate disabled。
详见 [本机部署与故障定位](local-deployment.md)。

## M6 持久运行与事件流

新增 7 项 Java 操作：创建、列表、详情、取消、删除、JSON 事件和 SSE 订阅；Python 新增 `/v1/recommendations/stream`。请求与响应字段、游标、并发额度和终态语义详见 [run-contract.md](run-contract.md)。Java 与 Python 的流式成功媒体类型分别是 `text/event-stream` 和 `application/x-ndjson`；响应头发送前的失败仍使用 JSON 错误封装。SSE 数据用 `RunEvent` schema 验证，不能把整个事件流按普通 JSON 响应解析。

Flyway V5 仅新增运行记录、事件与调度锁。相同幂等键重试返回原记录，初次创建才固定书架排除；两条活跃任务、100 条历史、全局队列及执行额度由数据库约束路径检查。取消与完成只允许一个终态，服务重启不自动重试已认领的模型调用。

## M5 阅读路线与计划操作

新增 8 项 Java 操作，完整请求和响应定义见 [reading-plan-contract.md](reading-plan-contract.md)。路线数据随 API 部署，账户计划写入 PostgreSQL；这组端点不调用推荐模型。

升级只自动应用 Flyway V4 计划表迁移，保留原账户、会话、书架和纠错记录；既有目录受 `initializeIfEmpty` 保护。管理员需先检查新种子与人工修订的冲突，再显式导入 38 部目录。未导入所需引用时，新路线可合法返回 `available=false`，不表示服务启动失败。

| 方法与路径 | 主要行为 | 访问条件 |
| --- | --- | --- |
| `GET /api/v1/reading-routes` | 按 `category`、`entity` 筛选路线，保留不可用条目及原因 | 公开 |
| `GET /api/v1/reading-routes/{id}` | 读取顺序、作品、证据、来源和当前修订 | 公开；引用失效返回 409 |
| `POST /api/v1/reading-plans/preview` | 用访客提交的已读 ID 预览目标前缀，无写入 | 公开 |
| `POST /api/v1/me/reading-plans/preview` | 只使用当前账户的服务端书架计算进度 | 会话、精确 Origin、CSRF |
| `POST /api/v1/me/reading-plans` | 校验 `expectedRevision` 后保存不可变快照，等价请求去重 | 会话、精确 Origin、CSRF |
| `GET /api/v1/me/reading-plans` | 读取自己的计划和当前书架进度 | 会话 |
| `GET /api/v1/me/reading-plans/{id}` | 读取自己的单条计划及 `stale` 标记 | 会话 |
| `DELETE /api/v1/me/reading-plans/{id}` | 删除自己的计划，保留书架 | 会话、精确 Origin、CSRF |

访客预览请求包含 `routeId`，可选 `targetWorkId`、`chineseOnly` 和最多 500 个 `completedWorkIds`。账户预览不接受客户端已读列表；提交该额外字段不会覆盖服务端进度。省略目标时选最后一步，指定目标时返回从起点到目标的全部步骤，目标之外的作品不计入计划进度。

`PlanPreview.status` 为 `ready`、`blocked` 或 `completed`；步骤状态为 `read`、`next`、`pending` 或 `unavailable_zh`。当中文条件下任何未读步骤缺少已核实中文版本时，`blockers` 给出缺项，`nextWorkId=null`，步骤仍保留。已读作品不再成为中文阻碍。这里的中文核实与全文可读性独立。

保存返回 HTTP **200** 和 `{created, plan}`：首次 `created=true`，相同账户／路线／目标／中文条件／修订重放为 `created=false` 并返回同一计划。去重不使用导入接口的 `Idempotency-Key`。每账户最多 20 条计划，单份计划元数据最多 256 KiB；去重、容量与书架状态在同一加锁事务中检查。

`revision` 是路线定义及全部引用作品、实体、来源的内容 SHA-256，目标前缀的保存仍绑定整条路线。`expectedRevision` 要求 64 位小写十六进制。只修改关联来源说明也会改变修订；无关目录变化不影响修订，完全恢复相同内容时指纹也恢复。

保存后的 `SavedPlan` 包含 `id`、`createdAt`、`stale` 和 `plan`。书目和来源保持保存时的快照，进度按当前账户书架重新计算。`stale=true` 提示当前路线或依赖已变化，不静默替换历史快照。所有 `/me` 操作按会话账户隔离，他人的计划返回 404；私有响应为 `Cache-Control: no-store`。

| 状态 / 错误码 | 含义与客户端处理 |
| --- | --- |
| 400 `INVALID_REQUEST` | 非法筛选、目标不属于路线或修订格式不合法；修正请求 |
| 404 `ROUTE_NOT_FOUND` | 路线 ID 不存在 |
| 409 `ROUTE_UNAVAILABLE` | 当前作品、主题或来源引用失效，不能返回部分路线 |
| 409 `READING_PLAN_STALE` | 保存前修订改变；重新预览后再保存 |
| 422 `READING_PLAN_BLOCKED` | 当前中文条件存在未读版本缺口；调整条件或补齐证据 |
| 422 `READING_PLAN_LIMIT` | 账户已有 20 条计划；删除不再需要的计划后重试 |
| 413 `READING_PLAN_CAPACITY_EXCEEDED` | 序列化计划元数据超出 256 KiB，不返回截断快照 |
| 404 `READING_PLAN_NOT_FOUND` | 计划不存在、已删除或不属于当前账户 |

会话、Origin、CSRF 与请求大小检查继续使用既有统一错误封装。当前引用本身超过容量时，路线列表会报告不可用，详情使用 `ROUTE_UNAVAILABLE`；上表的计划容量错误用于超大的实际计划响应或保存快照。

## 生成与检查

从项目根目录执行，先安装已锁定的 Python 开发依赖：

```bash
cd apps/agent
uv sync --frozen
uv run --frozen python ../../scripts/export-openapi.py
uv run --frozen python ../../scripts/check-contracts.py
```

`export-openapi.py` 无需启动服务或访问网络。`check-contracts.py` 执行五类检查。

1. 使用 OpenAPI 校验器检查规范结构和引用。
2. 将重新生成的文件与提交文件逐字比较，发现过期快照。
3. 提取 Java 控制器的映射，与规范中的方法、路径逐项比较，发现漏掉的端点。
4. 将完整种子数据放入 `Dataset` schema，验证当前作品、来源、关系、版本的结构；检查 Python 的 422 文档使用实际错误封装。
5. 使用合成样例验证图谱节点类型、ID 前缀、边方向，以及证据列表非空和去重约束。

M5 的当前种子为 38 部作品，读取的 JSON 结构仍遵循既有目录合同。路线文件的步骤数量、类别、作品外键和证据交集另由 `python3 data/validate_routes.py` 检查；OpenAPI schema 验证不会代替这些跨记录约束。

Java 契约不是反射生成的完整方法语义，路由覆盖检查也不能自动发现所有字段逻辑变化。因此实栈 HTTP 验收还会检查真实响应。

## 实际响应校验

`scripts/contract_support.py` 将真实请求方法、路径和响应状态映射到对应 schema，使用 JSON Schema 2020-12 验证响应。路径参数和查询参数均能正确匹配。

`npm run test:stack` 使用 Agent 虚拟环境执行 `scripts/verify-stack.py`，自动开启此验证。六组 HTTP 脚本分别检查目录和图谱、账号、纠错、检索、阅读计划、持久运行。

独立运行前，请在专用测试集群启动服务，确认所有地址均指向隔离实例。纠错与阅读计划检查需要通过环境变量 `LOREATLAS_ADMIN_TOKEN` 注入该实例的管理凭据。阅读计划脚本会临时修改来源说明并恢复原目录，用于检查修订失效与历史证据保留。完整实栈入口限制数据库名为 `loreatlas_e2e`。从项目根目录执行以下命令，每次使用新的报告目录。

```bash
(
  set -e
  report_dir="$(mktemp -d "${TMPDIR:-/tmp}/loreatlas-smoke-XXXXXXXX")"
  echo "$report_dir"
  export LOREATLAS_VALIDATE_CONTRACTS=1
  apps/agent/.venv/bin/python scripts/smoke.py --output "$report_dir/system-smoke.json"
  apps/agent/.venv/bin/python scripts/account-smoke.py --output "$report_dir/account-smoke.json"
  apps/agent/.venv/bin/python scripts/review-smoke.py --output "$report_dir/review-smoke.json"
  apps/agent/.venv/bin/python scripts/retrieval-smoke.py --output "$report_dir/retrieval-smoke.json"
  apps/agent/.venv/bin/python scripts/reading-plan-smoke.py --output "$report_dir/reading-plan-smoke.json"
  apps/agent/.venv/bin/python scripts/run-smoke.py --output "$report_dir/run-smoke.json"
)
```

契约校验错误只记录操作、状态和违反的 schema 关键字，不输出响应内容，以防会话、CSRF 或其他私有数据进入日志。

当前门禁覆盖 HTTP 脚本实际走到的成功和失败响应，并不声称枚举了每个端点的每一种错误组合。复杂字段依赖、外键、并发、幂等和事务回滚由 Java 集成测试检查。
`reports/verification-m7.md` 仅记录历史 M7 结果。图谱和当前回归结果请以对应提交的验证记录为准。

## 重要约定

- 导入采用 `WorkInput` 与 `Relation`；读取返回 `Work` 与 `RelationView`，后者包含人物／派系展示名称和类型。不能把读取 DTO 原样回传导入。
- `SessionCookie`、`CsrfToken` 和 `AdminToken` 分开描述。普通用户登录不会获得管理员权限。
- 所有账号修改操作要求精确的 `Origin`。登录、注册在已有会话时也要求对应 CSRF；匿名退出仍要求 Origin。
- M1/M2 的无效请求通常为 `400 INVALID_REQUEST`；M3 纠错的字段、引用、分页校验为 `422 VALIDATION_ERROR`。全局错误封装均为 `{ error, requestId }`。
- `baseRevision` 是内容指纹，具有前置条件语义，不是修订序号。恢复成完全相同的内容后指纹也相同。
- Python 推荐结果中的 `work`、`constraints` 仍为开放结构；Java 返回的作品结构在 Java 契约中完整定义。尚未生成全栈强类型客户端。
- M4 的 `strategy/execution/trace` 与可选 `retrieval` 描述实际执行。`toolCalls` 只统计目录 HTTP 请求；本地检索动作和模型尝试分别计数。`retrieval:null` 表示没有评分报告。
- 能力接口中的 `llmConfigured` 仅表示已配置，不证明外部模型调用成功。实际运行看 `modelCalls/stopReason`；来源相关生成始终关闭。
- M5 路线、预览和保存是 Java 业务操作，不增加 Python 操作数。本轮无模型密钥、外部模型调用为 0；账户计划快照不会发送给模型。
- 请求体字节上限在 `x-max-body-bytes` 扩展中标明；JSON Schema 字符上限与 HTTP 字节上限分别执行。

修改 API 时，应同步更新代码、字段／错误说明、导出文件和与行为相关的测试；只更新文档快照不能代替运行验证。
