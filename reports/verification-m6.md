# LoreAtlas M6 / v0.6.0 验收记录

验证日期：2026-10-22。M6 在已有目录、账户、五策略检索、纠错审核和阅读计划
之上增加持久推荐执行。本文将实际执行结果、故障修复和未验证范围分别记录；
机器可读汇总见 [m6-application-validation.json](m6-application-validation.json)。
M1–M5 历史报告及原评估标签保持原样。

## 本轮功能

### 账户任务与历史

登录账户可在 `/recommend` 明确选择后台执行，再从 `/runs` 查看自己的记录，
从 `/runs/[id]` 查看真实事件和当时保存的结果。既有同步推荐保留。任务请求、
排除条件、状态、事件和最终响应由 Java 写入 PostgreSQL，浏览器关闭订阅不会
主动取消任务。列表不包含完整结果；账户结果和执行记录不写入浏览器持久存储。

新增 7 个 Java 账户操作：创建、列表、详情、取消、删除、事件后缀和 SSE。
加上原有接口，共 41 个 Java 操作。Python 新增 NDJSON 执行流，共 4 个操作。
Flyway V5 新建执行、事件和调度锁表；既有目录、账号、会话、书架、纠错与
阅读计划由原表继续保存。

幂等键按账户和规范化显式输入绑定。第一次创建时才读取服务端书架并固定
有效排除列表；同一输入和 key 重试，仍返回原任务。改变书架不会修改历史，
新 key 才建立使用最新进度的新执行。改变请求却复用旧 key 返回 409。

历史结果保存返回作品字段、推荐理由、来源 ID、执行统计和 trace；不声称
额外归档了完整来源元数据或网页正文。历史页明确区分保存的结果与当前作品、
来源链接和书架状态。表单中显式提交的条件也与描述中解析出的条件分别标注。

### 真实进度与取消

Python 从同一次 LangGraph 执行逐节点产生 trace，再以 NDJSON 向 Java 发送。
Java 严格检查帧类型、顺序、重复键、大小、唯一终端、截断和最终 trace 一致性，
并继续校验返回结果的分类、人物、中文版本依据、排除条件与来源关联。
浏览器通过 SSE 读取已经提交的事件，不使用随机百分比或演示延迟。

SSE 支持事件序号、`after` 和 `Last-Event-ID`；两个显式游标必须一致。心跳
不推进事件游标。鉴权、所有者和游标错误在响应提交前返回显式 JSON 错误，
会话撤销或提交后的发送故障结束订阅。前端对读取量、帧大小、连接期限和
重连次数设上限；最终结果从详情接口读取。

取消与完成在数据库事务中竞争，只有一个终态生效。取消不撤回已经发生的
读取或远端调用；旧 HTTP 请求尚在清理时保留执行额度，删除可能暂时返回
`RUN_ACTIVE`，界面会提示稍后重试。终态删除连同事件和结果一起完成，不影响
书架。详情、事件、订阅及修改均执行账户所有者检查，其他账户得到 404。

`succeeded` 只表示收到并校验了完整工作流响应。空结果、需要澄清或含规划器
失败警告的响应仍按原 `execution.stopReason` 展示，不能把状态当作推荐质量
或实际外部模型成功调用的证明。

### 并发与恢复

每账户最多 2 条活跃任务、100 条保留记录；数据库全局最多 20 条排队任务和
2 条占用中的执行认领。调度锁只保护短事务，不在数据库事务内等待远端 HTTP。
Worker 使用有限线程和有限队列；每个 Java 实例最多 16 个 SSE 订阅。

认领绑定实例和 30 秒期限。重启后 queued 可以继续认领；到期的 running 标记
`interrupted`，不会自动重复可能已发生的外部调用。启动不会终止其他实例仍
有效的认领，迟到结果也不能恢复已结束的任务。数据库状态与对应事件在同一
事务中提交；这里没有承诺外部系统的 exactly-once。

