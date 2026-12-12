# LoreAtlas M4 / v0.4.0 验收记录

验证日期：2026-10-21（北京时间）。本轮在 M3 已完成的账户、书架、纠错与审核基础上开发，保留历史报告。下面列出实际运行结果及其适用范围。

## 已交付能力

- PostgreSQL 完整一致书目快照及稳定 SHA-256，作品、来源、实体变化均影响修订。
- baseline、BM25、关系融合 RRF、特征重排、条件 Agent 五策略；API 默认 baseline，网页默认 rerank。
- 真正包含条件分支的 LangGraph 调度。默认规划器是规则策略；可选模型只能选择五个空参数注册动作。
- 服务端硬条件与证据复核、候选去重、未知词项保守处理、真实动作／HTTP／模型尝试计数。
- 12 秒默认总截止、8 次目录读取和3次模型尝试预算；CPU 工作下放并保持实际并发上限。
- 前端策略、来源、排序分数、执行轨迹、能力配置状态；账户推荐继续使用服务端已读排除。
- 34 查询 × 5 策略的冻结比较、独立指标测试、真实 HTTP 与浏览器验收；保留首次失败和曝光记录。

## 实际验证结果

| 验证项 | 结果 | 证据 |
|---|---|---|
| Java + PostgreSQL 16.15 | 70 / 70 通过，0 跳过 | `m4-application-validation.json` |
| Java + H2 | 70 项中69通过，1项明确跳过 | 同上；跨表并发快照仅在 PostgreSQL 验证 |
| Python Agent | 230 / 230 通过 | `agent-m4-tests.xml` |
| 独立评测指标 | 6 / 6 通过 | `evaluation-m4-tests.xml` |
| Canary 合成协议回归 | 13 / 13 通过；未调用真实供应商 | `planner-canary-m4-tests.xml` |
| 前端单元测试 | 31 / 31 通过 | `m4-application-validation.json` |
| TypeScript / Next.js 生产构建 | 通过 | 同上 |
| OpenAPI | 26 Java + 3 Python 操作；规范、导出文件、路由覆盖、种子校验通过 | `scripts/check-contracts.py`，完整实栈同时检查实际响应 |
| 真实 HTTP | 32 / 32 组通过 | `system-m4-smoke.json` 7组、`account-m4-smoke.json` 9组、`review-m4-smoke.json` 8组、`retrieval-m4-smoke.json` 8组 |
| Chromium 浏览器 | 26 / 26 通过，0 跳过、0 重试、0 flaky | `browser-m4-tests.json` |
| 桌面／移动端视觉检查 | 1440×1000 与 390×844；无横向溢出、无页面异常 | `m4-application-validation.json`；仅访客检查，内部截图不随源码分发 |
| 实际服务上的模型 canary | `not_configured`，`modelCalls=0`，退出码2；未发出推荐或供应商请求 | `planner-canary-m4.json`；不计为真实模型验收通过 |
| Java 实际进程重启 | 原会话、书架、提案、证据及公开审核历史均保留 | `stack-m4-verification.json` |
| 五策略离线回归 | 170 / 170 完成；约束违规0，遥测错误0，45项空／澄清检查通过；模型调用0 | `retrieval-m4-evaluation.json` |
| 合法大快照合成 probe | 3,305,290 bytes、200部作品／50共享实体；配置1秒截止，0.255155秒完成 | `retrieval-m4-capacity.json`，仅本机合成单次回归 |

模型 canary 与视觉检查的独立记录分别见 `planner-canary-m4.json` 和 `m4-application-validation.json`；未配置模型不计为真实供应商验证成功。

实栈与视觉验收后，仅将页脚的版本文案从 M3 更正为 M4，并再次执行 Next.js 生产构建（包含 TypeScript 检查），结果通过。该次文案变更后的构建及文件 SHA-256 记录于 `m4-application-validation.json` 的 `web.finalFooterRebuild`；没有将此前的完整实栈验收冒充为文案变更后的再次全量运行。

### 测试范围

Java 新增测试检查稳定修订、仅来源／实体变化、实际 UTF-8 字节容量、行数上限、PostgreSQL 两事务交错下的跨表一致读取，以及账户策略透传、遥测格式与硬约束检查。H2 的 REPEATABLE_READ 不能提供同样的跨表 MVCC 保证，因此该项在 H2 中跳过，完整断言在 PostgreSQL 通过。

Agent 测试覆盖独立手算 BM25、RRF贡献、确定性重排、多字段与中文分词、假证据／重复／悬空引用、模型动作协议与顺序、错误清理、无正文数据传输、响应字节上限、整体截止和真实 CPU 工作并发票据。固定检索不会因服务器配置了模型而偷偷调用模型。

浏览器回归保留 M1–M3 的22项，新增4项检索测试，覆盖策略真实透传、来源及分数说明、移动端展开轨迹、未知词项空结果、账户自适应策略与服务端已读排除。账户和管理测试关闭 trace、截图及视频，未保存会话或密钥。

实栈使用专用 `loreatlas_e2e` PostgreSQL 数据库、真实 Java JAR、FastAPI 和 Next.js 生产构建。脚本随机生成管理凭据，测试后关闭启动的服务；不清空数据库。测试用修订恢复原始书目及来源，测试账户和不可变审核记录保留在专用库。

旧功能的HTTP脚本保留其原有milestone标签（例如审核脚本为M3），M4报告另用`executionRelease=0.4.0`与本次checkedAt标明是在当前版本执行的回归，不是复制历史成功记录。

## 评估结果的准确含义

