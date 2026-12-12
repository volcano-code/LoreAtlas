# LoreAtlas M5 / v0.5.0 验收记录

验证日期：2026-10-22（北京时间）。本轮在 M4 的目录、账户、书架、纠错和五策略检索基础上，完成阅读路线、账户计划及离线人工复核工具。本文记录实际运行结果；汇总及源码摘要见 [m5-application-validation.json](m5-application-validation.json)。历史 M1–M4 报告保持原样。

## 已交付能力

### 目录与阅读路线

当前种子为 **38 部独立长篇、35 项来源、24 个人物／派系、63 个关系、19 条版本记录**。中古 8 部、AOS 11 部、30K 7 部、40K 12 部。已核实正式中文版本的作品仍为 **4 部**，站内全文为 **0**。

新增 8 部作品：Dark Imperium、Plague War、Godblight、Pariah、Penitent、The Arkanaut's Oath、The Ghosts of Barak-Minoz、The Flight of the Eisenstein。新增中文名均按参考译名记录，没有将英文出版证据转换成正式中文版本证明。20 项本轮实际打开的出版方／官方页面及采用的事实记录于 `data/source-audit.m5.json`；核查由助手完成，`independentHumanReview=false`。

新增 **7 条路线、19 个步骤**：荷鲁斯开篇三部、艾森霍恩核心三部、拉文诺三部、高崔克与马蕾奈斯 AOS 长篇、中古高崔克首合集已收录长篇、黑暗帝国三部曲、德雷基两部。1 条采用出版系列编号，4 条采用合集相对顺序，2 条明确为编辑建议。中古路线保留缺少 Trollslayer 的说明；这些路线没有宣称覆盖完整书库或统一剧情年代。

`/routes` 提供分类和人物／派系筛选；`/routes/[id]` 显示逐步证据、顺序依据和目标前缀预览。中文条件下，任何未读步骤缺少核实版本时，保留全部步骤并显示阻碍，`nextWorkId=null`。已读步骤保留在进度中。

### 账户计划与一致性

新增 8 项 Java 操作及 Flyway V4 的 `reading_plans` 表。访客预览读取本机已读 ID；账户预览只读取服务端书架。账户计划在 `/plans` 中保存、重载、查看进度和删除。

保存时按固定顺序取得目录锁、账户行锁，在 READ_COMMITTED 事务中重新检查引用、书架、预览修订、中文阻碍、自然键去重和 20 条容量上限。数据库唯一约束覆盖账户、路线、目标、中文条件及修订。相同请求不会创建重复计划；已存在计划也不能绕过当前中文条件检查。

每条计划保存最多 256 KiB 的作品和来源快照。读取时采用历史资料、当前书架进度，并与当前路线修订比较；引用变化或失效会标记过期，历史证据不会被静默改写。路线修订包含路线定义及所引用作品、实体和来源，无关作品变动不使路线过期。读取路径在 PostgreSQL REPEATABLE_READ 下取得一致视图。

所有账户接口继续执行会话、Origin、CSRF 和所有者隔离。其他账户访问计划返回 404。前端将请求和可见状态绑定到当前账户及所选条件；退出、切换账户或改变目标时取消旧请求，延迟响应不能重新显示前一账户的数据。账户计划不写入浏览器持久存储。

### 人工标注工作流

`scripts/review-benchmark.py` 提供 prepare、check、adjudication-template、freeze、score。准备时冻结完整目录，候选覆盖显式硬过滤后的全部作品，并用不含策略分数的哈希顺序排列。双人复核要求覆盖每项候选、填写理由和结果；正相关评分需要作品关联来源；分歧要求第三人裁决，并且不能改写原本一致的评分。

评分前重新核验冻结文件和原始复核内容；执行前先持久写入 started 事件，完成或失败均留记录，重复执行不覆盖已有报告。身份、独立性和盲测状态始终与软件可验证的内容分开：即使表单机械校验完成，`humanIdentityVerified=false`、`blindHoldoutVerified=false`，发布晋级仍需外部审查。

本轮交付的是 **8 条 developer_draft / dev 查询、两份空白表单、每位审核者 27 个候选评分和 8 个结果判断**。实际准备及 check 已运行；结果为 0 份完成复核、70 项待判断、退出码 2。没有为此批新查询生成质量分数。使用说明与评分口径见 `evaluation/README.md`。

## 实际验证结果

