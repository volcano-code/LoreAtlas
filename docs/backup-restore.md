# PostgreSQL 备份与恢复演练

M7 提供 `scripts/database_backup.py`，把单个 LoreAtlas 数据库备份为 PostgreSQL custom archive，并只向**明确命名的新数据库**恢复。脚本不会启动应用、覆盖已有数据库、自动删库或删除 Docker 卷。

恢复成功后，备份中的登录会话和文档授权全部失效，待传文件及其分片会被清除。原件、标题和结构清单的密文仍在已完成记录中。解密依赖另行保管的 `LOREATLAS_DOCUMENT_KEY`，请勿将其与数据库归档放在一起。`queued` / `running` 推荐任务变成 `interrupted`，追加一条带 `RUN_INTERRUPTED` 的终态事件，全部 worker claim 释放。已结束的任务结果、账户、书架、保存的阅读计划、书目来源权限及文档修订记录保留。恢复验收后用户需要重新登录。重新登录不会恢复文档授权。

## 1. 支持范围与前提

- Python 3.11+，Linux、macOS 或 WSL 的 POSIX 文件系统。Windows 用户在 WSL 内运行，并将备份保存在支持 Unix 私有权限的文件系统中；原生 Windows 和不能可靠保持权限的共享盘不在当前支持范围。
- PostgreSQL **16** 客户端与服务器；源库已完成此源码版本的全部 Flyway 迁移。脚本要求迁移版本、脚本名和当前 checkout 一致，并在恢复后重新比较归档中的迁移记录。
- `--transport compose` 使用本项目已运行的 `db` 容器中的 `psql`、`pg_dump` 和 `pg_restore`，宿主无需安装 PostgreSQL 客户端。Compose 项目、文件与服务固定为仓库 `compose.yml` / `db`；数据库角色固定为 `loreatlas`。先按 [本地部署指南](local-deployment.md) 建好自己的开发实例。
- `--transport native` 使用 `PATH` 中的工具，或通过 `--pg-bin /path/to/postgresql/16/bin` 指定目录。连接来自标准 `PGHOST`、`PGPORT`、`PGUSER` 和密码文件配置。数据库名始终由 `--database` 明确给出，不接受 URI、口令或 SQL 片段。
- 恢复角色需要连接维护库 `postgres`、创建数据库，并在新库内创建应用对象的权限。恢复使用创建者作为对象所有者，不还原原集群的角色、owner 和 ACL；面向本项目的单应用角色部署。
- 只恢复自己信任的备份。custom archive 不是安全沙箱，恢复归档可能执行其中的数据库对象定义；SHA-256 能发现字节变化，不能证明备份来自可信来源。

CLI 参数如下，参数可以放在对应子命令的任意位置：

| 子命令 | 必填参数 | 可选参数 | 成功报告 |
| --- | --- | --- | --- |
| `backup` | `--database NAME --output NEW_DIRECTORY` | `--transport native\|compose`、`--pg-bin DIRECTORY`、`--timeout-seconds 300` | `status=backed_up` |
| `verify` | `--backup DIRECTORY` | 无需 PostgreSQL / Docker | `status=verified`，含 `compatibleWithCheckout` |
| `restore-to-new` | `--backup DIRECTORY --database NEW_NAME` | 与 `backup` 相同 | `status=restored`，含恢复计数 |

数据库名限小写字母开头，随后为小写字母、数字、下划线，总长最多 63 字符。已有目标一律拒绝；`postgres`、`template0`、`template1`、`loreatlas_test`、`loreatlas_e2e` 也不能作为恢复目标。单条数据库命令的期限为 1–3600 秒，默认 300 秒；这不是整个流程的总期限。大库需要根据自己的大小和磁盘容量设定期限。

## 2. 创建备份

以下示例从仓库根目录执行。备份目录放在源码目录之外，先创建私有父目录；每次备份使用新的子目录。

```bash
mkdir -m 700 ../loreatlas-backups
python3 scripts/database_backup.py backup \
  --transport compose \
  --database loreatlas \
  --output ../loreatlas-backups/before-recovery-20261026
```

示例源库名是首次部署的 `loreatlas`。如果之前已切换过恢复库，使用私有配置中当前的 `LOREATLAS_DATABASE_NAME`；脚本不会猜测源库，也不会读取配置并悄悄选库。

`pg_dump` 在源库仍然接受读写时提供一致的数据快照，因此普通备份不要求停止应用。manifest 中的迁移记录是 dump 前的独立查询，**不与 dump 共享事务快照**。迁移期间应暂停发布操作；若恢复后归档中的迁移记录与该观测不一致，脚本会失败并保留新库供检查，不能把这次恢复当作完成。

原生 PostgreSQL 的等价示例只展示非秘密连接参数：

