# verify 工作池（侧边栏新模块：生成池子 + 测试池子）

## Goal

在侧边栏新增功能模块「verify」，作为多人共享的工作池，包含两个池子：

- **生成池子（GEN）**：创建人填写标题、自然语言需求和绑定实例；任务创建即自动执行，由绑定实例在独立会话中调用本机 antcli 工具查询生产接口完成需求（只读、端到端验证用）。
- **测试池子（TEST）**：创建人填写标题、自然语言需求和绑定实例；任务创建即自动执行，由绑定实例在独立会话中按固定 SOP 执行端到端测试流程：本地启动 SupplierV2 服务 → 构造请求参数 → 调用本地启动的服务 → 汇报结果。

## Requirements

1. **侧边栏与路由**：新增导航项 `verify`（侧边栏「开发工具」分组）与路由 `/verify`，复用现有工作区布局与 ProductUI 风格；图标使用 `Icon` 组件。
2. **两个池子**：页面内区分「生成池子」「测试池子」；分别展示任务列表、创建表单，可切换查看；任务池数据所有人可见（共享池）。
3. **任务字段与表单**：
   - 字段：标题（可选；为空时由需求首行/前 40 字派生）、自然语言需求（必填）、绑定实例（必填，从现有启用实例中选择）。
   - 不要求填写创建人姓名；沿用现有面板无独立登录模式。
   - 创建成功后任务立即入队执行（PENDING），前端刷新列表并展示。
4. **执行模型**：
   - 生成池子与测试池子都走 `ClaudeCodeService.chatInLane` 的**独立 lane 会话**（如 `verify-task-<id>`），不复用实例主会话/飞书上下文；使用绑定实例配置的 `claudeWorkingDir`（空则回退 `shellWorkingDir`）、模型与沙箱档位。
   - **按实例串行、不同实例并行**：同一实例同时最多执行 1 个 verify 任务，其余 PENDING 排队；不同实例可并行。任务完成后销毁该任务 lane 释放资源。
   - 任务状态：`PENDING`（排队中）→ `RUNNING`（执行中）→ `DONE` / `FAILED`。
   - 绑定实例不存在/已停用：创建时拒绝并返回可读错误；执行时异常/回复以 ❌/⏰ 开头或 isError → 标 `FAILED`，仍保存回复内容。
   - 后端重启时，库中遗留的 `PENDING`/`RUNNING` 任务标记为 `FAILED` 并写明「服务重启，任务已中断，请重新创建」（不假装仍在跑）。
5. **固定 SOP 提示词**（纯函数拼装，附在用户需求前）：
   - 生成池子：
     ```
     【verify · 生成池子任务】<标题>
     使用本机 antcli 工具（路径 D:/dida/AiAssets/projects/ant-cli/bin/antcli.exe，已登录 prod，只读查询生产接口）完成下面的需求；需要机器可读输出时加 --json；若 antcli 提示未登录/授权过期，立即中断并告知用户执行登录；最后汇报执行的命令、关键参数、结果和结论。

     == 用户需求 ==
     <需求原文>
     ```
   - 测试池子：
     ```
     【verify · 测试池子任务】<标题>
     请按以下流程做端到端测试：①在本地启动 SupplierV2 服务；②构造请求参数；③调用本地启动的服务；④汇报启动的服务/地址、请求参数、响应结果和结论；测试结束后清理你启动的本地服务进程。用户需求如下：
     <需求原文>
     ```
   - 生成的提示词经 `TerminalSession.sendMessage` 发送，自动带的全局 CLI 登录卡点规则保持生效。
6. **结果展示**：
   - 列表：任务标题、状态徽标、绑定实例名、创建时间/耗时；按创建时间倒序。
   - 详情：标题、池子类型、绑定实例、状态、创建/开始/结束时间、耗时、用户需求原文、工具调用摘要（工具名/摘要/状态/耗时）、最终回复（Markdown 渲染）。
   - 轮询刷新（有 PENDING/RUNNING 任务时约 2~2.5s，否则放慢；无 WebSocket 流式、无追问）。