| 验证项 | 实际结果 | 证据 |
| --- | --- | --- |
| 数据与路线结构、引用、权限 | 当前 38 部目录和 7 条路线校验通过；10 / 10 路线不变量测试通过 | `data/validation-report.json`、`data/reading-routes-validation.json`、汇总 JSON |
| Java + PostgreSQL 16.15 全量套件 | 96 / 96 通过，0 跳过 | [backend-m5-validation.json](backend-m5-validation.json) |
| Java + H2 全量套件 | 96 项中 94 通过，2 项 PostgreSQL MVCC 验证明确跳过 | 同上 |
| PostgreSQL V3 → V4 升级，单独执行 | 1 / 1 通过，0 跳过 | 同上 `upgradeVerification` |
| Python Agent 回归 | 230 / 230 通过 | [agent-m5-tests.xml](agent-m5-tests.xml) |
| 指标与复核工具 | 31 / 31 通过：6 项指标、25 项复核工作流 | [evaluation-m5-tests.xml](evaluation-m5-tests.xml) |
| Canary 合成协议测试 | 13 / 13 通过 | [planner-canary-m5-tests.xml](planner-canary-m5-tests.xml) |
| 前端单元测试 | 39 / 39 通过 | [frontend-m5-validation.json](frontend-m5-validation.json) |
| TypeScript / Next.js 生产构建 | 通过；最终构建包含新增页面和错误文案 | 同上 |
| OpenAPI | Java 34、Python 3 项操作；规范、文件新鲜度、路由覆盖、种子及实栈响应检查通过 | `docs/openapi/`、汇总 JSON、实栈报告 |
| 真实 HTTP | 40 / 40 组通过 | system 7、account 9、review 8、retrieval 8、reading-plan 8；对应 `*-m5-smoke.json` |
| Playwright + Chrome 浏览器 | 30 / 30 通过，0 跳过、0 重试、0 flaky | [browser-m5-tests.json](browser-m5-tests.json) |
| 桌面／手机视觉检查 | 1440×1000、390×844，6 个页面状态；无横向溢出、0 页面异常、0 失败业务 API 请求 | [m5-visual-checks.json](m5-visual-checks.json) |
| Java 实际进程重启 | 原会话、书架、纠错提案、公开历史、计划及证据均保留 | [stack-m5-verification.json](stack-m5-verification.json) |
| 运行中服务的模型配置 canary | `not_configured`、0 模型调用、空 cases、退出码 2，符合关闭模型的预期 | [planner-canary-m5.json](planner-canary-m5.json) |
| 保留 M4 语料的五策略回归 | 170 / 170 完成；45 项空／澄清检查通过；约束违规、遥测错误、模型调用均为 0 | [retrieval-m5-regression.json](retrieval-m5-regression.json) |
| 新人工复核准备状态 | `pending_human_review`，0 完成、70 项待判断，没有新质量分数 | [annotation-m5-readiness.json](annotation-m5-readiness.json) |

Java 的 96 项全量运行与新增 1 项升级验证为两次命令，未把后来新增的迁移测试倒算进先前 H2 数量。两项 H2 跳过分别是目录完整快照与路线跨表读取的 PostgreSQL MVCC 检查；完整断言均在 PostgreSQL 执行通过。

前端单元、类型和构建报告根据已经观察到的执行结果整理，精确执行时间未留存的字段为 null，没有补造时间。最终生产构建 ID 为 `jlAyFghXMTwM_K9NdXcDb`，完整 HTTP 和浏览器验收均使用该构建。汇总时再次对比后端 13 个、前端 65 个记录文件的 SHA-256，全部匹配。业务代码和生产构建在最终联调期间没有改动。

视觉检查使用全新访客上下文，没有登录、写库或持久化浏览器状态。实际打开 8 张截图检查；截图仅用于内部 QA，不随源码分发。记录了 16 个非 API 页面链接请求的 `net::ERR_ABORTED`，不将其写成零网络取消，也未在缺少请求头证据时归因为预取。逐页失败列表是同上下文内的累计记录，不能再次求和。

## 升级与持久性验证范围

迁移测试在专用 `loreatlas_test` 的随机 schema 中先执行 V1–V3，通过既有服务创建 2 个账户、2 个有效会话、4 条书架记录，以及 pending、approved、rejected 各 1 条纠错和 1 条公开审核历史，然后只应用 V4。

测试逐字段比较所有旧应用表的全部行、V1–V3 迁移历史，验证原会话和密码仍有效、书架及公开审核响应一致。原账户随后能保存 M5 计划并继承已读进度，另一个旧账户仍无计划。最终删除随机 schema，没有修改 public 或 `loreatlas_e2e`。

完整三服务验收使用专用 `loreatlas_e2e`、真实 Java JAR、FastAPI 和 Next.js 生产构建。测试账户、导入作业和不可变审核记录保留在测试库；临时书目和来源修改恢复原始公开内容。脚本不清空数据库，退出时关闭自己启动的三个服务。

已有目录不会因升级自动被 38 部种子覆盖。`initializeIfEmpty` 只初始化空目录；现有用户需先比对已批准的人工修订，再通过 `/admin` 显式导入更新数据。缺少路线引用时显示不可用。具体安装及升级步骤见根 README。

## 联调发现与保留的失败记录

本轮完整三服务脚本共执行四次；每次保留了实际结果，没有把失败覆盖成一次性通过。

