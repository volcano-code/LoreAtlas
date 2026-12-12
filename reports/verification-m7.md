# M7 / v0.7.0 验收报告

验证日期：2026-10-26。基线为 M6 本地提交 `f5e269b1127f2e834c7281e8893f1980632cc53b`。
本阶段交付部署准备、依赖就绪与备份恢复，继续使用原有目录、推荐、账户、阅读计划、纠错和持久任务。

**当前结论：源码与真实裸服务验收通过，可以开始用户本机 Docker Compose 部署。**
本开发环境没有 Docker CLI / daemon，未实际构建或启动容器；新增 Docker CI 也没有远程运行记录。
本机步骤见 [local-deployment.md](../docs/local-deployment.md)，恢复流程见 [backup-restore.md](../docs/backup-restore.md)。

## 1. 本轮完成的实现

### 构建、配置与诊断

- 修复 API Dockerfile 中硬编码旧版 JAR 名的问题。构建阶段校验唯一版本化 JAR，复制到稳定路径，运行镜像从该路径取得产物。
- 独立的 Java HTTP 健康探针在 JDK 21 阶段编译，在 JRE 21 镜像运行，不要求安装 curl 或完整 JDK。
- 三个应用镜像定义 HEALTHCHECK，Compose 使用 PostgreSQL → API → Agent → Web 的健康依赖。
- 新增 `deploy.py doctor/status`，对配置、私有权限、本机 Docker、Compose 最低版本、端口和真实 HTTP / 两条网页代理输出脱敏状态。
- `configure.py` 保留已有合法凭据；首次生成独立随机值与 0600 配置。新增数据库目标和 worker 维护开关，不改变旧配置缺省行为。
- `.dockerignore` 排除私密配置、运行目录、备份和构建缓存；源码交付不含数据库归档或运行凭据。

### 就绪与任务启动

- Java 保留原健康端点，新增独立存活及依赖就绪。版本来自 Maven 构建信息，缺失时为 `unknown`。
- API ready 检查 Spring 启动状态、数据库和核心表／协调记录；数据库连接、查询与网络等待均有界，响应不包含 SQL、连接地址或原始异常。
- Agent `/ready` 检查同版本 Java 依赖，独立限制 2 个健康探测、4 KiB 响应、1.5 秒总截止；拒绝重定向、压缩正文和不合法 JSON，不调用推荐图或模型。
- 每个 Java 进程第一次认领 queued 之前，先完成一次有界 Agent 就绪握手。等待期间只恢复到期租约，不消耗排队任务；通过后保持既有运行失败语义。
- OpenAPI 同步到 **Java 43 项、Python 5 项操作**，200 / 503 健康响应都由对应 schema 描述。

### 备份与恢复

- 使用 PostgreSQL 16 custom archive，备份目录 0700、文件 0600，manifest 保存 SHA-256、大小及迁移元信息。
- 仅向明确命名的新库恢复；已有目标、系统维护库和共享测试库被拒绝，不覆盖原库、不自动 DROP。
- 恢复后的会话全部撤销；queued / running 变成 interrupted，并追加唯一终态事件；所有残余 claim 清除。
- 保留已有终态结果、事件前缀、账户、书架、阅读计划、目录、审核与来源权限。
- 业务清理事务失败时整体回滚，新目标保留供检查；恢复完成不自动启动应用或重新调用模型。

## 2. 实际执行结果