```bash
export PGHOST=127.0.0.1
export PGPORT=5432
export PGUSER=loreatlas
export PGPASSFILE=/absolute/private/path/loreatlas.pgpass

python3 scripts/database_backup.py backup \
  --transport native \
  --database loreatlas \
  --output ../loreatlas-backups/before-recovery-native
```

密码文件由本机用户私密配置，权限为 `0600`，不要把口令写到命令行或提交进源码。若调用环境已有 `PGPASSWORD`，脚本会把它转换到临时 `0600` 的 `PGPASSFILE`，从 PostgreSQL 子进程环境删除 `PGPASSWORD`，结束时移除临时文件。调用者本身的环境仍由调用者负责；优先直接使用私有密码文件。Compose 路径复用既有容器连接设置，不把口令拼入 `docker exec` 参数。

成功生成：

| 文件 | 权限 | 内容 |
| --- | --- | --- |
| 备份目录 | `0700` | 当前用户私有的目录 |
| `database.dump` | `0600` | custom archive，含账户密码散列、会话及用户私有业务数据 |
| `manifest.json` | `0600` | 归档大小、SHA-256、生成时间、源码版本与迁移元信息，不含用户行或连接凭据 |

备份不是可公开交付的源码包。不要把 dump、整个演练目录、密码文件或私有配置上传到 Git、CI artifacts、网盘分享或问题附件。`0700` / `0600` 只提供本机文件权限隔离，没有给 dump 加密；如需另存介质，由操作者选择自己管理密钥的加密存储。此版本没有自动保留策略，也不会自动删除旧备份。

## 3. 离线校验

```bash
python3 scripts/database_backup.py verify \
  --backup ../loreatlas-backups/before-recovery-20261026
```

校验不连接数据库，检查私有权限、文件类型、custom 格式头、文件大小和 SHA-256，并比较当前源码中的迁移文件。它不执行归档内容，也不把“哈希一致”当作“已成功恢复”。

`compatibleWithCheckout=false` 表示字节校验可以完成，但当前迁移文件不匹配；`restore-to-new` 将在创建数据库之前拒绝恢复。回到备份对应的源码版本后再演练，不要修改 manifest 来绕过版本检查。

## 4. 恢复到新库，再以维护模式验收

恢复时让应用处于停止状态，保留数据库服务。以下动作针对自己管理的本地实例；它们不删除数据库卷。

```bash
docker compose stop web agent api

python3 scripts/database_backup.py restore-to-new \
  --transport compose \
  --backup ../loreatlas-backups/before-recovery-20261026 \
  --database loreatlas_restore_20261026
```

只有报告 `status=restored` 且退出码为 `0`，才能进入下一步。成功报告包含 `sessionsRevoked`、`documentGrantsRevoked`、`activeRunsInterrupted`、`claimsCleared`，以及 `applicationStarted=false`、`oldSessionsRetained=false`、`automaticReplayEnabled=false`。这些字段描述脚本完成的数据库操作，不表示应用层验收已经通过。

恢复流程依次完成：

1. 离线校验备份和当前迁移文件，确认目标不存在，再用 `template0` 创建新库。
2. 撤销该数据库授予 `PUBLIC` 的 `CONNECT`，然后用 `pg_restore --single-transaction --exit-on-error --no-owner --no-privileges` 恢复；不使用 `--clean` / `--create`。
3. 核对归档中的迁移记录和必需表。源库备份和新库恢复都要求 V6 的 `document_revisions`、`document_grants` 和 `document_grant_uses` 三张表齐全，另要求 V7 的 `document_uploads`、`document_upload_parts` 和 V8 的 `reading_states`、`reading_mutations`。V9 还要求 `document_purges`，V10 要求 `glossary_versions`，恢复包含已发布术语快照和账户选择。V11 至 V15 还要求账本、报价、任务、分段、事件、尝试、缓存、对齐、修订、审查记录与私人词表导入表。演练对比加密状态、写入回执与已完成的清理回执，恢复后旧授权隔离同样阻断读取及重放。
4. 在同一清理事务内锁定上传、分片、授权、会话、运行和事件表，删除未完成的上传并级联清理分片，撤销全部未撤销的文档授权，并检查没有漏项。校验活动任务事件序列，删除全部旧会话，中断活动任务并追加唯一终态事件，释放所有 worker claim。
5. 清除未消费报价和翻译租约。将排队中、执行中的翻译标为中断。无法确定是否已发送的批次转入待核对，已取消的任务保持取消。保留历史、缓存和用量账本，不自动重发。
6. 返回聚合结果。脚本不启动 API / Agent / Web，不调用模型，不改部署配置。

`PUBLIC CONNECT` 撤销不等于隔离所有角色：创建库的 owner 和超级用户仍可能连接。应用必须保持停止，且不要提前把应用或其他 worker 指向新库。归档恢复事务与业务清理事务是两个事务；清理失败时新库会保留归档状态，此时不能启动应用。

