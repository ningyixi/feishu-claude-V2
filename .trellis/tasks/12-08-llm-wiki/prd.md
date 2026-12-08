# 实例编辑新增「绑定 LLM Wiki」多选，绑定的知识注入实例对话指针

## Goal
实例管理编辑卡片可多选绑定知识库（下拉多选，数据源=知识库列表）。效果：与该实例
对话（飞书私聊等走 FeishuBotService 的路径）时，绑定知识库的**指针块**（标题/kbCode/
版本/磁盘目录/读法）随现有 composePointers 基建注入，agent 真要用知识时按路径 Read。

## Requirements
- R1 BotInstance 新增 wiki_codes 列（csv of kbCode，length 2000，ddl-auto 自动加）。
- R2 BotInstanceDTO + wikiCodes；applyDto 清洗（trim/去重/剔空）+ **存在性校验**：
  未知 kbCode 拒绝 400（防脏绑定；目录被删的 DISK_ONLY 仍算已知=在 catalog 中）。
- R3 FeishuBotService.buildSupplierPointers 追加绑定 wiki 指针（ObjectProvider 延迟取，
  任何异常静默降级不影响对话主链路——既有纪律）；与 job 已有指针按 kbCode **去重**，
  总预算沿用 POINTER_BUDGET_CHARS。
- R4 指针文案（纯函数在 KbCatalogService.bindingPointer(kbCode)）：
  📚 知识库《title》kbCode=… 版本 #N（status）目录 <path> —— 先 Read wiki/index.md 再按需读页。
- R5 Instances.jsx 编辑态：绑定 LLM Wiki 下拉多选（checkbox 面板，来源 /api/kb-catalogs）；
  卡片显示 📚N 徽标悬浮看清单。
- R6 测试：控制器校验/清洗单测、bindingPointer 与去重纯函数单测、Playwright 编辑多选+PUT body。

## Acceptance Criteria
- [x] AC1 绑定/改绑/清空 round-trip；未知 code 400
- [x] AC2 指针注入去重正确（单测）；异常降级不炸对话
- [x] AC3 现网：绑 Mews 的实例问"这家的接口"能引用 wiki 内容（人工验收）
- [x] AC4 部署
## Out of Scope
- 全文内联（只给指针，纪律同 feishuPointer）；终端页注入；绑定权限模型。

## 交付记录 2026-12-08

- 提交：任务1=c8d56e2前置feat(知识库列表)〔见 git log 2205811 链〕，任务2=同链 feat(实例管理)
- 现网：21 条档案自动在场（含 DISK_ONLY 磁盘兜底 4 条：2226/RAW-TEST/SMOKE-TEST/DIRS 之一为 READY）；
  Mews 详情 dir+102 页；未知 code 绑定 400 带指引；合法绑定 PUT round-trip 200；测试绑定已解清；
  17 实例 WS 全重连（PID 49196）
- 基线：后端 518 中 3 败为 GitPr/WorkspaceGit 的 Windows 环境既有问题（干净 HEAD 对照证实）
