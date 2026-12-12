# M4 检索、规划和评估设计

## 本轮解决的问题

旧流程能执行书目筛选和人物关系查询，但把多字段自然语言整体作为子串检索，召回比较有限；流程顺序固定，也缺少可复现的策略比较。M4 保留该流程作为 `baseline`，新增可单独执行的词法检索、关系融合、特征重排与条件调度。所有结果仍只依赖当前目录中的书目事实。

当前数据只有 30 部作品，来源权限仅允许 metadata。本轮选择可解释的本地检索，既不创建向量，也不把来源文字交给模型；使用 RRF 不要求底层一定有向量召回。实现不依赖 Elasticsearch 服务，直接在有严格容量上限的完整快照上计算。

## 一次推荐的数据边界

Java 仍是唯一书目写入方。新接口 `GET /api/v1/catalog/snapshot` 在 PostgreSQL 的一个 REPEATABLE_READ 事务中读取作品、关系、版本、人物与来源，返回完整数据以及规范化内容的 SHA-256。只有来源或人物发生变化，也会使 revision 改变。

每次新策略请求读取一次新快照。同一次规则或模型规划循环复用该快照，避免第一步与第二步看到不同的数据版本。超过 500 部作品、500 个人物／派系、2000 项来源或 4 MiB 时，接口返回 `413 SNAPSHOT_CAPACITY_EXCEEDED`，不截取部分目录伪装全量。Python 同时检查实际响应字节、完整性、重复 ID、引用、来源权限和中文译本状态。

这一保证通过真实 PostgreSQL 的双事务交错测试验证。H2 只用于显式的开发／测试 profile，其隔离行为不能替代这一测试；H2 运行会明确跳过此项。M4 无新增数据库迁移，继续使用 V1–V3。

## 五个可比较策略

| 策略 | 真实执行 | 适用范围和限制 |
|---|---|---|
| baseline | 原有实体查询、目录子串查询、来源核验 | 保留 API 默认行为和历史对照；通常 2 次 HTTP 读取 |
| bm25 | 元数据词项频率和文档长度评分 | 支持跨书名、作者、系列等字段的词项匹配；纯分类请求可能没有词法结果 |
| hybrid | BM25 与已核实实体／分类通道进行 RRF | 实体必须有对应关系证据；分类通道仅用于纯分类浏览 |
| rerank | hybrid 候选加确定性特征排序 | 当前网页默认；分数不是正确率或置信度 |
| agent | 根据候选数选择注册动作，再独立核验 | 默认是条件规则策略；只有显式配置后才用模型选择动作 |

### 词法处理与排序

Unicode NFKC 与大小写规范化后，拉丁文本使用词项，连续中文使用重叠双字词项。各字段边界分别处理，不把两个无关字段的尾字和首字拼成词。索引内容来自书名、中文名、别名、作者、系列、原创书目简介和已核实关系实体的名称／别名。

硬条件先于评分执行：分类、指定实体、正式中文版本以及排除作品共同约束候选。BM25 的语料统计也只使用符合硬条件的集合。固定 `k1=1.2`、`b=0.75`，每个不同查询词项计入一次。RRF 使用等权通道与 `1 / (60 + rank)`，rank 从 1 开始；并列以作品 ID 稳定排序。

特征分为 `10 × 精确书名或别名匹配 + 2 × 关系角色权重 + 查询词项覆盖率`，角色权重为主角 3、重要角色 2、背景 1。并列继续比较融合分、词法分与作品 ID。最终候选最多 100 项，再按用户请求返回 1–5 项。这不是神经网络重排器，参数没有根据本轮 held-out 分数调优。

### 陌生查询与漏召回的取舍

首次冻结评估暴露了一个误命中：一个陌生中文对象仅凭共有双字词项就返回了无关作品。首轮失败报告完整保留于 `reports/retrieval-m4-evaluation-first-heldout.json`，曝光过程记录于 `evaluation/heldout-exposure.v1.json`。

修复采用保守的目录词汇规则：没有已解析的实体时，查询中的全部有效词项都必须能在当前筛选后目录词汇中找到；存在不支持的词项就返回空结果。已经解析的人物／派系仍可依赖对应的已核实关系。不会删掉未知词后悄悄改成分类推荐。

这会牺牲未登记同义词、口语改写与拼写错误的召回，也不能证明模型理解了某个对象。页面应提示补充或修改书名／分类／实体；数据建设应通过有来源的别名和关系补齐。之后重跑的 held-out 已经曝光，必须称为回归，不能作为独立泛化证据。

## 真正存在的条件执行图

```mermaid
flowchart TD
    Parse[解析硬条件] -->|需澄清| Verify[最终独立核验]
    Parse -->|可检索| Snapshot[读取完整快照]
    Snapshot --> Resolve[核对实体]
    Resolve -->|固定策略| Search[执行本地检索]
    Resolve -->|自适应策略| Plan[选择注册动作]
    Plan -->|检索或重排| Search
    Search -->|自适应策略| Plan
    Search -->|固定策略| Verify
    Plan -->|结束、澄清或预算耗尽| Verify
```