7. **API**（`/api/verify`，沿用 Gson/现有 controller 风格）：
   - `POST /api/verify/tasks`：body `{kind:"GEN"|"TEST", title?, requirement, instanceId}` → 创建并入队，返回任务 JSON；参数错误 400 `{error}`。
   - `GET /api/verify/tasks?kind=GEN|TEST`（kind 可选）：任务列表 JSON。
   - `GET /api/verify/tasks/{id}`：任务详情 JSON；不存在 404。
8. **开发约束**：在独立 git worktree 开发，完成后合并回主分支；**用户明确要求服务正在使用，完成后先不要重启服务**。

## Acceptance Criteria

- [x] AC1 侧边栏出现 `verify` 入口，点击进入 `/verify`，页面可切换「生成池子」「测试池子」并在两池分别创建任务。
- [x] AC2 创建校验：需求必填、绑定实例必选；GEN/TEST 类型映射正确；标题为空时自动派生；创建后任务状态 PENDING 并立即入队。
- [x] AC3 提示词：GEN 含 antcli 路径/只读/prod/`--json`/登录中断提示与需求原文；TEST 含四步 SOP（启动 SupplierV2 → 构造请求 → 调用本地服务 → 汇报含服务地址/请求/响应/结论 + 清理本地服务）与需求原文。
- [x] AC4 独立 lane 执行：绑定实例使用自己的目录/模型运行；同实例任务串行依次执行，不同实例任务并行；任务完成后 lane 被销毁。
- [x] AC5 状态与结果：正常回复→DONE 并保存最终回复+工具摘要+耗时；失败/异常→FAILED 且保存可读原因；后端重启遗留的 PENDING/RUNNING 任务转 FAILED 并写明中断原因。
- [x] AC6 页面列表/详情轮询展示状态、需求、工具摘要、Markdown 最终回复；接口均成功/失败时提示明确。
- [x] AC7 后端单测 + 前端 Playwright 用例通过；`npm run build` 通过并同步 `src/main/resources/static` 构建产物；既有相关回归不失败。
- [x] AC8 代码提交并合并回主分支（worktree 清理）；按要求不重启后端，只汇报待重启。

## Technical Approach

- 后端新增：
  - `model/entity/VerifyTask.java`（表 `verify_task`；@Lob 大字段显式 `length = 2147483647`；新列用包装类型/默认值；时间字段 createdAt/startedAt/finishedAt；状态 PENDING/RUNNING/DONE/FAILED；kind GEN/TEST；title/requirement/instanceId/result/toolsJson/elapsedMs）。
  - `repository/VerifyTaskRepository.java`（JpaRepository；`findAllByOrderByIdDesc`、`findByKindOrderByIdDesc`、`findByStatusIn`）。
  - `service/VerifyPromptBuilder.java`（纯函数 SOP 常量与 `build(kind,title,requirement)`）。
  - `service/VerifyTaskService.java`（创建校验+持久化+每实例队列；虚拟线程 worker 按实例串行；`chatInLane("verify-task-"+id, ...)`；TurnListener 收集 TurnResult 工具步骤/耗时；finally 销毁 lane；`@PostConstruct` 处理重启遗留任务）。
  - `controller/VerifyController.java`（`/api/verify/tasks` 列表/创建/详情；Gson 解析原始 String body，风格对齐 E2EController/AdHocController）。
- 前端新增：
  - `frontend/src/pages/Verify.jsx`（两池切换、创建表单、列表、详情、轮询、Markdown 渲染）；沿用 ProductUI 样式与 `Icon`/`Toast`；`App.jsx` 加路由与侧边栏导航项 `verify`（可加 `verify` 图标 path）。
  - `frontend/tests/verify-pools.spec.js`（mock 全部 API，不调真实模型/Feishu/antcli；覆盖 AC1/AC2/AC3 页面行为/AC6 轮询与详情，以及创建错误提示）。
