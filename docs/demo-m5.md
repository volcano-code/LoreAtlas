# M5 演示指南：从书目推荐到可保存的阅读计划

版本：**0.5.0**。本指南给出操作步骤与预期行为，实际执行结果和测试数量以 `reports/verification-m5.md` 为准。未执行的全栈、容器或外部模型检查不能仅凭本指南记为通过。

## 演示目标与当前数据

核心演示路径是：找到有来源的路线 → 选择目标 → 检查中文版本和已读进度 → 保存账户计划 → 更新书架 → 核对当前进度与历史证据。

| 项目 | 当前种子 |
| --- | ---: |
| 独立长篇小说 | 38 |
| 中古 / AOS / 30K / 40K | 8 / 11 / 7 / 12 |
| 来源 / 人物与派系 / 关系 | 35 / 24 / 63 |
| 版本记录 | 19 |
| 已核实正式中文版本 | 4 |
| 阅读路线 / 步骤 | 7 / 19 |
| 站内全文 | 0 |
| 本轮外部模型调用 | 0；未配置模型密钥 |

路线来自版本化书目整理，顺序依据独立展示。出版系列编号、合集收录顺序、编辑建议都不能自动解释为统一剧情年代。资料核查记录见 [data-sources.md](data-sources.md) 与 `data/source-audit.m5.json`。

## 启动与升级准备

完整安装与 Docker Compose 方式见 [根 README](../README.md)。本机开发需要 JDK 21、Maven 3.9+、Node.js 22、Python 3.12 与 uv。以下三个终端均从仓库根目录开始：

```bash
# 终端 1：H2 本地开发模式
cd apps/api
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

```bash
# 终端 2：推荐服务
cd apps/agent
uv sync --frozen
uv run --frozen uvicorn loreatlas_agent.api:app --host 127.0.0.1 --port 18081
```

```bash
# 终端 3：前端
cd apps/web
npm ci
npm run dev
```

浏览器打开 `http://localhost:3000`。业务 API 为 `http://localhost:18080`，推荐服务为 `http://localhost:18081`。如果使用其他浏览器访问域名，`LOREATLAS_ALLOWED_ORIGINS` 必须精确包含该 Origin。

空目录会自动初始化种子；`initializeIfEmpty` 保护已有目录，M4 数据库不会在重启时自动被 38 部新种子覆盖。Flyway V4 只新增账户计划表，保留原账户、会话、书架和纠错记录。

升级现有开发库时，先比对新种子与已批准的人工修订；导入会替换所包含的完整记录，需保留的修订应先合入待导入文件。确认待导入内容后，在 `/admin` 使用配置的管理凭据显式导入 `data/catalogue.v1.json`。路线定义由 Maven 随 API 打包，修改定义后需重新构建。缺少新增书目或来源的旧数据库会使相关路线 `available=false`，这是引用检查的结果。

演示前可读取两项公开接口，确认当前实例而非只查看源码中的数量：

```bash
curl -sS http://localhost:18080/api/v1/catalog/stats
curl -sS http://localhost:18080/api/v1/reading-routes
```

当前种子导入成功后，第一项应显示 38 部作品、4 个已核实中文版本和 0 部站内全文；第二项应列出 7 条路线。这里是预期值，不是本指南执行过请求的记录。H2 演示不替代真实 PostgreSQL 的跨表 MVCC 与并发验收。

## 页面演示

### 1. 浏览路线并检查范围

打开 `/routes`，依次切换世界背景与人物／派系。可用的固定路线为：

| ID | 路线 | 顺序依据 |
| --- | --- | --- |
| `horus-opening` | 荷鲁斯之乱开篇三部 | 出版系列编号 |
| `eisenhorn-core` | 艾森霍恩核心三部 | 合集收录顺序 |
| `ravenor-core` | 拉文诺三部长篇 | 合集收录顺序 |
| `gotrek-maleneth` | 高崔克与马蕾奈斯 AOS 长篇选读 | 合集收录顺序 |
| `gotrek-first-collection` | 高崔克与菲利克斯首合集已收录长篇选读 | 合集收录顺序；缺 Trollslayer，非完整合集 |
| `dark-imperium-trilogy` | 黑暗帝国三部曲选读 | 编辑建议 |
| `drekki-flynt` | 德雷基·弗林特两部 | 编辑建议 |

进入路线详情，展开 **核对来源记录**，查看核查日期、来源说明和外部页面。每一步列出自己的关联依据。没有该主题路线时显示空状态，不拼接无关作品；资料失效时保留不可用提示。

可向面试官说明：书名、中文版本状态、人物关系和路线顺序采用不同字段与证据。中文参考译名不自动成为“已核实中文译本”，合集顺序也不自动写成系列数字编号。

### 2. 访客选择目标并接续已读进度

打开 `/routes/horus-opening`，将 **希望读到哪一部？** 设为《伪神》，点击 **预览阅读计划**。

