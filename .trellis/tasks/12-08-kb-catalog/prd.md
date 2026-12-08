# 知识库列表页：卡片视图 + 详情 + 既有 Wiki 自动建档

## Goal
侧边栏新增「知识库列表」：卡片展示所有供应商 LLM Wiki（本项目生成，本质是磁盘目录），
点卡片看详情（含磁盘目录路径等全部信息）。"初始化建档"用**实时派生**实现：目录=
supplier_wiki_revision 每个 kbCode 的最新版本 + supplier-kb 磁盘目录扫描兜底——
既有 Wiki 打开页面即全部出现（天然一次性初始化完成），且永不与重编译脱同步。

## Requirements
- R1 KbCatalogService.list()：按 kbCode 分组取最新 revision 聚合（title/kind/status/版本#/页数/
  源数/字符量/目录/更新时间/磁盘在否）；kind=adhoc-\d+→ADHOC、命中 SupplierJob.supplierCode→SUPPLIER、
  其余→OTHER；title 解析 job.supplierName → adhoc task.name → kbCode 兜底。
- R2 磁盘兜底：supplier-kb 下未被任何 revision kbCode 覆盖的目录也成卡片（status=DISK_ONLY，
  只读展示目录）——真正的"一次性初始化"补漏（DB 重建/丢失场景）。
- R3 detail(kbCode)：全部档案字段 + manifest 页清单(id/title/kind/summary) + warnings + 入口 +
  绑定实例列表（来自 BotInstance.wikiCodes 反查，任务2字段）。
- R4 KbCatalogController：GET /api/kb-catalogs、GET /api/kb-catalogs/{kbCode}、
  POST /api/kb-catalogs/refresh（=重扫，与惰性 list 同函数，给用户手动兜底）。
- R5 前端 KbCatalogs.jsx + App.jsx 导航"📚 知识库列表"：卡片网格 + 点击详情弹窗
  （目录路径可复制）+ 空态。Icon 新增 library。
- R6 派生纯函数单测 + Playwright 卡片/详情用例。

## Acceptance Criteria
- [x] AC1 派生函数：多版本取最新/分组/兜底/去重正确（单测）
- [x] AC2 现网：打开页面即见既有全部 Wiki（Mews、adhoc-*、各供应商）卡片；点开见目录
- [x] AC3 磁盘独有目录以 DISK_ONLY 出现；DB 独有正常显示
- [x] AC4 提交隔离、部署

## Out of Scope
- 页面编辑/删除 Wiki、打开磁盘浏览器、跨机目录。

## 交付记录 2026-12-08

- 提交：任务1=c8d56e2前置feat(知识库列表)〔见 git log 2205811 链〕，任务2=同链 feat(实例管理)
- 现网：21 条档案自动在场（含 DISK_ONLY 磁盘兜底 4 条：2226/RAW-TEST/SMOKE-TEST/DIRS 之一为 READY）；
  Mews 详情 dir+102 页；未知 code 绑定 400 带指引；合法绑定 PUT round-trip 200；测试绑定已解清；
  17 实例 WS 全重连（PID 49196）
- 基线：后端 518 中 3 败为 GitPr/WorkspaceGit 的 Windows 环境既有问题（干净 HEAD 对照证实）
