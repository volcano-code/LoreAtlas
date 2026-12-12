# M5 可选模型规划器与真实调用验收

模型规划器默认关闭。未配置时，`agent` 策略使用明确标识的条件规则规划器；`baseline`、`bm25`、`hybrid`、`rerank` 都不依赖模型。设置了凭据、健康检查成功或模拟测试通过，均不代表真实模型链路已经验收。**本轮实现尚未验收真实外部模型调用。**

配置与执行以 [planner.py](../apps/agent/src/loreatlas_agent/planner.py)、[workflow.py](../apps/agent/src/loreatlas_agent/workflow.py) 和 [M4 合同](retrieval-contract.md) 为准。

## 五个服务端环境变量

这些变量只用于 Python agent 进程。它们不是浏览器配置，也不会由 canary 脚本自动设置。

| 变量 | 默认值 | 启用时的要求 |
| --- | --- | --- |
| `LOREATLAS_PLANNER_ENABLED` | `false` | 显式设置为 `true` 才启用模型规划。关闭时忽略其他模型配置，继续使用条件规则策略。 |
| `LOREATLAS_PLANNER_BASE_URL` | 未设置 | 必填固定 HTTPS API 根路径；实现追加 `/chat/completions`。可带 `/v1` 等网关前缀，不能带凭据、查询参数、片段或相对路径。不要把完整 `/chat/completions` 终点填在这里。 |
| `LOREATLAS_PLANNER_MODEL` | 未设置 | 必填供应商当前支持的模型 ID；项目不提供默认模型或自动选型。 |
| `LOREATLAS_PLANNER_API_KEY` | 未设置 | 必填服务端密钥，通过运行环境或密钥管理系统注入。禁止写入仓库、浏览器存储、报告或命令输出。 |
| `LOREATLAS_PLANNER_ALLOW_LOCAL_HTTP` | `false` | 仅本地协议测试需要：设为 `true` 才允许 `localhost`、`127.0.0.1`、`::1` 的 HTTP 服务；其他地址仍要求 HTTPS。 |

启用但缺少必填项、URL 不合规或字段格式无效时，服务在启动校验阶段失败。配置错误不会静默变成一次“模型调用成功”，也不会改写用户条件。模型不可用时可由读者显式切换到固定检索策略。

修改服务端环境后需重新启动 agent，再读取 `GET /v1/capabilities`。前端通过同源路径 `/agent/v1/capabilities` 获取同一状态。`llmConfigured=true`、`planner=llm` 表示配置已加载，不能证明供应商连通或某一次模型调用成功。每次推荐的 `execution.modelCalls`、`execution.stopReason` 和 `trace` 记录本次实际执行。

## 模型能看见什么、能决定什么

每次请求仅发送当前用户查询、固定动作说明，以及下列汇总观察：

- `candidateCount`：已检索候选数量。
- `desiredCount`：用户要求的推荐数量。
- `actions`：已完成的动作名列表。
- `lastAction`：上一动作名，首次为 `null`。

目录返回的书名、简介、实体资料、作品与来源记录、证据摘录、小说内容以及账户身份、书架、会话 Cookie、CSRF 值都不会作为规划上下文发给模型。用户查询本身仍会发送给已配置的供应商，因此输入框中的文字应视为一次外部模型请求的输入。元数据的 `llmContext=false`、`embedding=false`、`fullText=false` 权限保持不变；启用规划器不授予新的内容使用权限。

模型只能选择 `search_bm25`、`search_hybrid`、`rerank`、`finish`、`clarify` 中的一个动作，函数参数必须是空 JSON 对象 `{}`。服务端验证工具名、动作顺序、重复调用和预算。模型不能提交 URL、SQL、书目结果、改写后的查询或新的筛选条件，也不能触发写库。最终候选来自当前完整目录快照，并再次核对分类、人物关系、中文版本要求、排除清单、来源及重复项。

模型返回的自由文本、原始响应和推理内容不进入前端执行轨迹。轨迹只展示服务端生成的动作、计数、状态与简短说明。BM25、RRF 与确定性特征分仍是本地排序信号；启用规划器不会将它们变成置信度、向量检索或神经重排结果。

## 预算与失败行为

| 边界 | 当前实现 |
| --- | --- |
| 模型调用 | 每次推荐最多 3 次；失败尝试也计入预算，没有隐式无限重试。 |
| 单次供应商调用 | 3 秒总期限，覆盖响应头与完整响应体；最多读取 128 KiB 响应。 |
| 整次推荐 | 默认 12 秒总期限；等待目录、CPU 执行队列和模型响应均包含在内。 |
| 目录工具调用 | 最多 8 次，只允许固定只读目录路径。 |
| 本地 CPU 工作 | 每个工作流实例最多 2 个未完成任务；请求取消后，任务完成才释放并发票据。 |
| 重定向与代理 | 不跟随重定向；专用 HTTP 客户端不继承环境代理、浏览器 Cookie 或账户认证。 |