| 检查 | 本轮结果 | 证据 |
| --- | --- | --- |
| Java / PostgreSQL 16.15 | **168 / 168 通过，0 跳过** | [backend-m7-validation.json](backend-m7-validation.json) |
| Java / H2 | **164 通过、4 跳过、0 失败** | 同上；4 项 PostgreSQL 专属检查已在上一行通过 |
| Python Agent | **289 / 289 通过**，新增 29 个就绪边界用例 | [agent-m7-validation.json](agent-m7-validation.json)、[JUnit XML](agent-m7-tests.xml) |
| Agent Ruff | `src` 与全部 `tests` 通过 | [agent-m7-validation.json](agent-m7-validation.json) |
| 前端 | 类型检查、**53 / 53 单元测试**、生产构建通过 | [frontend-m7-validation.json](frontend-m7-validation.json) |
| 运维工具 | **43 / 43 通过**：部署诊断 22、备份工具 21 | [operations-m7-tests.json](operations-m7-tests.json) |
| 原生数据库恢复演练 | **13 / 13 通过** | [backup-restore-m7-native.json](backup-restore-m7-native.json) |
| 数据和路线 | 结构、引用、校验和及 **10 项测试**通过；数据未变化 | [m7-application-validation.json](m7-application-validation.json) |
| OpenAPI | 规范、快照、完整种子和 Java 43 项路由覆盖通过 | [m7-application-validation.json](m7-application-validation.json) |
| 真实 HTTP | 六个脚本合计 **48 组通过** | 下表 |
| 真实浏览器 | **35 / 35 通过，0 跳过、0 flaky** | [browser-m7-tests.json](browser-m7-tests.json) |
| 完整栈与恢复 | 启动排队、SIGKILL、维护实例恢复、依赖故障恢复通过 | [stack-m7-verification.json](stack-m7-verification.json) |
| 部署状态诊断 | 同版本 API / Agent、首页、两条代理、worker 状态通过 | [deployment-m7-status.json](deployment-m7-status.json) |
| 独立 Java 探针 | 实际编译；200、503、重定向、超时四个场景通过 | [deployment-m7-validation.json](deployment-m7-validation.json) |
| Docker 前提诊断 | **blocked**：缺少 Docker，且默认 3000 被其他项目占用 | [deployment-m7-doctor.json](deployment-m7-doctor.json) |

Java 的 M7 新增用例为 39 条。H2 和 PostgreSQL 套件包含重复业务用例，不能把两行相加当作独立覆盖数量。

| HTTP 脚本 | 通过组数 | 报告 |
| --- | ---: | --- |
| 目录与基础推荐 | 7 | [system-m7-smoke.json](system-m7-smoke.json) |
| 账户与书架 | 9 | [account-m7-smoke.json](account-m7-smoke.json) |
| 纠错与审核 | 8 | [review-m7-smoke.json](review-m7-smoke.json) |
| 检索与条件执行 | 8 | [retrieval-m7-smoke.json](retrieval-m7-smoke.json) |
| 阅读计划 | 8 | [reading-plan-m7-smoke.json](reading-plan-m7-smoke.json) |
| 持久运行与事件 | 8 | [run-m7-smoke.json](run-m7-smoke.json) |

测试使用隔离的 PostgreSQL `loreatlas_test` / `loreatlas_e2e` 和显式新建的恢复验证库。3000 的其他服务保持原状，真实网页验收使用 **3300**；Docker 默认仍为 3000。浏览器覆盖桌面与窄屏交互；没有把 M6 的视觉截图重新计作 M7 的新视觉验收。

## 3. 四个真实运行场景

### API 先启动、Agent 尚未启动

先启动 API，注册合成账号并创建实际推荐任务；在 Agent 缺席期间观察约 2.25 秒、连续 8 次读取。任务一直为 queued，事件只有 accepted，没有伪造 started。启动 Agent 后，原任务只开始一次、成功结束一次，API 中的 `agentStartup` 变为 passed。

### 强制进程崩溃与普通恢复

暂停本次测试启动的 Agent，建立 2 条真实 running 和 1 条 queued；强制结束本次 Java，再恢复 Agent 并启动 Java。两个旧认领到期后都成为 interrupted，各只有一个终态事件，已提交进度保持；排队任务成功认领一次。原会话、书架、提案、公开历史、计划、已完成结果与事件保持。

仍验证真实 SSE：Next.js 代理在任务结束前传递已提交事件；断开订阅不取消任务；撤销一个登录会话会让该订阅到达 EOF，另一个合法会话仍可读取任务。中断运行缺少完整执行遥测，报告保留未知调用／成本状态，不推算或填零。

### 从真实应用备份恢复到新维护实例

在真实应用有账户、书架、计划、提案和成功推荐结果时进行备份；之后在源库完成会话注销与提案验收。恢复到显式新库，以 `worker=false` 在 18082 启动第二个真实 Java 实例。

备份中的旧 cookie 在恢复 API 中变为匿名，访问私有书架返回 401；原账户可以重新登录。书架版本、计划及证据、备份时的提案、公开历史、已完成结果与事件逐项读回一致。该应用层备份点没有活动任务；**活动任务恢复中断语义由下面的独立数据库演练验证**，没有把它宣称为本项 HTTP 覆盖。