预期显示《荷鲁斯崛起》与《伪神》两个步骤；《燃烧的银河》仍属于原路线，但不进入本次目标计划。若本机书架没有预先标记已读，进度为 0 / 2，下一步为《荷鲁斯崛起》。访客可以预览，保存入口引导登录。

将第一步的 **书架状态** 改为 **已读**，再预览。预期第一步仍在列表中，进度变为 1 / 2，下一步变为《伪神》。切换目标或已读状态时旧预览会失效，不能直接保存旧条件的结果。

同一行为可通过公开只读计算接口检查：

```bash
curl -sS http://localhost:18080/api/v1/reading-plans/preview \
  -H 'Content-Type: application/json' \
  -d '{"routeId":"horus-opening","targetWorkId":"false-gods","chineseOnly":true,"completedWorkIds":["horus-rising"]}'
```

按当前种子，预期关键字段为 `status=ready`、`totalSteps=2`、`completedCount=1`、`nextWorkId=false-gods`。响应同时包含当前修订、两部作品及路线来源；此调用不保存账户计划。

### 3. 展示中文版本阻碍

打开 `/routes/dark-imperium-trilogy`，目标选到最后一部，勾选 **未读步骤仅使用已核实中文译本** 后预览。

如果这三部尚未标记已读，当前种子会返回 `blocked`，三步都保留并标明中文版本待核，`nextWorkId=null`。系统没有删除缺少证据的步骤来凑成可执行计划。取消中文条件再预览，可继续查看完整路线；这不会改变作品的中文认证状态。

已经读完的步骤不因中文证据缺失再次阻碍计划。这个条件针对的是下一段未读内容，而站内全文权限始终单独保持关闭。

### 4. 登录并保存计划

在 `/account` 创建独立演示账户，或使用自己的开发账户。返回荷鲁斯路线，目标选择《燃烧的银河》，预览后点击 **保存阅读计划**。

登录后的预览只使用该账户的服务端书架。访客书架不会自动并入账户；需要合并时在书架页使用已有的 **导入本机书架** 操作。

保存成功后进入 `/plans`，检查目标、进度、步骤和来源。返回路线再次保存相同目标、中文条件与修订，页面应提示该计划已经保存；账户计划数量不增长。API 两次均返回 200，区别为 `created=true` 与 `created=false`。

保存提交预览得到的 `expectedRevision`。服务端在保存事务内再次读取目录与书架，校验修订、阻碍、唯一键和账户容量，不能仅靠浏览器按钮状态维持一致性。

### 5. 更新进度、刷新与删除

在 `/plans` 展开 **查看路线与进度**，或进入 `/shelf`，将另一部作品改为已读。重新读取计划后应使用当前服务端书架计算完成数与下一步；书架状态变化本身不会改变书目修订。

刷新页面，计划仍通过账户接口读取。点击 **删除计划** 后确认删除，计划消失，但书架状态保留。删除后可重新显式保存同一条路线。

如果需要展示账户隔离，退出并登录另一演示账户。旧账户的计划不应出现在列表中，使用旧计划 ID 访问接口返回 404。前端也会取消或忽略原账户未完成的响应，避免迟到结果出现在新账户界面。

## 修订变化与历史证据

路线修订绑定完整定义以及所引用的作品、人物／派系、来源内容。只修改关联来源的说明也会使修订改变；无关作品变化不影响该路线。保存时发现 `expectedRevision` 过期返回 `409 READING_PLAN_STALE`，要求重新预览。

已保存计划读取到新修订时显示 **资料已更新**，仍展示保存时的作品与来源。进度继续来自当前账户书架，页面提供 **重新预览最新路线**。如果引用本身失效，当前路线不可预览，历史计划仍能保留已有证据。完全恢复相同内容时指纹也恢复，`stale` 表示内容差异而不是“发生过一次编辑”。

这一部分可在专用开发实例运行 HTTP 用例：

```bash
# 仓库根；需要该专用实例的 LOREATLAS_ADMIN_TOKEN
LOREATLAS_VALIDATE_CONTRACTS=1 apps/agent/.venv/bin/python \
  scripts/reading-plan-smoke.py --output reports/reading-plan-m5-smoke.json
```

脚本会创建随机测试账户，临时修改一个来源说明，检查旧预览拒绝写入和历史来源保留，并在 `finally` 中恢复运行前的目录。测试账户、导入记录可能保留。正式使用的目录不应承载这些演示标记；完整实栈入口限制使用专用 `loreatlas_e2e` 数据库。

## 推荐 Agent 与模型状态

在 `/recommend` 选择 `agent`，输入已登记的人物、派系或分类，查看实际执行轨迹。M5 保留 baseline、BM25、hybrid、rerank、agent 五种策略；路线和账户计划由 Java 业务 API 管理，不会把整个计划发送给模型。