这些额度只覆盖持久推荐任务。Python 同步公开入口仍有独立的请求、CPU 和
工具预算，不能将它们写成整个系统所有请求的统一并发上限。100 条账户历史
也不等于整个部署的全局磁盘保留政策。

## 实际验证结果

| 验证项 | 最终实际结果 | 证据 |
| --- | --- | --- |
| 数据结构、引用及权限 | 38 部目录、7 条路线校验通过；10 / 10 不变量测试通过 | `data/validation-report.json`、`data/reading-routes-validation.json`及汇总 JSON |
| Java + PostgreSQL 全套 | 129 / 129 通过，0 跳过 | [backend-m6-validation.json](backend-m6-validation.json) |
| Java + H2 全套 | 129 项中 125 通过、4 项 PostgreSQL 专项跳过，0 失败 | 同上 |
| V4 → V5 已有数据迁移 | PostgreSQL 全套内通过；旧应用表和迁移历史保留 | 同上；不另加到 129 的总数 |
| Python Agent | 260 / 260 通过，其中新增流式测试 30 项 | [agent-m6-tests.xml](agent-m6-tests.xml)、[agent-m6-validation.json](agent-m6-validation.json) |
| 指标与人工复核工具 | 31 / 31 通过 | [evaluation-m6-tests.xml](evaluation-m6-tests.xml) |
| Canary 合成协议 | 13 / 13 通过 | [planner-canary-m6-tests.xml](planner-canary-m6-tests.xml) |
| 前端单元 | 53 / 53 通过，0 跳过 | [frontend-m6-validation.json](frontend-m6-validation.json) |
| TypeScript / Next.js 标准生产构建 | 通过；未保留跳过类型检查或临时诊断配置 | 同上 |
| OpenAPI | Java 41、Python 4；规范、生成新鲜度、路由覆盖及实栈响应验证通过 | `docs/openapi/`及实栈报告 |
| 真实 HTTP | 48 / 48 组通过 | system 7、account 9、review 8、retrieval 8、reading-plan 8、run 8；对应 `*-m6-smoke.json` |
| Playwright + Chrome | 35 / 35 通过，0 跳过、0 重试、0 flaky | [browser-m6-tests.json](browser-m6-tests.json) |
| 桌面／手机视觉 | 1440×1000、390×844，共 8 个页面状态、10 张实际截图检查通过 | [m6-visual-validation.json](m6-visual-validation.json) |
| 强制终止与恢复 | 2 条 running 中断；1 条 queued 恢复成功；已完成结果、事件和旧账户数据保留 | [stack-m6-verification.json](stack-m6-verification.json) |
| 活动 SSE 生命周期 | Next 代理在任务结束前送出已提交事件；断开不取消任务；撤销会话使打开的流到达 EOF | 同上 `crashRecovery.liveSseChecks` |
| 关闭模型 canary | `not_configured`、0 模型调用、空 cases、预期退出码 2 | [planner-canary-m6.json](planner-canary-m6.json) |
| 冻结 M4 五策略回归 | 170 / 170 执行；45 项空／澄清检查通过；0 约束违规、0 遥测错误、0 模型调用 | [retrieval-m6-regression.json](retrieval-m6-regression.json) |

Java 表中为最终唯一测试集合。4 个 H2 跳过是 2 项 PostgreSQL MVCC 专项和
2 项 PostgreSQL 迁移测试，均已在真实 PostgreSQL 运行。新增 4 项真实嵌入式
HTTP 测试包含在 129 中；先前 125 项、27 项复验和失败复现均在报告里分阶段
保留，没有累加成更多独立测试。

第二次完整三服务验收使用最终前端构建 `0FiCwLAOgyWp-xM0TxIuI` 和 Java JAR
SHA-256 `c5b49c8483cb97acceedfadab14c694ec1a2608db06564dc4d1cd29cade59f29`，
全部 HTTP、浏览器、关闭模型 canary 和真实 SIGKILL 恢复通过。随后正常传输
fixture 的预算调整只影响测试代码；42 个生产文件与打包阶段逐项一致，JAR
未变。汇总前再次比对后端 55、Python 8、前端 80 个验证文件的 SHA-256，
全部匹配。汇总 JSON 另保存执行脚本与规范的最终摘要，共 154 个去重文件。