供应商返回未知工具、多工具调用、非空参数、非法动作顺序、错误状态、超大响应或不可解析的结果时，运行明确报告 `provider_error` 和服务端警告；不会伪装成一次成功的模型执行。3 次模型调用用完后，终止原因是 `budget`，返回的候选仍需通过最终核验。正常的无结果或需要澄清也保留各自终止原因，不自动放宽条件。

12 秒是默认服务配置。若维护者调整已有的 `LOREATLAS_AGENT_TIMEOUT_SECONDS`，需要同步检查 Java 桥接的 15 秒默认期限、浏览器的 18 秒期限和 canary 的 15 秒单次请求期限；调大 Python 超时不会自动改变其他层。

## 协议兼容范围

适配器使用 Chat Completions 的 `tools` / function-call 格式，每次要求一个工具调用。它不使用 Responses API，也不依赖供应商 SDK。对于官方 `api.deepseek.com` 主机，额外发送 `thinking: {type: "disabled"}`，以配合 `tool_choice: "required"`。

截至 2026-10-21，DeepSeek 的官方 [Chat Completions API](https://api-docs.deepseek.com/api/create-chat-completion/) 文档说明 `required` 和指定工具选择不能用于 thinking mode；官方 [Tool Calls 指南](https://api-docs.deepseek.com/guides/tool_calls/) 给出了非思考模式的函数调用格式。这里仅据此实现协议适配，没有据此声明真实模型链路通过验收。

其他声称兼容 Chat Completions 的供应商，可能对 `tool_choice`、空参数 JSON Schema、模型 ID 或返回格式有额外限制。项目不会向其他主机自动注入 DeepSeek 专用字段。每个实际网关与模型组合都必须单独运行下述 canary；不能因为 HTTP 格式相似就承诺通用兼容。

## 运行真实模型 canary

[planner-canary.py](../scripts/planner-canary.py) 使用已经启动的 agent，默认地址 `http://127.0.0.1:18081`。它先读取能力接口；若未配置模型，立即输出 `status=not_configured` 并以状态码 `2` 退出，**不发送推荐请求、不设置环境变量、不启动或调用任何外部模型**。

在确认服务已由维护者配置好模型后，从项目根目录执行：

```bash
apps/agent/.venv/bin/python scripts/planner-canary.py \
  --agent http://127.0.0.1:18081 \
  --output reports/planner-canary-local.json
```

也可以在 `apps/agent` 中用 `uv run --frozen python ../../scripts/planner-canary.py`。脚本依赖 agent 已有的 `httpx`，不要求安装供应商 SDK。不提供 `--output` 时仅向标准输出写脱敏 JSON。

已配置时，脚本按顺序发起两个固定短查询：30K 的荷鲁斯、40K 的审判庭，各请求 1 个候选，策略均为 `agent`。这两项依赖当前种子目录中的对应书目；若目录已替换或移除关联，失败不能简单归因于供应商。运行配置过的 canary 会通过 agent 产生真实模型调用，应作为维护者主动执行的验收命令。

每项都必须满足 `planner=llm`、`modelCalls` 在 1–3 之间、`stopReason=completed`、至少一次合法目录调用、一个符合指定分类且有来源关联的候选，以及完整、顺序正确、无阻止/跳过步骤的执行轨迹。`provider_error`、`clarification`、`no_match`、`budget`、空候选或缺失模型调用都判为未通过。两个查询均通过才以状态码 `0` 退出；其他错误以 `1` 退出。

能力请求最多 3 秒 / 64 KiB；每个推荐请求最多 15 秒 / 2 MiB；脚本整体最多 35 秒。不跟随重定向，不继承 Cookie、认证或环境代理；不做自动重试。报告只包含计数、固定动作名和状态码，不保存密钥、供应商正文、用户查询、账户、候选内容、来源内容或书目 ID。

`scripts/test-planner-canary.py` 用合成 HTTP 协议数据验证未配置零推荐调用、真实调用标记要求、失败脱敏、流式响应容量和响应体超时。该测试不会访问外部模型，测试通过也不能替代真实 canary。

## 当前验收状态

- Java、前端和规则规划器的本地集成验证不依赖模型密钥。
- 模型协议、失败路径、调用预算及脱敏逻辑通过合成测试验证。
- 真实外部供应商、真实凭据与具体模型组合：**尚未验收**。只有维护者配置后执行 canary 并保存其真实结果，才可更新这一结论。
- M5 的三服务验收固定关闭外部模型，并另外读取运行中的能力接口；预期结果为 `not_configured`、`modelCalls=0` 和退出码2。该报告保存在 `reports/planner-canary-m5.json`，不能计为真实模型验收通过。手动运行使用新的报告路径，保留已有阶段的证据。