私密编辑 `.env`，将以下两个非秘密配置改成实际恢复目标和维护模式；不要重建或覆盖整份配置，也不要输出其中其他值：

```dotenv
LOREATLAS_DATABASE_NAME=loreatlas_restore_20261026
LOREATLAS_RUN_WORKER_ENABLED=false
```

重新创建 API 并启动读取所需服务：

```bash
docker compose up -d --wait api agent web
python3 scripts/deploy.py status
```

确认就绪报告显示后台 worker 为 `disabled`。验收至少覆盖旧 cookie 访问私有接口失效、新登录成功、登录后仍无恢复前的文档访问权限、书架和保存计划可读取、已完成推荐结果和事件保持、恢复的活动任务显示中断。维护开关只停止后台推荐执行，不会把所有写接口变成只读；验收期间不要开放给其他用户写入。

确认恢复数据后，私密把 `LOREATLAS_RUN_WORKER_ENABLED` 改回 `true`，再执行 `docker compose up -d --no-deps --force-recreate api` 并检查 `python3 scripts/deploy.py status`。恢复的任务仍为终态，用户需要显式创建新的任务才会重新执行。

原始库始终保留。是否切回原库需要人工比较两边已经发生的新写入，并在维护窗口明确切换配置；脚本不会自动回退、合并两边数据或删除任一库。

## 5. 为什么恢复不同于进程重启

M6 普通重启可继续处理同一数据库中尚未认领的 `queued` 任务。旧备份中的 `queued` 任务可能已在备份之后于源库执行成功，旧会话也可能在备份之后被注销。直接沿用重启语义，会产生重复调用或让已注销 cookie 再次有效。

因此，恢复把备份中的 `queued` / `running` 统一改为 `interrupted`，保留原请求与事件前缀，追加一次 `terminal`，其中错误码为 `RUN_INTERRUPTED`，说明包含 `Restored from backup`。已有 `succeeded`、`failed`、`cancelled`、`interrupted` 的结果和事件不改写；即使终态任务还残留 lease，也会清除 claim。文档授权撤销、会话撤销、活动任务中断和 claim 清理在同一事务提交。

**文档授权需要重新核验。** 备份之后，原库可能已经撤销某项授权。恢复工具只处理新库，对所有 `revoked_at IS NULL` 的授权填写恢复事务时间，包括所有者、指定账户、公开授权以及已过期或尚未生效的记录。`documentGrantsRevoked` 统计本次新填时间的行数，可以为 0。备份里已有的撤销时间、证据引用、用途和修订不变。恢复工具不会从旧快照推断备份后的真实撤销时间。需要再次开放时，按当前依据核实修订、主体、用途、目的地和有效期，单独签发新授权。不要清空旧行的撤销时间。

这避免恢复脚本重新排队历史工作，并不承诺外部模型调用的 exactly-once：备份之前或之后已在外部供应商发生的调用不能通过数据库回滚撤销。该工具没有任何供应商调用路径。

## 6. 失败如何处理

正常命令向 stdout 输出一条 JSON，`schemaVersion=1`。成功退出 `0`，失败退出 `2`，用户中断退出 `130`；`--help` 只显示帮助。数据库命令失败时可查看 `stage`、`tool` 和子进程返回的 `exitCode`。报告不输出原始 SQL、私有响应、命令环境、密码或 PostgreSQL stderr。PostgreSQL 返回非零、达到期限或产生诊断输出时，都不会被报告为成功。

若 `stage=check_tools`，程序还在检查客户端版本。可在同一隔离项目中运行 `docker compose exec -T db pg_dump --version` 和 `docker compose exec -T db pg_restore --version`。PostgreSQL 16 的这两个工具要求 `--version` 位于首个参数位置，探测版本时无需数据库角色。实际连接仍指定 `--username=loreatlas`。

| 典型错误 | 行为及处理 |
| --- | --- |
| `OUTPUT_EXISTS_OR_UNAVAILABLE` | 旧备份目录保留；换一个新子目录，确认父目录可写。 |
| `UNSAFE_BACKUP_PERMISSIONS` | 拒绝访问；在可信 POSIX 文件系统中恢复当前用户所有权及 `0700` / `0600` 后再校验。符号链接不接受。 |
| `ARCHIVE_MISMATCH` / `INVALID_DUMP_FORMAT` | 拒绝恢复；使用另一个已知完整备份，不能手改 manifest 当作修复。 |
| `INCOMPATIBLE_CHECKOUT` / `UNSUPPORTED_SCHEMA` | 找到备份对应的源码和受支持迁移；不要自动升级归档。 |
| `INVALID_RECOVERY_REPORT` | 恢复计数缺失或异常。保持应用停止，检查新库中的授权、会话和任务状态。 |
| `TARGET_ALREADY_EXISTS` | 已有目标没有被改动。使用另外一个明确的新库名；不要为重试而直接删掉未知库。 |
| `PG_COMMAND_FAILED` / `PG_COMMAND_TIMEOUT` / `PG_DIAGNOSTIC_OUTPUT` | 检查本机连接、角色权限、PG16 工具、磁盘和容器状态。不要把原始数据库错误全文上传到公共日志。 |
| 恢复失败且 `targetRetained=true` | 新库保留供检查，不能启动应用；下次重试使用另一个新库名。没有自动 DROP。 |
| 建库期间失败且 `creationOutcome=unknown` | 建库请求可能已提交；人工核对指定库是否存在，不能假定“没建库”。 |