崩溃探针先暂停自己启动的 Agent，建立 2 条 running 和 1 条 queued，再对
自己的 Java 进程发送 SIGKILL。恢复后验证旧请求和排除条件不变、崩溃前事件
前缀不变、每条中断任务只有一个终态，排队任务只产生一次 started。原会话、
书架、纠错提案及证据、公开审核历史、阅读计划、已完成推荐及事件均保持一致。
中断任务没有完整调用统计，报告记录为未知，没有补造“成本为零”。

活动 SSE 探针收到的是已提交的 accepted 事件，证明 Next 代理在任务结束前
转发事件；它不测量 Python 某一节点到浏览器的端到端首字节延迟。一次会话
撤销至流结束的观测值为 113.931 毫秒，仅为该样本，不是响应时限承诺。Python
节点在最终结果前输出 trace 的行为另由流式生命周期测试验证。

视觉检查使用真实三服务和 2 个合成账户，检查访客门槛、空历史、已完成详情和
历史列表；每个账户保存 1 条已读记录并执行 1 次规则 Agent 推荐。结果均为
12 条事件、1 部《伪神》、0 次模型调用。10 张图实际打开检查，中文正常、无
横向溢出或遮挡、0 页面异常、0 失败业务 API 请求。另记录 6 个非 API
`net::ERR_ABORTED`，逐次计数且不推断其原因。测试后注销，截图只作内部 QA，
不分发浏览器状态或截图文件。

## 联调问题与修复

第一次真实三服务验收中，原有 40 组 HTTP 检查全部通过；新增 8 组中 4 组
通过、4 组失败。普通持久推荐和五策略 NDJSON 已通过，失败集中在 SSE 的
未登录、越权和非法游标分支。正常已提交事件回放先完成，随后故意冲突游标
的断言收到 500 而不是 400。

原因是客户端声明 `Accept: text/event-stream`，共享异常处理器返回 JSON
错误对象时没有指定 `Content-Type`，Spring 内容协商再次抛异常，掩盖了原始
401／404／400。修复给统一错误 envelope 显式设置 `application/json`，保留
原状态和权限检查，并补真实嵌入式 Servlet HTTP 回归，而不只依赖默认 Accept
的 MockMvc 测试。首次结果见 [stack-m6-first-attempt.json](stack-m6-first-attempt.json)
和 [run-m6-first-attempt.json](run-m6-first-attempt.json)；该次未执行浏览器、
canary 或崩溃探针，不能将后续结果倒算到首轮。

修复后的一个 H2 全量阶段还发现正常分片传输 fixture 触发 `AGENT_TIMEOUT`：
该阶段共 129 项，1 项错误、4 项 PostgreSQL 专项跳过；出错用例耗时 1.284 秒，
测试类给所有传输共用了 700 毫秒期限。该运行与整栈验收同时发生，但未将
CPU 调度或环境负载认定为已经证明的根因。随后只调整测试结构：正常传输
采用 5 秒预算，故意卡住的故障客户端仍使用 700 毫秒，保留原超时与取消断言。
生产代码、默认 15 秒 Agent HTTP 期限及用于整栈的 JAR 均未改变。最终
PostgreSQL／H2 全套结果单独记录，不把重跑次数加到唯一测试数量中。

最终构建前还审查了账户切换时的渲染边界：新增历史页面按认证修订和运行 ID
控制可见状态；既有同步推荐结果也增加当前账户渲染校验，避免只依赖 effect
清空旧结果。晚到响应仍受认证范围保护。

开发阶段还修正了接口扫描器对空路由后缀的处理：此前正则漏掉新控制器根路径
的 GET／POST，调整后验证全部 41 项 Java 操作。前端曾在受限执行环境中构建
失败，临时诊断配置随后完整移除；最终使用标准 Next.js 类型检查和构建。
Python TestClient 在受限执行模式中也曾超时；授权本地执行通过，不将观察到的
环境差异描述为已经证明的操作系统根因。详情保留在各服务验证报告中。