默认规则策略先检索 BM25。候选不足时执行 hybrid；有多个候选时可执行 rerank；否则结束。因此不同观察会产生不同路径，但这仍是显式规则，不被描述为模型自主规划。

可选模型只接收原始用户问题及四个统计字段：候选数量、期望数量、已执行动作、上一个动作。工具只有 `search_bm25/search_hybrid/rerank/finish/clarify`，参数必须为空对象。模型不能修改查询和硬条件、选择作品 ID、读取账号、访问任意 URL 或执行写操作。服务端拒绝重复动作、未知动作、错误顺序和格式异常。

最终核验与规划、评分分离：作品必须与本次快照中的记录一致，分类、实体证据、中文版本和已读排除重新检查，重复 ID 去重。输出推荐理由来自受控模板和目录证据，模型的自由文本不进入结果。

## 预算、取消与真实遥测

| 边界 | 当前实现 |
|---|---|
| 目录 HTTP 读取 | 每次推荐最多 8 次；新策略一般 1 次快照 |
| 模型请求 | 最多 3 次尝试，失败同样计数；不自动重试 |
| 单次模型等待 | 3 秒整体截止，实际响应最多 128 KiB，无重定向 |
| 推荐总体 | 默认 12 秒；Java 桥接 15 秒，浏览器 18 秒 |
| HTTP 并发 | 默认 8 个请求槽，繁忙返回 429 |
| 实际 CPU 任务 | 每个服务 workflow 实例最多 2 个；排队等待也受请求截止限制 |
| 执行轨迹 | 最多 32 项，只有服务端动作、状态、计数和耗时 |

把同步检索放进 `asyncio.timeout` 并不能中断其计算。实际合成输入曾重现这一问题，因此现在验证和评分在后台线程执行。调用者超时后停止等待，线程自然结束才释放 CPU 票据；不会因为请求取消而继续无限创建后台工作。线程不是强制终止机制，进程级资源隔离仍是未来规模化部署的工作。

共享实体只在每次检索中分词一次；每部作品只保留查询词频与完整文档长度，避免数百部作品重复复制所有实体词汇。独立 naive 实现对照验证评分等价。容量 probe 只证明该特定重现已修复，不代表吞吐压测或生产 SLA。

`toolCalls` 仅统计目录 HTTP 读取，`execution.retrievals` 记录本地动作，`modelCalls` 记录真实尝试。`llmConfigured` 仅表示配置状态。模型失败明确返回 `provider_error`，不会静默降级后仍声称完成模型规划。输出不包含隐藏推理、provider 正文、密钥或账户信息。

## 评估如何复现

在已安装 Agent 开发依赖的项目根目录执行：

```bash
apps/agent/.venv/bin/python -m pytest evaluation/test_metrics.py -q
apps/agent/.venv/bin/python scripts/evaluate-retrieval.py --output reports/retrieval-m4-evaluation.json
apps/agent/.venv/bin/python scripts/retrieval-capacity-probe.py --output reports/retrieval-m4-capacity.json
```

34 个冻结案例分为 dev 20、held-out 14，其中 25 项有排序标签、9 项为空结果／澄清。标签均标为 `provisional_not_independent_human_gold`，依据仅限当前书目、版本与关系，不是文学剧情评审。五种策略使用相同快照，逐案例记录 nDCG@k、Recall@k、MRR、硬条件违规、空／澄清结果、调用计数以及本机耗时；保留数据、问题、实现哈希。

独立指标测试验证手算结果、重复候选占位和伪造返回属性不能绕过约束。`scripts/retrieval-smoke.py` 另走真实 PostgreSQL → Java → Python HTTP 路径，证明离线 fixture 以外的接线。Playwright 检查访客和账户策略、执行记录、空结果以及服务端已读排除。

任何得分都只描述这批小型、临时标注且已曝光的数据。下一阶段应独立标注更多人物、派系、别名、复杂否定及真实失败查询，保留新的未见测试集；此前不能对外宣称生产推荐准确率或模型效果提升。

## 参考与实现入口

- [LangGraph workflows and agents 官方说明](https://docs.langchain.com/oss/python/langgraph/workflows-agents)：用于区分固定流程、条件规则与模型工具选择。
- [Elastic RRF 官方说明](https://www.elastic.co/docs/reference/elasticsearch/rest-apis/reciprocal-rank-fusion)：融合公式与一基排名；本项目自行实现，没有引入 Elasticsearch。
- `apps/agent/src/loreatlas_agent/retrieval.py`：词法检索、融合与特征评分。
- `apps/agent/src/loreatlas_agent/workflow.py`：LangGraph 调度、预算与最终核验。
- `apps/agent/src/loreatlas_agent/planner.py`：可选模型动作协议。
- [model-planner.md](model-planner.md)：配置与真实模型 canary。
- [../evaluation/README.md](../evaluation/README.md)：标签口径、指标、曝光记录和复现细节。
