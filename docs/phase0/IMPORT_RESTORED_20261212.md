# Work 交接：完整源码已恢复

核对日期：2026-12-12（北京时间）。本文件更新当前状态；同目录的 `RECOVERY_STATUS.md` 与 `import-recovery.json` 保留 2026-12-11 的中断现场，不应当作当前缺失文件清单。

## 当前交接基础

- 仓库：<https://github.com/volcano-code/LoreAtlas>
- 交接分支：`handoff/work-20261212`，从恢复提交 `19edc5506fb397c79be975cffb26c40d616a7997` 继续。
- 已从完整 v0.7.0 归档补回缺失的 187 个原始文件，原始 359 个路径全部存在。
- 归档 SHA-256：`46543d1194110813478c51f16e2d6d04702365f2c0743f3f444495704f19886a`；358 个清单条目的长度和哈希全部核对。
- 恢复分支原有 184 个文件在补回过程中逐字节保留；图谱实现和 CI 报告隔离修复仍在。
- 补回后原始文件中 353 个与发布归档一致，6 个保留此前改动（CI、README、前端样式/导航/详情/API）；这些差异属于开发改动，不是归档损坏。
- 现有项目版本号仍为 v0.7.0；这是完整源码的待集成交接，不是 v0.8 发布或上线完成。

## 本日验证

`reports/handoff-20261212-verification.json` 记录本日执行的 114 项通过：数据 10、运维工具 43、前端 61（包括 8 项图谱测试）。没有把历史 M7 的 289 项 Agent / 168 项 Java / 35 项浏览器结果当成本日结果。

## Work 第一轮任务

1. 读取根目录 AGENTS.md、docs/contract.md、docs/graph-contract.md 和本文件。
2. 补全 scripts/export-openapi.py 的 Graph schema、GET /api/v1/graph 参数和错误响应，导出 docs/openapi/catalogue.json；主合同文档加入图谱入口。
3. 当前 Java Controller 静态盘点为 44 项，OpenAPI 为 43 项，缺少 Graph 接口。此项尚未修复，也没有宣称合同检查通过。
4. 按锁文件安装依赖，执行新增 13 项后端集成测试、前端类型检查/生产构建、3 项图谱浏览器测试；失败时保留具体日志再修复。
5. 完整栈回归应使用专用测试数据库和独立 checkout/worktree。现有 scripts/verify-stack.py 会重写部分 M7 路径，不能把新的运行结果混进历史归档。
6. 检查该交接提交对应的 GitHub Actions 实际结果；修复后通过正常提交重新运行，完整验收后再合入 main。

## 获取代码

首次进入已有项目目录父级，在没有同名目录时：

```bash
git clone --branch handoff/work-20261212 https://github.com/volcano-code/LoreAtlas.git
cd LoreAtlas
git status --short
git rev-parse HEAD
```

已有 checkout 时先查看未提交改动，再 fetch 并切换到交接分支。不要直接覆盖已有 .env、数据库、私有书籍或用户改动；不要 force push。

本分支仍缺完整集成验收。全文阅读、小说翻译、多轮记忆、事件关系和语义向量检索仍是后续工作。