## 数据与评估边界

本轮没有更改数据集：仍为 38 部独立长篇（中古 8、AOS 11、30K 7、40K 12）、
35 项来源、24 个人物／派系、63 个关系、19 条版本记录、4 部已核实正式中文
版本的作品、7 条路线和 19 个步骤，站内全文为 0。没有宣称覆盖所有战锤小说。

M4 冻结语料仍为原始 30 部和 34 个 provisional 查询，文件和 qrels 未修改。
本轮 170 次五策略执行与 45 项空结果／澄清检查用于已有回归，不构成独立盲测
或新增作品质量验证。已曝光的 held-out 保持曝光记录；排名指标不能用于声称
生产推荐质量或用户满意度。

M5 的 8 条开发者草拟查询、两份空白复核表和 70 项待判断保持原样，实际完成
独立人工复核仍为 0。工具只校验结构、覆盖和来源关联，不能自动证明评审者
身份、独立性或来源足以支持主观相关性判断。发布晋级仍阻塞在外部审查条件。

## 升级与复现

依赖和启动方式见根 [README](../README.md)，演示见
[demo-m6.md](../docs/demo-m6.md)，字段与错误见
[run-contract.md](../docs/run-contract.md)，设计取舍见
[run-design.md](../docs/run-design.md)。从 M5 启动新 API 时 Flyway 应用 V5。
空目录才自动初始化种子；本轮种子未变，不需要为 M6 重新导入并覆盖人工修订。

PostgreSQL 集成测试使用专用 `loreatlas_test`；整栈脚本只接受
`loreatlas_e2e`。脚本启动自己的三个服务、验证真实 HTTP 和浏览器，短暂暂停
自己的 Agent 并强制终止自己的 Java 进程，最后恢复并关闭这些服务。它不清空
数据库；合成测试账户和审核记录可能留在测试库。临时目录修改应恢复原值。

```bash
python3 data/validate_seed.py
python3 data/validate_routes.py
python3 -m unittest discover -s data -p 'test_*.py' -v
apps/agent/.venv/bin/python -m pytest apps/agent/tests -q
apps/agent/.venv/bin/python -m pytest evaluation/test_metrics.py evaluation/test_review.py -q
apps/agent/.venv/bin/python -m pytest scripts/test-planner-canary.py -q
apps/agent/.venv/bin/python scripts/check-contracts.py
npm run evaluate:retrieval
# 先构建 Java 与 Web、安装 Agent，并配置专用 PostgreSQL：
npm run test:stack
```

实际本地运行时：JDK 21.0.12、Maven 3.9.11、PostgreSQL 16.15、H2 2.3.232、
Python 3.12.14、Node 24.19.0、Chrome 156.0.8078.47、Playwright 1.62.1。
锁定框架为 Spring Boot 3.5.16、Next 16.4.2、React 19.3.1、LangGraph 1.2.16、
FastAPI 0.153.0。CI／容器声明 Node 22，本次实际使用 Node 24；浏览器使用
指定的 Chrome 可执行文件，不冒称 Playwright 下载的默认 Chromium。
验收后关闭本轮启动的三服务和 PostgreSQL，保留测试库数据文件。

## 尚未验证或交付的范围

- 未配置真实外部模型；合成协议测试、规则规划和关闭模型 canary 不能算供应商接线成功。
- 未运行 Docker 镜像构建或 Compose；当前环境没有 Docker CLI。
- 没有外部 Git 远端、远程 GitHub Actions 运行记录或公网部署。
- 未完成独立人工标注、新盲测、真实用户实验、生产压测或多主机部署验证。
- SSE 配置了 20 秒订阅超时并限制数量；尚未证明真实慢读 TCP 连接一定在该时限内物理释放。最坏发送行为仍依赖 Servlet 容器。
- 没有新增小说全文授权、全量目录、向量检索、神经重排、索引 outbox、个人审核员角色、邮箱验证或密码找回。
