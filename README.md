# LoreAtlas · 战锤中文阅读档案

战锤非官方阅读图书馆，收录荷鲁斯之乱、战锤 40,000、中古战锤和西格玛时代的书目、人物与派系索引、推荐和阅读路线。
本分支在 **Milestone 7 / v0.7.0** 的基础上开发 M8 至 M11 的个人双语译审功能。在已有条件 Agent、阅读计划和持久推荐任务基础上，补齐依赖就绪、启动时队列保护、本机部署诊断和数据库备份恢复。书目图谱沿用现有目录数据和来源，详见[图谱接口与边界](docs/graph-contract.md)。

## 当前可用

- 在[私有书库](http://localhost:3000/library)明确授权后，可用书库主机上的 Qwen3 按段、按章或整书英译中。支持用量预估、暂停恢复、个人缓存和待核对回执。[任务与费用](docs/translation.md) · [本机模型配置](docs/private-translation.md)
- 在[翻译记录](http://localhost:3000/translations)打开本人译稿，双语对照、调整对齐、改译锁定、检查专名与数字、按个人词表差异生成候选，并按授权导出。[译审和导出](docs/translation-review.md) · [战锤通用参考 CSV](apps/web/public/warhammer-terms.csv)

- [战锤术语库](http://localhost:3000/glossary)支持按世界、原名和别名查询。首版 24 个人物和派系按世界拆分为 26 条参考记录。[版本、个人选择与文档查词](docs/glossary.md)

- 从推荐卡、作品详情或书架进入[《荷鲁斯崛起》阅读选择](http://localhost:3000/read/horus-rising)。可以仅在本机读、只同步位置、导入自有原件，或选择获准阅读的文件修订。无授权时只显示版本与来源。
- 授权阅读按章取 TXT、EPUB，按页取 PDF。每次取阅前后检查权限。私有文件支持同步和按段续读。Flyway V9 新增删除回执与后台清理，详见[阅读与撤销](docs/reader-contract.md)。

- 从「我的书架」或作品详情进入[本机阅读](http://localhost:3000/reader)，打开自己有权阅读的 UTF-8 TXT、可重排 EPUB 2/3 或未加密 PDF。PDF 可切换原页和文本重排、框选定位、跨页搜索。支持原书目录、书内脚注、受限插图、原文定位和书签。正文留在浏览器内存，访客可选择保存本机进度。[阅读器使用与隐私](docs/local-reader.md)
- 登录后可在 [私有书库](http://localhost:3000/library) 上传自有原件，支持断点续传。管理员可单独发布有完整公开许可的原件。部署默认关闭文件服务，启用前请阅读[密钥配置、授权与文件导入](docs/document-import.md)。Flyway V7 新增上传和分片表。
- 以[《荷鲁斯崛起》](http://localhost:3000/works/horus-rising)为例，核对中文版 ISBN 和译者后，可从版本卡进入私有导入。自有原件的阅读记录需要另行启用并手动保存。登录后还可仅同步本机文件的位置。Flyway V8 新增阅读状态和写入回执表，依赖与私有书库相同的密钥。
- 本机扫描 PDF 可逐页识别简体中文或英文，校正后用于搜索和重排。语言包从本站加载，页面图像和识别结果留在设备上。未收录小说正文。
- 新增 [版本与用途授权](docs/reader-contract.md)的只读摘要。V6 数据库迁移默认不授予任何正文权限。恢复到新库会隔离旧授权。升级前用原检出版本备份，详见[备份与恢复](docs/backup-restore.md)。
- 从导航或作品详情进入 `/graph`，选择人物或派系、世界背景与展开深度，查看关联作品和逐条来源。可直接打开[荷鲁斯的 30K 图谱](http://localhost:3000/graph?entity=horus-lupercal&category=30k&depth=2)。第二层展示同一本书中的其他人物和派系，不推断剧情关系。结果达到上限时页面会提示截断。
- 修复 API 镜像引用旧版 JAR 的构建阻断；三个应用镜像具备健康检查，Compose 按依赖就绪启动。
- Java 区分进程存活与数据库／表结构就绪；Agent 检查同版本目录依赖；探测有大小、并发和时间限制。
- 后台 worker 在每次 Java 启动后先等 Agent 就绪，再认领 queued，避免全栈启动竞态误耗任务。
- `deploy.py doctor/status` 提供脱敏的本机前提检查和真实 HTTP／代理诊断；配置重复生成保留既有合法凭据。
- PostgreSQL 16 私有备份、离线完整性校验、仅向新库恢复；恢复撤销全部旧会话和文档授权，中断活动任务并清理认领，保留历史结果和账户资料。

- 登录账户可从推荐页明确选择后台执行，在 `/runs` 查看历史、在 `/runs/[id]` 查看真实进度和冻结结果。
- 请求以账户与幂等键去重，首次创建固定服务端已读排除列表；后续书架变化不会改写历史请求。
- Python 从同一次 LangGraph 执行逐节点输出 NDJSON；Java 校验并提交后通过 SSE 发送，支持事件序号续读。
- 取消、完成与中断只允许一个终态；queued 在重启后可认领，到期 running 标为 interrupted，不自动重复外部调用。
- 每账户最多 2 条活跃执行、100 条保留记录；全局最多 20 条排队与 2 条持有执行额度，终态历史可删除。
- Next.js / React / TypeScript 中文站点：首页、四类书库、组合筛选、作品详情、版本与来源、推荐、阅读路线、账户计划、两种书架模式、纠错审核与管理导入。
- Java 21 / Spring Boot / JDBC / Flyway 业务 API，PostgreSQL 为默认数据库。
- 38 部真实独立长篇：中古 8、AOS 11、30K 7、40K 12。
- 35 项来源、24 个人物／派系、63 个关系、19 条版本记录。
- 已核实 4 部作品的正式中文译本；未核实中文名显示为参考译名。随项目提供的站内全文数为 0。
- 7 条阅读路线、19 个步骤，分别说明出版系列编号、合集收录顺序或编辑建议，并链接每步书目证据。
- 访客可预览从路线起点到指定作品的完整前缀，结合已读状态计算下一步；中文条件不满足时保留全部步骤并显示阻碍。
- 登录后从服务端书架读取进度，保存不可变的计划与来源快照；每账户最多 20 条，相同路线、目标、条件和修订自动去重。
- 目录、相关人物或来源改变后，旧计划显示资料更新提示并保留原始证据；预览修订过期时拒绝保存。
- FastAPI / LangGraph 提供 baseline、BM25、hybrid、rerank、agent 五种策略；网页默认 rerank，API 默认保留 baseline。
- 新策略每次读取一个 PostgreSQL 完整一致快照，使用 BM25 与已核实人物／分类通道、RRF 和可解释特征重排；不生成向量。
- 真实条件执行图根据候选选择后续动作，默认明确显示规则规划器；可选模型仅接收用户问题与聚合统计，不能改约束、传 URL 或选书。
- 最多 8 次目录 HTTP 读取、3 次模型尝试、默认 12 秒总截止；取消后仍保留实际 CPU 工作票据，每个服务实例最多 2 个计算任务。
- 受保护的管理导入、原子事务、并发串行化、内容哈希与幂等重放。
- 用户名注册／登录、数据库持久会话、HttpOnly Cookie、退出撤销、Origin 与 CSRF 校验、密码派生及登录限流。
- 服务端书架支持想读／在读／已读、账户隔离、500 项容量、乐观版本冲突检测，以及显式导入本机书架。
- 登录后的推荐从数据库读取已读作品；账户数据不会写入浏览器持久存储，访客仍使用原本的本机书架。
- 登录读者可提交六类书目字段的修订，附来源位置、依据说明和私人纠错原因；支持幂等重试与每账户 20 条待审上限。
- 管理员可比较提交前、当前及建议值，审批或驳回。审批、书目修改与公开记录在同一数据库事务中提交。
- 书目、关联来源或已展开的人物信息变化会使旧提案过期；公开历史保留提交时的来源元数据快照，省略账号身份和私人意见。
- 推荐页面展示策略、实际规划器、调用次数、执行轨迹、来源依据与排序分数，分数明确不等于置信度。
- M4 的 30 部语料与 34 个 provisional 查询 / qrels 独立冻结，逐项比较五策略并记录 nDCG／Recall／MRR 与约束违规。首次失败和 held-out 曝光记录保留，M5、M6 复跑作为回归检查。
- 新增人工标注准备、双人复核、分歧裁决、冻结与评分工具；模板不预填相关性答案，当前尚无真实完成的独立标注或新盲测。
- Java 78 项、Python 6 项业务操作的 OpenAPI 文件，包含鉴权、请求响应、字段约束与错误；CI 配置了路由覆盖、文件漂移和实栈 HTTP 响应检查。
- 本地／真实 PostgreSQL 后端测试、Python 工作流测试、前端检查和浏览器回归脚本。

## 当前数据与能力范围

这不是全量战锤小说库，也没有获得所有小说全文的传播权限。
默认不调用外部模型，不创建向量、不生成剧情。可使用[按用途隔离的固定样本](docs/model-planner.md)单独验证规划、翻译、向量、排序和问答模型。测试不会启用生产翻译或修改默认检索。模型动作适配器的合成协议测试与真实供应商 canary 分开记录；配置成功和规则执行都不能作为真实模型调用的证据。
`source_checked` 表示既有书目来源核对状态，不表示每次版本发布都重新核查了全部来源，也不是独立人工相关性评审金标准。
阅读路线目前是 7 条有明确范围的版本化书目整理，尚未覆盖全部小说或任意人物的依赖图。中古首合集路线明确缺少 `Trollslayer`，只提供已收录长篇选读。异步索引 Worker 和 outbox 尚未实现。M6 的持久推荐队列不代替索引同步机制。
当前账户使用用户名和密码，不含邮箱验证、密码找回或第三方登录；管理员导入与审核使用独立配置的单一管理凭据，尚无个人审核员角色。
证据快照保存来源记录与读者填写的位置、说明，不保存来源网页正文；来源存在不代表其自动证明提案，需要审核者复核。
当前只对支持的条件做规则解析；复杂或否定条件需要澄清，不会保证理解任意自然语言。
没有已解析实体时，所有有效查询词项都必须受当前筛选后目录词汇支持；未登记同义词和拼写错误可能返回空结果。小型 provisional 评估不证明生产推荐质量，已曝光的 held-out 不能再作盲测。

## 目录

```text
apps/web/       Next.js 前端
apps/api/       Java 业务 API、迁移与数据库测试
apps/agent/     Python LangGraph 工作流与服务测试
evaluation/     冻结 M4 语料与标签、人工复核工具、指标与曝光记录
data/           可复现书目、阅读路线、字段证据与验证脚本
docs/           接口、数据口径与架构说明
scripts/        初始化配置和真实 HTTP 冒烟测试
tests/e2e/      Playwright 页面回归
reports/        分里程碑保存的实际验证结果
```

## 使用 Docker Compose

需要 Python 3.11+、运行中的本机 Docker Engine 与 Compose 2.20.0+。Windows 使用 WSL2 Linux 终端。先进入源码目录，生成本机独有凭据并诊断：

```bash
python3 scripts/configure.py
python3 scripts/deploy.py doctor
docker compose up --build -d --wait --wait-timeout 180
python3 scripts/deploy.py status
```

访问 http://localhost:3000 。业务 API 在 http://localhost:18080 ，推荐服务在 http://localhost:18081 。
端口默认仅绑定宿主机回环地址。PostgreSQL 使用持久化 volume，不向宿主机公开端口。
管理员凭据为生成的 `.env` 中 `LOREATLAS_ADMIN_TOKEN`；页面只保留在内存中，不保存到 localStorage。
不要把 `.env` 提交到版本控制。关闭使用 `docker compose down`；除非明确需要清空数据，不要加 `-v`。

完整步骤、健康接口含义与故障定位见 [本机部署指南](docs/local-deployment.md)，备份和维护恢复见 [备份恢复指南](docs/backup-restore.md)。CI 的隔离测试不代表已在指定设备上长期部署。

当前提交的检查结果见 [GitHub Actions](https://github.com/volcano-code/LoreAtlas/actions/workflows/ci.yml)。[源码恢复记录](docs/phase0/IMPORT_RESTORED_20261212.md)和 [M7 验收报告](reports/verification-m7.md)保留为历史基线。

## 不使用 Docker 的开发方式

准备 JDK 21、Maven 3.9+、Node.js 22、Python 3.12 和 uv 0.12.23。Java 依赖由 `pom.xml` 与 Spring Boot BOM 管理，Node.js 与 Python 使用提交的锁文件。

业务后端：

```bash
cd apps/api
mvn verify
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

`local` 是明确的 H2 开发模式。要使用 PostgreSQL，不启用该 profile，设置 `DATABASE_URL`（JDBC URL）、`DATABASE_USER`、`DATABASE_PASSWORD`。跨表快照并发一致性在真实 PostgreSQL 验证，不能用 H2 的跳过项替代。
自动书目导入只初始化空目录；`initializeIfEmpty` 不会因版本升级重新导入既有目录。M4 升级到 M5 时，Flyway V4 自动新增 `reading_plans`，保留原账户、会话、书架与纠错记录。管理员需先比对新种子与已有人工修订的冲突，再在 `/admin` 显式导入 `data/catalogue.v1.json`；导入会替换所包含记录，必要时应先把已确认的修订合并到待导入文件，不能依靠重启自动升级书目。
路线定义随 API 打包，修改 `data/reading-routes.v1.json` 后需要重新构建 API。如果数据库缺少所需书目或来源，路线返回 `available=false` 并显示不可用原因。
未配置至少 32 字符的 `LOREATLAS_ADMIN_TOKEN` 时，管理接口关闭，浏览与检索仍然可用。

推荐服务（新终端）：

```bash
cd apps/agent
uv sync --frozen
uv run --frozen uvicorn loreatlas_agent.api:app --host 127.0.0.1 --port 18081
```

前端（新终端）：

```bash
cd apps/web
npm ci
npm run dev
```

默认同源代理指向本机 18080 / 18081。如需修改，构建前配置 `CATALOGUE_API_URL` 和 `AGENT_API_URL`。
在自定义部署中，前端代理目标属于构建配置；修改它们后应重新构建。

## 后台推荐与执行历史

登录后在 `/recommend` 选择后台执行，会创建数据库任务并进入 `/runs/[id]`。页面显示真实提交的入队、开始、节点和终态事件；刷新、离开页面或短暂断线不会主动取消任务。`/runs` 可查看和删除自己的历史，结果和进度不写入浏览器持久存储。

首次创建固定当前已读排除列表。同一幂等键重试返回原任务，新的执行使用最新书架。取消与完成的竞态由数据库终态检查处理；取消后的 HTTP 清理尚未完成时删除可能暂时返回 `RUN_ACTIVE`，稍后可重试。

M5 升级到 M6 时 Flyway V5 添加运行、事件与调度锁表，保留原目录、账户、书架、纠错和阅读计划；书目种子仍为 38 部，没有自动覆盖已有目录的升级步骤。已排队请求可在服务重启后继续认领；正在执行但认领过期的任务显示中断，需要用户明确创建新执行。历史保留当时的结果、来源 ID 和工具摘要；来源链接解析显示当前来源资料，不包含来源网页全文。

设计见 [run-design.md](docs/run-design.md)，完整约定见 [run-contract.md](docs/run-contract.md)，演示见 [demo-m6.md](docs/demo-m6.md)。

## 阅读路线与账户计划

打开 `/routes`，按世界背景、人物或派系筛选路线。每条路线显示范围、步骤数和顺序依据；详情页为每一步列出作品、版本状态、来源及原创阅读说明。当前提供荷鲁斯开篇三部、艾森霍恩核心三部、拉文诺三部、高崔克 AOS 长篇、中古首合集长篇选读、黑暗帝国三部曲与德雷基两部。

在 `/routes/horus-opening` 选择“希望读到哪一部”，点击 **预览阅读计划**。目标为《伪神》时只取前两部；已读步骤仍显示并计入进度。勾选 **未读步骤仅使用已核实中文译本** 后，任何未读步骤缺少已核实中文版本都会阻碍该目标计划，`nextWorkId` 为空；系统保留缺项供读者核对。

访客预览采用本机书架的已读 ID。登录后的预览由 Java 从当前账户书架读取已读状态，客户端不能代填账户进度。点击 **保存阅读计划** 后，可在 `/plans` 查看和删除自己的计划；删除计划不改变书架。相同账户、路线、目标、中文条件和修订再次保存返回已有计划，容量为每账户 20 条。

保存时提交预览得到的 SHA-256 `expectedRevision`。Java 在同一事务中锁定目录和账户，重新计算路线、进度及条件，再执行修订校验、去重和容量检查。源资料变化会拒绝旧预览写入；已经保存的计划保留当时的作品和来源，只按当前书架重新计算进度，并标明是否过期。重新预览可创建基于新资料的计划。

前端将请求绑定到当前账户和所选条件，切换账户、改变目标或书架进度会清理旧预览；账户计划不写入浏览器持久存储。路线、计划与进度的具体字段见 [阅读计划合同](docs/reading-plan-contract.md)，演示见 [M5 演示指南](docs/demo-m5.md)。

## 检索与可选模型规划

打开 `/recommend`，选择策略并输入书名、作者、分类或明确的人物／派系。新策略使用同一完整快照进行检索和证据核验；未知词项不会被悄悄删除以凑出推荐。每项结果可查看真实来源、BM25／RRF／特征分，以及本次实际执行轨迹。

`GET /v1/capabilities` 报告当前配置状态。模型规划默认关闭；只有在服务器设置 `LOREATLAS_PLANNER_ENABLED=true`、固定 `LOREATLAS_PLANNER_BASE_URL`、`LOREATLAS_PLANNER_MODEL` 和 `LOREATLAS_PLANNER_API_KEY` 后启用。配置和密钥只进入 Agent 进程，不能放进前端变量或源码。

即使已配置，仍需通过真实 canary 才能声称供应商接线成功。模型只选择五个注册动作，不接收来源、书目内容、已读列表或账户信息。失败会明确报告，不静默伪装成成功的模型运行。

设计说明见 [docs/retrieval-design.md](docs/retrieval-design.md)，接口见 [docs/retrieval-contract.md](docs/retrieval-contract.md)，配置与 canary 见 [docs/model-planner.md](docs/model-planner.md)，演示流程见 [docs/demo-m4.md](docs/demo-m4.md)。

## 评估语料与人工复核

实时目录已扩展到 38 部，但 M4 比较继续读取 `evaluation/fixtures/catalogue.m4.json` 的原始 30 部语料；`evaluation/queries.v1.json` 中的 34 个查询和 qrels 保持冻结。评估器核对两者的 SHA-256，首次失败与曝光记录不重写。M6 回归结果写入 `reports/retrieval-m6-regression.json`，不能把已曝光的 held-out 再称为独立盲测，也不能用 30 部的排名结果证明新增书目的推荐质量。

`scripts/review-benchmark.py` 提供 `prepare`、`check`、`adjudication-template`、`freeze`、`score`。准备阶段固定当时的目录，列出符合显式硬约束的全部候选，以哈希次序展示，不从某个策略的前几名抽样，也不预填相关性分数。双人标注必须覆盖所有候选；分歧需要第三人裁决；评分前核对冻结文件与原始复核文件并记录每次执行。

当前 `evaluation/intake.m5.json` 只有 8 个开发者起草的 `dev` 查询，尚未取得真实完成的人工标注。即使以后填完自我声明，工具也不能自动证明标注者身份、独立性或盲测条件；发布晋级状态保持 `blocked_pending_external_audit`。准备模板的命令与后续步骤见 [M5 演示指南](docs/demo-m5.md#人工复核工具演示)。

## 账户与书架

打开 `/account` 创建账户。用户名为 3–32 位英文字母、数字或下划线，密码为 12–128 个字符；注册后直接登录。
未登录时，书架保存在本机浏览器。登录后，页面读取当前账户的服务端书架。
在账户书架中点击 **导入本机书架** 才会合并访客记录；已有账户记录的阅读状态优先，本机副本会保留。
同一作品在另一页面被修改时，旧版本写入会收到冲突，页面刷新并提示重新确认，不会直接覆盖较新的状态。

`LOREATLAS_ALLOWED_ORIGINS` 必须与浏览器实际访问地址精确匹配，多个地址以逗号分隔，不加末尾 `/`。
本机默认为 `http://localhost:3000,http://127.0.0.1:3000`。HTTPS 部署同时设置实际域名和 `LOREATLAS_COOKIE_SECURE=true`。
Java 通过 `LOREATLAS_AGENT_URL` 调用推荐服务，默认 `http://127.0.0.1:18081`；Compose 已配置为内部服务名。
详细接口与安全设计见 [docs/account-contract.md](docs/account-contract.md) 和 [docs/account-security.md](docs/account-security.md)。

## 纠错与审核

打开作品详情，点击 **提交纠错**。登录后修改需要纠正的字段，选择已有来源并填写具体位置和依据，再提交原因。
当前可修订原文书名、作者、系列、出版年份、原创书目简介与检索别名；中文版本认证、关系与来源权限由管理导入处理。
在 `/corrections` 查看自己的待审、通过及驳回记录。提案不会直接修改书目，重复提交同一请求可安全确认结果。

管理员打开 `/admin/reviews`，输入管理凭据并读取队列；核对字段差异与来源页面，填写审核意见后批准或驳回。
过期提案禁用批准并由服务端再次检查；应重新提交基于当前信息的提案。通过审核后，作品详情显示公开变更记录。
纠错原因和审核意见仅对提交者及管理员开放；通过后的依据说明和定位信息会公开，表单中已明确标注。

接口见 [docs/review-contract.md](docs/review-contract.md)，设计取舍见 [docs/review-design.md](docs/review-design.md)，演示步骤见 [docs/demo-m3.md](docs/demo-m3.md)。

## 验证

从仓库根运行数据与真实服务检查：

```bash
python3 data/validate_seed.py
python3 data/validate_routes.py
python3 -m unittest discover -s data -p 'test_*.py' -v
python3 scripts/smoke.py --output .runtime/system-smoke.json
python3 scripts/account-smoke.py --output .runtime/account-smoke.json
# 需要当前开发实例的 LOREATLAS_ADMIN_TOKEN
python3 scripts/review-smoke.py --output .runtime/review-smoke.json
python3 scripts/reading-plan-smoke.py --output .runtime/reading-plan-smoke.json
python3 scripts/retrieval-smoke.py --output .runtime/retrieval-smoke.json
python3 scripts/run-smoke.py --output .runtime/run-smoke.json
```

根目录还提供 `npm run test:reading-plans` 与 `npm run evaluate:retrieval`；后者默认写入 `.runtime/retrieval-regression.json`，使用冻结的 M4 语料，不覆盖历史评估报告。

各服务测试：

```bash
# apps/api
mvn verify

# apps/agent
uv run --frozen pytest -q
uv run --frozen python ../../scripts/check-contracts.py
uv run --frozen pytest -q ../../evaluation/test_metrics.py ../../evaluation/test_review.py
uv run --frozen pytest -q ../../scripts/test-planner-canary.py
uv run --frozen python ../../scripts/evaluate-retrieval.py --output ../../.runtime/retrieval-regression.json

# apps/web
npm run typecheck
npm test
npm run build
```

三个服务启动后，运行浏览器测试：

```bash
npm ci
npx playwright install chromium
npm run test:e2e
```

如使用已安装的 Chromium，可通过 `LOREATLAS_CHROMIUM_EXECUTABLE` 指定绝对路径。
管理员导入用例需要与本机 API 相同的 `LOREATLAS_ADMIN_TOKEN`，未设置时显式跳过。该用例禁用浏览器 trace 与截图，避免保留凭据。
浏览器测试以本版本 38 部种子为验收数据，包含幂等导入、纠错审核和阅读计划；请对开发实例运行。
纠错测试只临时修改明确标注的检索别名，在 `finally` 中以新导入幂等键恢复原书目、来源指纹和 datasetVersion；测试账号与不可变审核记录会保留。
账户测试创建随机的测试账户，禁用 trace、截图和视频，不保存浏览器 storageState；不会清空已有书架。
PostgreSQL 集成测试会清空测试表，**只能使用专用 `loreatlas_test` 数据库**。

### 一次运行完整实栈验收

另行创建专用 PostgreSQL 数据库 **`loreatlas_e2e`**，完成上述 API 打包、Python 安装及前端生产构建后运行：

```bash
export DATABASE_URL=jdbc:postgresql://127.0.0.1:5432/loreatlas_e2e
export DATABASE_USER=loreatlas
# DATABASE_PASSWORD 使用你为专用测试库设置的值
npm run test:stack
```

脚本要求 18080、18081、18082、3000 端口空闲，并安装 PostgreSQL 16 原生客户端（可设置 `LOREATLAS_PG_BIN`）；若 3000 被其他服务占用，可设置 `LOREATLAS_STACK_WEB_PORT=3300`。脚本拒绝其他数据库名称和继承的 Spring/JVM 配置覆盖。若 18080 已被使用，先用 `CATALOGUE_API_URL=http://127.0.0.1:28080 npm --prefix apps/web run build` 重新构建，再运行 `LOREATLAS_STACK_API_PORT=28080 npm run test:stack`。启动前会核对打包进 Web 的两条代理目标。
它启动真实三服务，运行 OpenAPI 契约检查、目录／账户／纠错／检索／阅读计划／执行记录六组 HTTP 脚本及浏览器用例，再对自己启动的 Java 进程进行强制终止与重启。它检查原 Cookie 对应的会话、书架、提案、公开历史、保存计划、完成的推荐结果及事件，并验证排队任务恢复、已认领任务过期中断。为形成可复现的在途请求，脚本短暂暂停并恢复自己启动的 Python 服务。该验收显式关闭模型规划，并要求 canary 明确返回 `not_configured` 与零模型调用；这是未配置状态的检查，不是供应商接线成功。
HTTP 检查使用 Python 开发环境中的 JSON Schema 校验器验证真实响应。独立运行冒烟脚本默认不要求该依赖；设置 `LOREATLAS_VALIDATE_CONTRACTS=1` 并使用 Agent 的虚拟环境即可开启。
随机管理员凭据只存在于进程内；测试结束关闭自己启动的进程。脚本不清空源库，测试账户会留在专用库；M7 额外创建显式新库，在 worker 关闭的维护实例中验证备份、旧会话撤销、重新登录及书架／计划／结果读回。私有备份位于被 Git 忽略的 `.runtime/backup-verification/`；新恢复库保留供检查。
阅读计划 HTTP 用例会临时修改一条来源说明以验证过期行为，并在 `finally` 中恢复运行前观察到的目录；导入作业记录会保留。每次运行都会在 `.runtime/stack-reports/` 下创建独立目录，并打印其位置。汇总文件为 `stack-verification.json`。可用 `LOREATLAS_STACK_REPORT_DIR` 指定一个尚不存在的新目录，避免覆盖历史报告。
不要对正式数据库运行测试，也不要将私有运行日志加入源码或 CI 产物。

`.github/workflows/ci.yml` 已配置数据、H2/PostgreSQL、Python、OpenAPI、前端、运维工具、完整实栈，以及单独的真实 Docker 构建／Compose 就绪／备份恢复任务。Compose 只上传本次的诊断、状态与脱敏演练报告，私有归档和数据库名称清单保留在隔离环境。

## OpenAPI

`docs/openapi/catalogue.json` 描述 Java 的 78 项业务操作，包含书目图谱、文档授权摘要、存活与依赖就绪；`docs/openapi/agent.json` 由实际 FastAPI 应用导出 6 项业务操作，包含就绪检查与 NDJSON 推荐执行流。两份规范的版本均为 `0.7.0`。
可直接导入支持 OpenAPI 的客户端工具。生成与核对方法见 [docs/api-contracts.md](docs/api-contracts.md)。
Java 文件当前随源码分发，未新增在线 Swagger UI；Python 仍提供自身的 `/openapi.json`。

## 数据与内容

完整来源口径见 [docs/data-sources.md](docs/data-sources.md)。接口见 [docs/contract.md](docs/contract.md)。
`metadata=true` 是事实字段的技术准入标记，不是小说版权授权。所有源的 `embedding`、`llmContext`、`fullText` 为 false。
不包含小说全文、复制的营销简介或第三方封面。书籍封签和界面纹饰由 CSS/SVG 绘制。
代码许可证不授予战锤名称、作品、译文、商标或来源页面的使用权。

## 下一里程碑

S12 计划推进个人编辑角色、审核留痕和授权管理。双语试用还需要获许可的真实长文本与独立双语评审。短样本和模拟整书回归无法代表整本小说的翻译质量。

首先按 [本机部署指南](docs/local-deployment.md) 完成真实 Docker 构建、同版本就绪和浏览器验收，将本机结果加入部署证据；当前源码包可以直接用于这一步。

优先完成指定供应商的真实模型 canary、由实际独立读者完成的双人标注与新的未见评估集，再扩充有来源的书目、人物别名和跨系列阅读依赖。人工复核工具已具备准备、比较和冻结能力，真实审阅工作仍待完成。
来源的 `embedding` 与 `llmContext` 仍全部为 false；后续向量检索、来源上下文生成或神经重排必须先具备相应可用数据，不能直接使用已有来源整页。
后续可推进有权限的数据索引与个人审核员角色；M7 已补齐本机部署诊断和恢复流程，当前尚无异步索引／outbox 或公网部署的验收证据。M6 已实现持久运行记录与 SSE；实际容量和吞吐量仍需专门压测。