本轮没有模型密钥，外部模型调用为 0。Agent 的条件图使用明确标注的规则规划器；可选模型适配器只能在配置后选择注册动作。能力接口显示的配置状态与真实 canary 成功是两件事。本轮无配置 canary 只检查 `not_configured`，不能作为供应商调用成功的证据。配置方法见 [model-planner.md](model-planner.md)。

## 人工复核工具演示

M5 新增的是复核工作流工具，当前没有真实完成的双人独立标注，也没有新的盲测结果。`evaluation/intake.m5.json` 的 8 个查询均是 `developer_draft`，划为 `dev`。可以演示生成空白表单，不应把空白表单或合成测试数据当成人类判断。

安装 Agent 开发依赖后，在仓库根执行；输出目录必须尚不存在：

```bash
apps/agent/.venv/bin/python scripts/review-benchmark.py prepare \
  --dataset data/catalogue.v1.json \
  --intake evaluation/intake.m5.json \
  --output evaluation/rounds/m5-demo-review
```

这会创建 `round.json`、`review-a.json`、`review-b.json`。轮次固定当时的 38 部目录与哈希；候选池包含符合显式分类、人物、中文、排除条件的全部作品，以哈希次序展示。它不使用某个策略的前几名作为全部相关性的分母，也不预填分数。

检查仍为空白的表单：

```bash
apps/agent/.venv/bin/python scripts/review-benchmark.py check \
  --round evaluation/rounds/m5-demo-review/round.json \
  --review-a evaluation/rounds/m5-demo-review/review-a.json \
  --review-b evaluation/rounds/m5-demo-review/review-b.json \
  --output evaluation/rounds/m5-demo-review/pending-check.json
```

预期得到 `pending_human_review`，完成复核数为 0，退出码为 2。这个结果说明标注尚未完成。重复执行时使用新的输出路径，工具拒绝覆盖已有审计文件。

后续应由实际独立读者分别填写全部候选的 0–3 级判断、理由与所需来源。`check` 比较两份复核；有分歧时通过 `adjudication-template` 创建第三人裁决表；一致或完成有效裁决后再 `freeze`。`score` 校验冻结内容与原始复核文件，并在排名执行前记录尝试，失败也留下记录。

填写 `independent`、`completed` 等字段仍然只是声明，软件不能核实人的身份或独立性。即便完成冻结，`humanIdentityVerified`、`blindHoldoutVerified` 仍为 false，晋级门禁为 `blocked_pending_external_audit`。准备模板不改变这一事实。

## 冻结回归与验证入口

38 部实时目录和 M4 的原始评估语料分别保存。M4 比较继续使用 `evaluation/fixtures/catalogue.m4.json` 的 30 部作品，以及 `evaluation/queries.v1.json` 的 34 个查询 / qrels；评估器核对冻结哈希。首次失败和 held-out 曝光记录保留，后续执行属于公开的回归复跑。

```bash
# 仓库根；仅验证数据和离线工具，不启动三服务
python3 data/validate_seed.py
python3 data/validate_routes.py
python3 -m unittest discover -s data -p 'test_*.py' -v
apps/agent/.venv/bin/python -m pytest evaluation/test_metrics.py evaluation/test_review.py -q
apps/agent/.venv/bin/python scripts/evaluate-retrieval.py \
  --output reports/retrieval-m5-regression.json
```

浏览器用例需要三服务已启动：

```bash
npx playwright test tests/e2e/reading-plans.spec.ts
```

完整实栈需要已打包的 Java API、Agent 开发环境和前端生产构建，另行配置专用 PostgreSQL `loreatlas_e2e`，保持 18080、18081、3000 端口空闲，然后执行根目录的 `npm run test:stack`。脚本会启动真实三服务、运行 HTTP 和页面检查，再重启 Java 进程检查会话、书架、纠错与计划证据的持久性。实际结果写入 M5 独立报告，不覆盖 M4 历史报告。

## 面试讲解重点

- **内容与进度分离：** 保存时固定书目和来源，读取时重算当前进度；元数据变化显示过期，书架变化不重写历史计划。
- **并发边界：** 目录锁稳定来源与作品，账户锁稳定书架、容量和去重；数据库唯一约束提供第二层保障。此设计接受写入串行化的代价。
- **前后端共同约束：** 服务端执行账户隔离、Origin、CSRF、修订和容量检查；前端账户作用域与请求取消处理迟到响应。
- **可验证的数据范围：** 目标前缀、中文阻碍、已读步骤均显式返回，缺项不会静默消失。路线中的出处与排序依据可逐步检查。
- **评估口径：** 结构检查、接口通过、离线排名指标和真实读者相关性是不同证据；冻结旧语料保证回归可比，新增工具不自动生成独立标注。

工程细节见 [architecture.md](architecture.md)；接口字段与错误见 [api-contracts.md](api-contracts.md)。以上设计可以通过对应代码和用例解释，其实际执行状态应同时出示本轮验收报告。
