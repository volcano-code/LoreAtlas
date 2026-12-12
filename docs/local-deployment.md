# M7 本机部署与运行诊断

本指南面向 v0.7.0 的本机开发部署。需要在你的电脑上执行一次真实的 Docker 构建、启动和浏览器验收，才能把“本机部署通过”记入项目经历。源码中的配置检查、裸服务测试和 CI 定义各自记录结果，不能代替这一步。历史执行证据见 [M7 验收报告](../reports/verification-m7.md)。

## 1. 准备环境

需要 Python 3.11+、可用的本机 Docker Engine 和 Docker Compose 2.20.0+。备份脚本依赖 POSIX 文件权限，推荐 Linux、macOS，或 Windows 的 WSL2 Linux 终端；WSL 项目放在 Linux 用户目录中。Docker 方式不要求宿主机预装 Java、Maven、Node.js 或 uv。

Docker 安装按 [官方 Engine 文档](https://docs.docker.com/engine/install/) 或 [Docker Desktop 文档](https://docs.docker.com/desktop/) 操作。先启动 Docker，再进入解压后包含 `compose.yml` 的 `LoreAtlas` 目录。默认需要宿主机 3000、18080、18081 三个端口空闲；数据库端口不对宿主机公开。

无需模型密钥即可完成首次部署和推荐验证。默认使用真实目录与规则规划器，页面会报告实际执行方式。可选模型的配置和独立调用验收另见 [model-planner.md](model-planner.md)。

## 2. 生成配置并诊断

```bash
python3 scripts/configure.py
python3 scripts/deploy.py doctor
```

首次 `configure.py` 生成只允许当前用户读取的 `.env`，数据库密码和管理凭据相互独立。重复执行时，合法的已有配置保持原样；无效配置会返回错误码和修复方向，不覆盖原凭据。

`doctor` 是只读诊断，检查配置、目录权限、端口、Docker CLI、当前 Docker context、守护进程与 Compose v2。只接受本机 Docker daemon，避免一次本机操作误指向远程机器。返回码 **0** 表示前提检查通过，**2** 表示存在阻碍；诊断不创建容器、不初始化或删除数据库。

需要可分享的诊断时运行：

```bash
python3 scripts/deploy.py doctor --json
```

可以追加 `--output` 保存到一个尚不存在的路径；报告文件权限为 0600，不覆盖已有报告。诊断只输出白名单状态与修复提示，不展示 `.env` 内容、HTTP 原始响应或 Docker 原始错误输出。不要分享 `.env`、备份文件或包含私有请求的原始服务日志。

## 3. 构建并等待服务就绪

```bash
docker compose up --build -d --wait --wait-timeout 180
python3 scripts/deploy.py status
```

镜像构建和首次依赖下载可能需要一段时间。`--wait-timeout` 约束服务等待就绪阶段，不是对完整镜像构建时间的承诺。Compose 启动按 PostgreSQL、Java API、Python Agent、Next.js 的健康依赖推进，使用 Docker 官方支持的 [健康依赖顺序](https://docs.docker.com/compose/how-tos/startup-order/) 和 [`up --wait`](https://docs.docker.com/reference/cli/docker/compose/up/)。

成功后打开 [http://localhost:3000](http://localhost:3000)。业务 API 为 [http://localhost:18080](http://localhost:18080)，Agent 为 [http://localhost:18081](http://localhost:18081)。这三个端口均仅绑定本机回环地址。

`status` 不依赖 Docker 或 `.env`，也适用于手动启动的三个服务。它检查 API 就绪、Agent 就绪、首页，以及网页到 API 和 Agent 的同源代理；服务报告的版本必须等于当前源码版本。对 API 还要求后台 worker 已启用、Agent 启动门槛已通过。维护模式会明确显示未达到完整服务条件。

首页没有独立的构建版本接口，所以 `status` 不声称证明了前端静态文件的版本；页面和两个代理路由可达，与后端版本一致，是当前实际验证范围。启动瞬间如只剩 `agentStartup=waiting`，稍后再执行一次 `status`。

```bash
python3 scripts/deploy.py status --json
```

`status` 返回 0 后，按下面的最短路径完成手动验收：

1. 打开书库，分别选择中古、AOS、30K、40K，检查数据确实来自服务。
2. 在推荐页输入“30K 荷鲁斯”，确认返回真实作品、推荐理由和可展开来源。
3. 注册一个本机测试账号，把一本书设为已读；刷新后检查进度保留。
4. 保存一条阅读计划，检查计划的下一步和中文译本缺项提示。
5. 发起一次后台推荐，查看进度、终态和结果；刷新任务页后结果仍可读取。

文件托管默认关闭。需要使用私有书库或发布授权原件时，按[文件导入说明](document-import.md)配置独立密钥并与数据库分开备份。

首次验收无须批量导入。种子只初始化空目录，不会因重启覆盖已经存在的人工修订。当前目录有 38 部作品，4 部核实中文译本，站内全文为 0；部署成功不改变内容范围。

## 4. 健康接口的具体含义

| 接口 | 成功意味着什么 | 失败或限制 |
| --- | --- | --- |
| Java `/api/v1/health/live` | Java HTTP 进程能应答，返回构建版本 | 不访问数据库，不证明依赖可用 |
| Java `/api/v1/health/ready` | 应用启动完成，数据库连接和核心表结构检查通过 | 不满足时为 503；不依赖 Agent，以避免循环等待 |
| Agent `/health` | Agent 进程能应答，显示当前运行模式 | 不检查目录依赖，也不调用模型 |
| Agent `/ready` | 在总截止和大小上限内，读到同版本 Java 就绪响应 | 目录不可用或健康探测额度忙时为 503；不执行推荐图 |

Java ready 的 `checks` 为：

```json
{
  "startup": "ready",
  "database": "up",
  "schema": "ready",
  "backgroundWorker": "enabled",
  "agentStartup": "passed"
}
```

Java 版本来自 Maven `build-info`；未带构建信息的启动显示 `unknown`，不会冒充已知发布版本。使用 `mvn verify` 或 `mvn package` 构建可生成该信息。Agent ready 的成功字段为 `checks.catalogue=up`。

每次 Java 进程启动，worker 都会先等 Agent 完成一次同版本就绪握手，再认领 queued。等待期间不生成假的开始事件、不消费排队任务；过期租约的恢复仍会运行。握手一旦成功，本次进程后续按正常超时、取消和终态语义执行，依赖故障不会无限期掩盖为“仍在排队”。

健康探测具有独立并发额度和响应大小、时间限制，不使用推荐额度，不读取私有账号数据，不调用外部模型。健康检查用于观察；Docker 不会仅因容器变成 unhealthy 就自动重启进程。运行中故障仍应先检查 `status` 和本机服务状态，再决定是否重启。

## 5. 停止、再次启动与升级

```bash
docker compose down
docker compose up -d --wait --wait-timeout 180
python3 scripts/deploy.py status
```

`down` 保留数据库卷。`down -v` 会删除持久卷，不属于正常停止流程。

更新源码时先完成备份，然后重新 `up --build -d --wait`。M6 到 M7 没有新增数据库迁移，仍使用 V1–V5；旧目录、账户、计划和执行结果保持既有结构。API 镜像使用构建阶段确定的稳定 JAR 路径，不再把旧版 JAR 文件名写死在运行镜像中。

日常进程重启可以继续认领 queued，并把过期 running 标记中断。**恢复旧备份的处理不同**：所有备份中的会话撤销，queued 和 running 都变为 interrupted，避免重放备份之后可能已执行的外部调用。完整步骤见 [backup-restore.md](backup-restore.md)。

## 6. 常见阻碍

| 现象 | 下一步 |
| --- | --- |
| Docker CLI 不存在 | 安装官方 Docker Engine/Compose 或 Docker Desktop，重新运行 `doctor` |
| daemon 不可用 | 启动 Docker，检查当前用户能否访问本机 daemon |
| 当前 context 指向远端 | 切回自己要使用的本机 context，再运行 `doctor` |
| 3000、18080 或 18081 被占用 | 停止占用端口的本人开发进程；不要直接杀未知进程 |
| `.env` 权限不私有 | 在 POSIX 环境把本人配置设为 `chmod 600 .env` 后重试 |
| 配置字段或格式不支持 | 按错误码检查 `.env.example`；已有 `.env` 不会自动重写 |
| 版本不匹配 | 检查是否从 v0.7.0 目录构建，并重新构建整个栈 |
| API ready 返回 503 | 检查数据库容器、Flyway 启动与表结构；先保留数据和备份 |
| API ready 200，但 Agent ready 503 | 检查 Agent 到 Java 的固定内部地址、版本与 API 就绪结果 |
| `backgroundWorker=disabled` | 这是维护模式；确认恢复验收完成后再恢复 `.env` 中的开关 |
| `agentStartup=waiting` 持续不变 | 检查 Agent ready；只看进程存活不足以放行任务 |
| 页面可达，但代理失败 | 确认镜像构建时的内部 API 地址正确；前端代理地址改变后需重新构建 |

## 7. 开发回归的边界

`scripts/verify-stack.py` 面向专用 `loreatlas_e2e` 测试库，会创建合成账号和任务、执行纠错验收、暂停 Agent、强制结束并重启它自己启动的 Java，还会创建新的恢复验证数据库。它要求原生 PostgreSQL 16 客户端，可通过 `LOREATLAS_PG_BIN` 指定目录。若 3000 被其他服务占用，可设置验收专用 `LOREATLAS_STACK_WEB_PORT=3300`；它会同步调整浏览器、Origin 与代理检查的目标，不修改 Docker 部署默认端口。不要把这组测试指向你的日常数据卷。

在独立检出目录运行 `(cd apps/agent && uv sync --frozen --python 3.12)`。完成构建和专用数据库配置后，`npm run test:stack` 会使用该虚拟环境校验真实响应。若 18080 已占用，需在构建阶段同时指定代理目标：

```bash
CATALOGUE_API_URL=http://127.0.0.1:28080 npm --prefix apps/web run build
LOREATLAS_STACK_API_PORT=28080 npm run test:stack
```

验收程序会核对生产构建内的代理地址，避免测试请求误发给其他服务。默认在 `.runtime/stack-reports/` 下逐次新建目录，预检失败也会记录 `passed=false`。可用 `LOREATLAS_STACK_REPORT_DIR` 指定一个尚不存在的报告目录。

完整栈检查包括真实 HTTP、浏览器、启动队列、SIGKILL 恢复、备份后的会话撤销与维护实例读回。`scripts/backup_restore_smoke.py` 还会在随机命名的专用新库中验证损坏归档、非法任务历史、现有目标保护和恢复事务回滚；输出目录包含私有归档，仅其中的脱敏 `report.json` 可用于分享。

CI 已定义裸服务、运维单元与 Docker Compose 三类门禁。只有实际运行并取得通过报告，才可声称对应环境通过；新增 YAML 本身不是远程 CI 运行证据。