1. **首次：40 组 HTTP、29 / 30 浏览器通过。** 新增来源探针把完整 hydration 快照重新导入，数据库排序后的子数组与初始原始导入顺序不同，使 20 部作品的输入哈希改变。公开书目信息已恢复，但管理员浏览器测试的首次导入 updated=0 断言不再成立。探针缩小为目标作品及关联记录，并独立断言完整公开快照只改变目标来源说明、最终精确恢复。见 `stack-m5-first-attempt.json` 与对应浏览器报告。
2. **第二次：40 组 HTTP、29 / 30 浏览器通过。** 管理页面按文件内容生成幂等键，持久测试库正确重放首次历史作业的 updated=20；仅重新导入种子不能使同一幂等键变成新作业。管理员用例改为每轮独立 datasetVersion，先建立精确基线，保留原 created=0、updated=0、unchanged=38 和同 jobId 重放断言，最后恢复种子。没有删除导入历史或改变业务幂等语义。见 `stack-m5-second-attempt.json`。
3. **第三次：40 组 HTTP、30 / 30 浏览器及关闭模型 canary 通过，重启比较失败。** 探针用 POST 即时响应与重启后的数据库 GET 比较；实际诊断确认只有 `.createdAt` 不同，Java 9 位小数写入 PostgreSQL 后为 6 位，其他字段一致。重启检查改为保存后先 GET，再重启并逐字段比较相同的持久表示。没有为此修改业务实现或重打 JAR。见 `stack-m5-third-attempt.json`、`reading-plan-m5-timestamp-diagnostic.json`。
4. **最终：40 组 HTTP、30 / 30 浏览器、关闭模型 canary 和真实重启验证全部达到预期。** 最终报告为 `stack-m5-verification.json` 及对应 M5 HTTP、浏览器报告。

本地 Playwright 默认报告改为独立的 `browser-local-tests.json`，避免 `--list` 等辅助运行覆盖历史报告；完整验收仍显式指定当前里程碑文件。

## 评估口径与边界

实时目录扩展到 38 部后，M4 的原始 30 部语料单独保存在 `evaluation/fixtures/catalogue.m4.json`，SHA-256：

`28b3450275b8a97a6d85d815e2cc529e767be612e5b5db1d7caf08c7130daea7`

原始 34 个查询和 qrels 文件未修改，SHA-256：

`2f531a8341cc09b07d9cff0a4d6c96fe0ccef8a5c369a00742fd26d67e9ad4bc`

M5 回归继续使用该冻结语料，保持 `provisional_not_independent_human_gold`，记录既有 held-out 曝光。五策略的三个排名聚合指标与保存的 M4 通过回归完全一致；这只证明该批既有回归没有改变，不构成新增书目质量或泛化效果的证据。没有对新 38 部语料伪造独立人工标签。

新复核工具能验证来源 ID 存在且关联作品，不能证明来源内容足以支持主观相关性评分。人类身份和独立性需要研究组织者确认；本地执行日志不能抵御具备文件修改权限的人，首次本地执行也不会被自动标成盲测。

未配置外部模型。条件 LangGraph、模型工具协议与预算已有代码和本地验证，真实供应商连通仍需在维护者配置之后执行 live canary。默认关闭时的退出码 2 不计为真实模型调用成功。

## 尚未执行或实现

- 未运行 Docker 镜像构建或 Compose；当前环境没有 Docker CLI。
- 没有外部 Git 远端，GitHub Actions 仅更新配置，没有远程运行记录；没有公网部署。
- 没有完成独立人工复核、新盲测、真实用户实验或生产压测。
- 没有站内小说全文、全量战锤小说覆盖、向量检索、神经重排或剧情生成；来源权限继续为 metadata-only。
- SSE、持久执行回放、异步索引／outbox、个人审核员角色、邮箱验证与密码找回仍为后续工作。

## 复现入口

依赖安装、服务构建和数据库配置见根 README。关键命令从仓库根执行：

```bash
python3 data/validate_seed.py
python3 data/validate_routes.py
python3 -m unittest discover -s data -p 'test_*.py' -v
apps/agent/.venv/bin/python -m pytest apps/agent/tests -q
apps/agent/.venv/bin/python -m pytest evaluation/test_metrics.py evaluation/test_review.py -q
apps/agent/.venv/bin/python -m pytest scripts/test-planner-canary.py -q
apps/agent/.venv/bin/python scripts/check-contracts.py
npm run evaluate:retrieval
# 先构建服务并设置专用 loreatlas_e2e JDBC 连接，随后执行：
npm run test:stack
```

实际本地运行时：JDK 21.0.12、Maven 3.9.11、PostgreSQL 16.15、Python 3.12.14、Node 24.19.0、npm 11.9.0、Chrome 156.0.8078.47、Playwright 1.62.1。锁文件中的主要框架为 Spring Boot 3.5.16、Next 16.4.2、React 19.3.1、LangGraph 1.2.16。CI／容器声明 Node 22；本次实际使用 Node 24。浏览器使用官方 Chrome 可执行文件覆盖，未把它描述为 Playwright 下载的默认 Chromium。