- 验证：后端 `mvn test` 定向测试 + 相关回归；前端 `npm run build`、Playwright 新用例 + adhoc 回归；trellis-check 复核。
- 交付：仅提交/合并/清理 worktree，不重启后端。

## Decision (ADR-lite)

**Context**：需要多人共享的验证工作池，两种任务分别依赖本机只读生产查询 CLI 和本机 SupplierV2 本地服务；实例主会话正被飞书/临时需求使用。
**Decision**：复用现有实例终端能力，通过独立 lane 会话运行；任务持久化到新表 `verify_task`，按实例串行队列调度；固定 SOP 由后端拼装在自然语言需求前；页面用轮询而非流式/WebSocket。
**Consequences**：上下文隔离、不污染主会话；轮询足够满足查看进度且实现简单；无追问/取消/流式为已知取舍。

## Out of Scope

- 任务追问/多轮对话、取消/删除任务、流式进度卡片、WebSocket 推送。
- 创建人登录/权限体系、任务私有可见性。
- 真实调用生产接口或启动 SupplierV2 的自动化测试（测试全部 mock；真实验证留给用户手动在页面发起）。
- 本次不重启后端服务（用户要求）。

## Technical Notes

- 数据库：MySQL 8.4 本地运行；Hibernate ddl-auto:update 建表；`@Lob` 大字段必须 `@Column(length = 2147483647)`；新列避免 primitive。
- 现有参考：`AdHocService.ask`（实例调用/进度监听/错误判定）、`ClaudeCodeService.chatInLane/destroyLane`、`E2EController`（Gson 原始 body）、`frontend/src/App.jsx`（GROUPS/Routes）、`frontend/tests/adhoc-chat-select.spec.js`（Playwright mock 约定）。
- `antcli.exe` 当前已登录 prod（`auth status` 身份 uuid，expires 2026-12-29）；只读 CLI。
- worktree：`Z:\YIXI\work\feishu-claude-V2-verify-pool`（分支 `verify-pool`，基于 master），完成后合并 master 并移除 worktree。

## 交付记录（2026-12-23）
- 后端：新增 `VerifyTask`（`verify_task` 表）、`VerifyTaskRepository`、`VerifyPromptBuilder`（GEN/TEST SOP）、`VerifyTaskService`（创建校验 + 每实例 FIFO 串行队列 + 独立 lane `verify-task-<id>` + TurnResult 工具摘要/耗时 + 终态按 id 重载只写终态列 + 启动恢复 PENDING/RUNNING→FAILED）、`VerifyController`（`POST/GET /api/verify/tasks`、`GET /api/verify/tasks/{id}`）。
- 前端：新增 `Verify.jsx`/`Verify.css`（两池 tab、创建表单、列表/详情、轮询、工具摘要、Markdown 回复、移动端适配）、`App.jsx` 路由与侧边栏 `verify`、`Icon.jsx` 新增 verify 图标；新增 `frontend/tests/verify-pools.spec.js`（6 条 Playwright 用例）。
- 检查阶段修复：终态写库改为按 id 重载只更新终态字段（避免分钟级对话后 stale snapshot 覆盖）；前置阶段异常也统一落 FAILED 并清理 lane；标题 >500 字前后端拦截。
- 验证：后端 `VerifyPromptBuilderTest` 5 + `VerifyTaskServiceTest` 10 + `TerminalStartupRecoveryTest` 16 + `AdHocServiceTest` 47 全绿；前端 `npm run build` 通过并同步 `src/main/resources/static`（`index-B-6_lVlQ.js`、`index-fvfxyfym.css`），Playwright `verify-pools.spec.js` 6 + `adhoc-chat-select.spec.js` 4 = 10 passed。
- 交付：worktree `verify-pool` 提交后合并回 master；**按用户最新要求未重启运行中的后端服务**（重启后自动建表并加载新页面/接口）。