数据库演练在独立随机库中实际覆盖：备份后源库注销会话并完成排队任务；恢复撤销 2 个会话、中断 2 个活动任务、清理 2 个 claim（含已取消任务的残留）；恢复后的库没有可重放队列。实际 `pg_restore` 故障和活动事件历史不合法时，分别确认新库保留及整个清理事务回滚。该演练使用真实迁移 SQL 与明确标记的合成 Flyway history，应用层测试另行使用真实 Flyway 启动。

### 运行中目录依赖消失与恢复

停止测试所有的 Java 进程，保留 Agent。Agent `/health` 继续 200，`/ready` 返回 503 与 `catalogue=down`；Java 恢复后，Agent 无需重启即可再次就绪。最终一次观测的故障返回约 2.19 毫秒，仅描述本次本机拒绝连接场景，不作为性能 SLA。

## 4. 遇到的失败与修复

- 初次版本更新误触及锁文件中同版本号的第三方依赖；离线 frozen 安装拒绝该输入。已恢复第三方条目、下载 URL 和哈希，最终锁文件与 M6 比较仅本项目版本发生变化，frozen sync 通过，没有第三方依赖升级。
- 初次全栈入口发现 3000 被其他项目占用，未启动验收服务，也未终止未知进程。加入仅用于验收的网页端口选择后使用 3300。记录见 [first-attempt](stack-m7-first-attempt.json)。
- 第二次完整验收通过，随后补上压缩健康正文及嵌套 JSON 边界。该阶段记录保留于 [second-attempt](stack-m7-second-attempt.json)。
- 交叉复核用 10,000 层、20,001 字节的 manifest 复现未处理的 RecursionError。现在统一返回 `INVALID_METADATA`、退出 2、stderr 为空，新增实际构造的回归用例。
- 发布前重复运行时，诊断工具正确拒绝覆盖已存在的报告，导致验收入口退出。验收入口现使用每次唯一的私有临时路径，再发布它拥有的报告；诊断工具的拒绝覆盖规则保留。记录见 [third-attempt](stack-m7-third-attempt.json)。
- 最后一次完整实栈复验通过，最终结果由 `stack-m7-verification.json` 与对应六组 HTTP / 浏览器报告记录。源码及构建哈希保存在各专项报告和总报告。

## 5. 数据与评估口径

本轮保持 **38 部作品、35 项来源、24 个实体、63 条关系、19 条版本记录、4 部核实中文译本、0 部站内全文、7 条路线、19 个步骤**。种子、路线、冻结 M4 语料与查询文件均与 M6 字节一致。

未新增神经检索、索引 outbox、个人审核员角色、小说全文或内容许可。本轮未重新跑冻结排名评估；M6 的 170 项检索结果与 45 项行为检查继续作为历史回归证据，不重命名成 M7 新结果。已曝光 held-out 仍不是盲测；没有新的真实双人标注。

本轮项目外部模型调用为 0。独立 canary 明确返回 `not_configured`，见 [planner-canary-m7.json](planner-canary-m7.json)；这不代表模型供应商接线通过。所有新健康和运维路径都不调用模型。

## 6. 尚需实际环境验证

1. **用户本机 Docker Compose 的构建与完整启动。** 当前仅完成镜像定义检查、独立探针运行和裸服务测试。
2. **Compose transport 的真实备份与恢复。** 原生 PostgreSQL 已通过，不能替代容器路径的运行证据；尤其 CLI 超时不等于已证明容器内工具停止或事务回滚。
3. **远程 CI。** 已提交工作流配置，仓库当前没有外部 remote，未运行 GitHub Actions。
4. 真实供应商 canary、独立人工评审、生产并发／吞吐压测、公网部署与完整运维保障均未宣称完成。

当前备份能力是人工触发的单库逻辑备份，不包含 WAL / PITR、高可用、自动异地复制或已测量的 RPO / RTO。维护开关仅关闭后台推荐 worker，不把所有业务接口变为只读。

源码包包含完整实现、测试、文档与脱敏报告；不包含 `.env`、数据库归档、账号 cookie、私有运行日志、测试浏览器状态或截图。下一步按本机部署指南依次执行 configure、doctor、Compose up、status，并完成最短浏览器验收。
