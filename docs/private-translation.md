# 战锤图书馆的本机翻译

默认配置关闭翻译。Java 负责登录、文档授权、任务、用量、缓存和译审。只为本次明确勾选翻译授权的个人导入启用功能。旧导入保留原权限，发布书目和阅读授权均不自动开放翻译。

Python 进程仅提供 `POST /internal/v1/translate`，使用独立端口。它不挂载到公开 Agent，也不出现在公开 OpenAPI。浏览器只访问 Java 的 `/api/v1/me/translations` 路由。请勿为内部端口配置 Web 代理、隧道或公网映射。

## 同机启动

要求 Linux 主机上的 Ollama 已安装 `qwen3:8b-q4_K_M` 并监听 `127.0.0.1:11434`。服务端允许列表当前只有这一配置。`LOREATLAS_TRANSLATE_API_KEY` 只允许使用固定占位值 `local-only`，请勿填入外部 API 密钥。切换其他模型需要复核本机运行方式、上下文长度和质量后调整允许列表与测试。

从仓库根目录在可信终端执行下面的命令。共享令牌由本次启动随机生成，不要写入仓库或前端环境变量。仅在同一终端启动 Java 与 Python 时才会继承同一个值。Java 需要已有的个人文档密钥及数据库配置，保留原有值。

```sh
export LOREATLAS_TRANSLATION_SECRET="$(openssl rand -hex 32)"
export LOREATLAS_TRANSLATION_URL=http://127.0.0.1:18088
export LOREATLAS_TRANSLATE_MODEL=qwen3:8b-q4_K_M
(
  cd apps/agent || exit 1
  export LOREATLAS_TRANSLATE_ENABLED=true
  export LOREATLAS_TRANSLATE_ALLOW_LOCAL_HTTP=true
  export LOREATLAS_TRANSLATE_BASE_URL=http://127.0.0.1:11434/v1
  export LOREATLAS_TRANSLATE_API_KEY=local-only
  export LOREATLAS_TRANSLATE_TIMEOUT_SECONDS=30
  exec uv run --frozen uvicorn loreatlas_agent.private_api:app \
    --host 127.0.0.1 --port 18088 --no-access-log
) &
```

随后在同一终端按原有配置启动主机上的 Java API。不要同时启动第二个翻译工作进程。也可保留上面前三条 `export`，用下面的命令单独启动 Linux 主机网络上的 Python 服务。

```sh
docker compose -f compose.translate.yml up -d --build
```

该文件独立于默认 Compose 配置，主机回环地址不适用于隔离在其他网络命名空间的 Java 容器。停用翻译时先停止 Java 翻译任务，再移除 `LOREATLAS_TRANSLATION_URL` 和共享令牌并重启 Java。停止独立容器使用 `docker compose -f compose.translate.yml down`，运行该命令的终端仍需有共享令牌。

## 私有调用边界

- 只接受带单个 `Authorization: Bearer …` 标头的 JSON 请求，拒绝 Origin 和 Cookie。两端使用同一随机令牌，格式为 32 至 512 个可打印非空格 ASCII 字符。该令牌不发往 Ollama。
- 输入包含 UUID `requestId`、`model`、`segments[{id,text}]`、`terms[{original,translation}]`、`context` 和 `maxTokens`。每批最多 4 段，共 2400 个 UTF-16 单元，单段可放宽到 50000。词条上限 64，原词与译名各限 120 个 UTF-16 单元，参考上下文上限 500 个 UTF-16 单元，输出上限 65536 个 token。请求体上限 512 KiB，读取时间上限 5 秒。
- Python 以 1200 个 UTF-8 字节为单次正文预算，按句界、空白和字符依次尝试拆分长段，保留多词术语。每次仅携带片段包含的词条。先检查所有片段能否放入保守的 4096 token 窗口，预留指令和输出空间。密集术语触发局部细分。超过 128 次推理或无法放入窗口时整批拒绝派发。
- 单进程串行推理，不使用工具，不跟随重定向，不读取代理配置。上述配置下单次模型调用最长 30 秒，整批推理最长 110 秒。单段 50000 字符的拼接仅在模拟响应下验证。真实长段可能需要几十次推理，未保证在时限内完成。
- 所有片段都通过结构、段号、数字和非空校验后再合并，复核整段数字并限制译文总长为 100000 个 UTF-16 单元。成功时返回 `{requestId,translations:[{id,text}],usage:{inputTokens,outputTokens,cachedTokens}}`。用量取自实际响应，跨片段累加。Ollama 未单列缓存数时记录为 0。Java 的个人译文缓存命中另行统计。
- 明确未发送时返回 `NOT_DISPATCHED`。首个推理请求未能建立连接属于这种情况。已取得所有尝试的回执，但校验失败、后续连接被拒或剩余时间不足以再发起一次完整推理时，返回 HTTP 422 和 `INVALID_TRANSLATION`、请求编号与已知用量，不返回局部译文。调用中断、缺失回执或读取超时返回 HTTP 502 和 `INDETERMINATE`，任务需核对，不自动重发。未经人工校对的译稿仍可能出现术语或语义错误。

## 可复现验收

从仓库根目录运行离线测试和可选的本机实测。

```sh
(cd apps/agent && uv run --frozen pytest -q tests/test_translate_segments.py tests/test_book_batches.py)
(cd apps/agent && uv run --frozen python check_local_translation.py)
```

第二条命令通过进程内 HTTP 客户端调用私有应用，向固定回环模型发送两次自写样本，覆盖单段和四段，检查荷鲁斯、死亡守卫的译名与数字。脚本只输出样本版本、输入输出摘要、请求编号、时间、校验结果与用量，不读取用户书目。通过这里只能确认 Python 与本机模型链路。

整书回归可在本地单独运行，CI 的 H2 作业也会执行。需要 Java 21、Maven、按锁文件同步的 Agent 环境和空闲回环端口 18089、28089。完成依赖安装和打包后，仿真检查仅使用本机回环，不依赖外网、真实模型或外部凭据。

```sh
(cd apps/api && mvn -B -DskipTests package)
(cd apps/agent && uv sync --frozen)
apps/agent/.venv/bin/python scripts/translation-smoke.py
```

脚本在临时目录启动独立 Java API 和随机命名的 H2 内存库，生成临时用户及密钥。仿真端按同一私有输入协议校验每批并生成可比对的合成译文。模型字段仅用于匹配 Java 允许列表。100 章、10000 段在第 37 章末暂停后恢复，逐页比对全部段落、顺序、用量与 SSE 游标，核对个人缓存、跨账户隔离、422 回执入账与手动重试、断连后禁止重发、译审和撤权。只输出计数与通过状态，失败时给出阶段和原因。不得将仿真耗时或用量当作真实模型吞吐、价格或翻译质量。