Compose transport 的超时只证明本机 Docker CLI 等待结束，不能据此断定容器内 PostgreSQL 工具已经停止或事务已经回滚。发生超时后继续保持应用停止，检查目标库、容器内命令和数据库活动会话，再决定后续处理；当前无 Docker 的开发环境未实测这个边界。

失败备份可能留下私有的 `database.dump.partial`，不会生成可验证的成功 manifest。中断或恢复失败也不会自动清理；由操作者确认产物、目标和数据归属后另行处理。脚本不自动安装工具、提权、修复源库、轮换配置或销毁卷。

## 7. 可重复的验收与当前证据

先跑不访问数据库的单元测试：

```bash
python3 -m unittest discover -s scripts -p test_database_backup.py -v
```

真实演练只应指向一次性的测试集群。脚本内部生成随机 `loreatlas_drill_*` 名字，只创建新库，不读写已有业务库，不清理共享测试库；它会保留 4 个新库和私有产物供检查。

```bash
# 已配置测试集群 PGHOST / PGPORT / PGUSER / PGPASSFILE
python3 scripts/backup_restore_smoke.py \
  --transport native \
  --output /tmp/loreatlas-backup-drill-unique

# 专用 Compose 测试项目的等价路径，不安装宿主 PostgreSQL 客户端
python3 scripts/backup_restore_smoke.py \
  --transport compose \
  --output /tmp/loreatlas-backup-drill-compose-unique
```

演练直接应用真实迁移 SQL，使用明确标记的合成 Flyway history 和合成账户／任务，目录来源与作品取自已有种子；它不替代应用实际启动时的 Flyway 验证。文档授权只关联单独创建的合成作品、版本和修订。演练在备份后模拟源库注销、任务完成和撤销公开授权。恢复到新库后，检查公开授权和另一条指定账户授权都已撤销，`documentGrantsRevoked=2`，原已撤销的所有者授权时间不变，同时比较保留表和运行事件前缀。故障分支实际运行 `pg_restore`，验证损坏归档被拒绝、已有目标未改、新失败目标保留，以及非法活动事件导致整个恢复清理事务回滚。

演练创建并验证新的私有目录后，成功、失败和用户中断均会尝试写入本次 `report.json`，不会写入已有目录。成功报告记录检查名称、数量、归档哈希和测试范围。失败报告保留错误码及可用的阶段、工具和退出码，不含测试库名。若文件写入失败，查看 stdout 的脱敏 JSON。**演练目录只允许上传 `report.json`，不能上传整个目录。** `inspection.json` 中的随机库名仅供本机检查。`modelCallsMadeByTool=0` 表示这些脚本没有模型调用路径；是否存在应用级重复执行，需要另外的 worker / HTTP 验收。

此前 PostgreSQL 16.15 原生客户端的 13 项演练记录不含 V6 授权隔离。新增检查后，分别核对本轮 native 与 Compose 的 `report.json`，确认 `all_restored_document_grants_revoked_without_rewriting_history` 和 `pending_uploads_purged_and_published_bytes_preserved` 通过。报告中的 `pendingUploadsRemoved` 统计恢复时清除的待传文件数。应用层验收由 `scripts/verify-stack.py` 的恢复检查单独记录。

## 8. 明确未覆盖的运维能力

当前是人工按需的单库逻辑备份和恢复演练，没有 WAL 归档、PITR、跨机高可用、自动排程、自动异地复制、备份加密密钥管理或已测量的 RPO / RTO。数据库角色、`.env`、模型供应商设置和应用构建产物不属于 `pg_dump` 单库备份。源文件中保留的书目来源与全文权限不会因为备份或恢复变成允许全文提供。

实现依据：[PostgreSQL 16 pg_dump](https://www.postgresql.org/docs/16/app-pgdump.html)、[pg_restore](https://www.postgresql.org/docs/16/app-pgrestore.html)、[libpq 环境变量](https://www.postgresql.org/docs/16/libpq-envars.html)、[密码文件](https://www.postgresql.org/docs/16/libpq-pgpass.html)。