标签状态为 `provisional_not_independent_human_gold`。语料为现有30部作品，查询34条，其中20条dev、14条held-out，25条有排序标签、9条为空结果／澄清任务。有效 k 为请求 k=3 与冻结最大返回数量的较小值。以下是25条排序任务的均值；空／澄清任务不以虚假的满分进入排序均值。

| 策略 | nDCG@有效k | Recall@有效k | MRR@有效k |
|---|---:|---:|---:|
| baseline | 0.86524 | 0.73214 | 0.86000 |
| BM25 | 0.92000 | 0.81500 | 0.92000 |
| hybrid | 0.97047 | 0.85214 | 0.96000 |
| rerank | 1.00000 | 0.85214 | 1.00000 |
| agent-policy | 1.00000 | 0.85214 | 1.00000 |

这些数据只描述本批小型书目标签。nDCG 为1不表示系统对任意问题100%准确，Recall没有达到1也与返回数限制有关。本轮没有独立人工标注，没有实际用户实验，也没有生产延迟／并发压测。模型 Agent 未参与这组对照，所有模型计数为0。报告的 `promotionGate` 仍是 `blocked`。

### 首轮失败、修复与曝光

首次完整评估完成170次运行，但其中一个合成陌生中文对象因共有词项被四个新策略误匹配。原始结果保存在 `retrieval-m4-evaluation-first-heldout.json`，SHA-256：

`7762a4daf4a60c32e649c4802b5bd89f81df04bbaef23e2902cf0bf78f72c657`

修复采用通用保守规则：没有解析实体时，所有有效查询词必须受当前硬过滤后语料词汇支持，否则为空。独立合成测试覆盖了该规则。没有修改查询、qrels、BM25常量、RRF常量或特征权重。

修复后报告明确为 `exposed_regression_reexecution`。首次报告的hash由曝光记录校验，后续评测不允许把同一held-out冒充新的盲测；需要新的独立人工审阅和未见集合才能评估泛化。

冻结查询SHA-256：`2f531a8341cc09b07d9cff0a4d6c96fe0ccef8a5c369a00742fd26d67e9ad4bc`。

种子数据SHA-256：`28b3450275b8a97a6d85d815e2cc529e767be612e5b5db1d7caf08c7130daea7`。

回归执行代码聚合SHA-256：`fb77fbf0c13233698cd915b78652ccd868696cd68dd47228e7043541342a002b`。报告逐文件记录了执行时的未提交实现hash；其中gitHead指向当时的M3基线，而不是声称这些结果来自未修改的M3。

## 本轮发现并修复的其他问题

1. **最终去重**：评分结果即使重复返回同一合法作品，最终独立核验现在也保持唯一ID，不能在恢复检索顺序时重新引入重复。
2. **计算阻塞和取消**：合法3.3MiB共享实体输入在原同步实现中曾超过1秒配置并到16.324742秒才报超时。现在每次只分词一次共享实体，并用查询词频／完整长度保持评分等价；验证和评分下放到至多两个实际CPU任务，超时不提前释放仍运行任务的票据。当前合成probe在0.255155秒完成。旧观测没有保存原始代码／输入hash，因此不是严格成对性能基准，也不能推出吞吐提升倍数。
3. **验收profile标签**：首次实栈扫描31/32组通过；脚本多余的 `SPRING_PROFILES_ACTIVE=default` 导致健康返回literal default，与新的 PostgreSQL profile断言冲突。JDBC和驱动从始至终是PostgreSQL。移除冗余profile覆盖后，32组HTTP、26项浏览器及重启验证全部通过。诊断保留于 `stack-m4-first-attempt.json`。
4. **跨语言可空评分**：baseline的`retrieval:null`视为未提供评分，Java桥接与前端一致；新策略仍严格检查遥测结构和评分数值。

## 未完成或没有运行的事项

- 没有真实模型供应商key或live canary成功记录。合成协议测试证明本地边界和接线逻辑，不能证明远端供应商可用性。
- 没有 dense/vector检索、神经重排、剧情生成或小说全文；来源的embedding／llmContext／fullText权限均保持false。
- 目录仍为30部作品、24来源、17实体、45关系、16版本记录，其中4部有核实中文译本、站内全文0；没有宣称全量覆盖。
- 没有SSE、持久运行回放、异步索引／outbox、个人审核员角色、邮箱验证或找回密码。
- 环境没有Docker CLI，未构建镜像或运行Compose；CI配置已更新，但没有远程Git仓库，GitHub Actions未实际运行；没有公网部署。
- H2不替代生产PostgreSQL并发验收；合成容量probe不替代负载、安全审计或生产SLA验证。

## 复现入口

使用提交的锁文件安装依赖。主要命令见根README；关键入口如下：

```bash
apps/agent/.venv/bin/python -m pytest apps/agent/tests -q
apps/agent/.venv/bin/python -m pytest evaluation/test_metrics.py -q
apps/agent/.venv/bin/python -m pytest scripts/test-planner-canary.py -q
apps/agent/.venv/bin/python scripts/check-contracts.py
apps/agent/.venv/bin/python scripts/evaluate-retrieval.py --output reports/retrieval-m4-evaluation.json
apps/agent/.venv/bin/python scripts/retrieval-capacity-probe.py
# 先按 README 构建服务并设置专用 loreatlas_e2e JDBC 配置
npm run test:stack
```

实际运行时：JDK21.0.12.1、Maven3.9.11、PostgreSQL16.15、Python3.12.14、Node24.19.0、npm11.9.0。源码锁定的关键框架包括 Spring Boot3.5.16、Next16.4.2、React19.3.1、LangGraph1.2.16；CI和容器声明Node22，但本轮本机运行版本为Node24。
