# 临时需求归档与读取存档

## 目标

在「临时需求」模块补齐「做完归档 → 新建需求强制新会话 → 之后读取存档恢复旧会话」的闭环：

1. 任务详情最下面新增「归档」按钮：归档时记录临时需求 id、名称、绑定实例、归档时实例名称/工作目录以及该任务使用的 Claude Code session id 等快照字段；归档后任务从主列表移除，进入存档列表。
2. 新建临时需求时，选中实例后若该实例仍有未归档的临时需求，弹出提示窗列出这些需求并建议先归档；用户可点 × 关闭弹窗后继续创建，不强制阻塞。
3. 用户用某实例创建新临时需求时，后端必须强制该实例开启**全新的 session**（销毁当前主会话并清空持久化 session id），不沿用旧任务/旧会话上下文。
4. 新增「读取存档」：列出已归档记录，可选择目标实例读取存档并恢复该 session 继续任务；若磁盘中已找不到对应 session 文件，返回明确的中文提示（读取不了），不得静默起一个全新会话冒充恢复成功。

## 背景与现状

- `AdHocTask` 任务对话经 `ClaudeCodeService.chat` 打到绑定实例主会话；同一实例多任务此前共享同一 session。
- `ClaudeCodeService` 维护 `instanceId -> TerminalSession`；`newSession(instanceId, dir, model)` 会销毁旧终端、清空 `BotInstance.lastClaudeSessionId/Dir` 并创建新终端。
- `TerminalSession` 会在 `system/init` 事件捕获 `session_id`；`--resume <id>` 失败目前会静默回退全新会话，读取存档场景必须改成「严格恢复失败即报错」。
- Claude Code 会话文件位于 `CLAUDE_CONFIG_DIR`（若设置）或 `~/.claude` 下的 `projects/<encoded-working-dir>/<session-id>.jsonl`；目录名编码为非字母数字字符替换为 `-`（如 `D:\dida\SupplierV2` → `D--dida-SupplierV2`）。

## 数据模型（`ad_hoc_task` 新增可空列，遵守包装类型规范）

- `session_id` (`String`, 64)：任务最近一次已知的 Claude session id。任务每轮对话结束/恢复后回写；归档时作为存档 session id。
- `archived` (`Boolean`)：是否已归档；getter `isArchived()` 归一 `Boolean.TRUE.equals`（存量 NULL = 未归档）。
- `archived_at` (`LocalDateTime`)：归档时间。
- `archived_instance_id` (`Long`)：归档时使用的实例 id 快照。
- `archived_instance_name` (`String`, 255)：归档时实例名称快照。
- `archived_session_dir` (`String`, 512)：归档时实例工作目录快照（用于展示/排障，磁盘恢复校验以所选实例当前目录为准）。

`bot_instance` 新增可空列：

- `active_adhoc_task_id` (`Long`)：当前该实例主会话归属的临时需求 id。创建新任务 / 读取存档成功时更新；用于阻止同实例其它未归档任务误用新会话（避免跨需求串上下文）。

所有新增非空语义字段使用包装类型并在 getter 归一，兼容 `ddl-auto=update` 存量行。

## 后端行为

### 创建（`POST /api/ad-hoc-tasks`）

- 校验成功后保存任务（`status=DRAFT`），随后调用 `claudeCodeService.newSession(instanceId, dir, model)`，并将 `BotInstance.activeAdHocTaskId` 设为新任务 id。
- 即使旧终端当前存活，也销毁并清空持久化 session id，确保新任务首次对话一定是新 session。
- 已存在未归档任务不会被自动归档或删除（仅前端提示建议归档）。

### 对话（`POST /api/ad-hoc-tasks/{id}/chat`）

- 已归档任务拒绝对话：`该临时需求已归档，请先读取存档后再继续`。
- 若实例的 `activeAdHocTaskId` 非空且不等于当前任务 id，拒绝对话并提示先归档当前实例会话所属需求或读取本需求存档，防止把消息发进别的任务的 session。
- 每轮 `chat` 返回后（成功或失败均尝试）重新读取任务行，将当前实例终端 `getClaudeSessionId()` 回写到 `session_id`（只改该列，按 id 重载避免旧快照覆盖其它字段）。

### 归档（`POST /api/ad-hoc-tasks/{id}/archive`）

- 校验：任务未归档、不在流水线推进中、没有 `PENDING` 对话行；否则 400 可读提示。
- 解析该任务的 session id：任务已有 `session_id` 时优先使用；若该实例主会话归属当前任务，可用当前存活终端 / 持久化的最新 session id 修正；若仍为空则允许归档但记空。
- 写入 `archived=true`、`archived_at`、`archived_instance_id`、`archived_instance_name`、`archived_session_dir`、`session_id`。
- 归档后任务不出现在默认任务列表，只出现在存档列表。
- 归档/恢复/追加材料/解析材料/编译 Wiki/重试等修改动作对已归档任务拒绝；`recoverInterrupted` 跳过已归档任务。

### 列表接口

- `GET /api/ad-hoc-tasks`：仅返回未归档任务；可选查询参数 `instanceId` 过滤（供新建表单选中实例时查询未归档需求）。
- `GET /api/ad-hoc-tasks/archived`：返回归档记录，字段至少包含 `id`、`taskId`、`name`、`instanceId`、`instanceName`、`sessionId`、`workingDir`、`status`、`archivedAt`、`chatCount`、`createdAt`、`updatedAt`。
- `GET /api/ad-hoc-tasks/{id}`：详情新增 `archived`、`sessionId`，归档状态附带 `archivedAt`、`archivedInstanceId`、`archivedInstanceName`、`archivedSessionDir`。

### 读取存档（`POST /api/ad-hoc-tasks/{id}/restore`，body `{instanceId}`）

- 权限口径与创建一致：`RequestIdentity.creator` + 员工 `supplier` 权限（管理员跳过）+ `assertInstancesUsable` 独占校验。
- 仅已归档任务可恢复；目标实例必须存在且启用。
- `sessionId` 为空 → 400 `code=SESSION_EMPTY`，提示「读取不了存档：该需求归档前未记录 session（未产生过对话）」。
- 按目标实例工作目录定位磁盘 session 文件：`sessionFileExists(workingDir, sessionId)`；不存在 → 400 `code=SESSION_MISSING`，提示「读取不了存档：磁盘中已找不到该 session 文件…」，不修改任务。
- 存在 → 调用 `ClaudeCodeService.restoreSession(targetInstanceId, dir, model, sessionId)`：
  - 新建 `TerminalSession` 并继承该 sessionId，`setStrictResume(true)` 后 `start()` 执行 `--resume <sessionId>`；
  - 严格恢复失败（启动即退 / IOException）抛出错误，**绝不回退全新会话**；失败时保留原实例终端不受影响；
  - 成功后替换实例主会话并持久化该 session id，随后恢复任务：`archived=false`、清空归档快照、`instanceId=targetInstanceId`、更新实例 `activeAdHocTaskId`。
  - 恢复失败 → 400 `code=SESSION_RESUME_FAILED` 明确提示读取不了。
- 恢复成功后该任务重新出现在未归档列表，详情可继续对话，同一 session 续接。

### ClaudeCodeService / TerminalSession 增量

- `ClaudeCodeService` 新增：
  - `boolean sessionFileExists(String workingDir, String sessionId)` 与纯函数 `encodeProjectDir(String)` / `sessionFilePath(...)`（sessionId 做字符白名单校验防路径穿越）。
  - `void restoreSession(Long instanceId, String workingDir, String model, String sessionId) throws IOException`。
  - 每实例生命周期锁串行化 `newSession` / `restoreSession` / `getOrCreate`，避免同实例并发重建。
- `TerminalSession` 新增 `strictResume` 标记：为 true 时 `--resume` 失败直接抛 IOException，reader 在 init 前退出也不清空 sessionId，不会静默起新会话。

## 前端行为

### 详情页最下面「归档」

- `TaskDetail` 底部（KbPanel 之后）新增归档区域：
  - 未归档：显示说明 + 「📦 归档」按钮（`data-archive-button`）；点击直接 `POST /archive`，成功后 Toast 提示并返回临时需求空闲页/刷新列表。
  - 已归档：显示归档快照信息（任务 id、实例、sessionId、工作目录、归档时间），对话区只读/禁用，隐藏追加材料与归档按钮，KbPanel 只读。

### 新建任务未归档提示

- 新建表单选中实例时请求 `GET /api/ad-hoc-tasks?instanceId=<id>`。
- 若有未归档任务，弹出 `Surface` 原生 dialog（`data-unarchived-warning`）：
  - 列出每个未归档需求（id + 名称 + 状态）；
  - 说明新建会为该实例开启新 session，建议先归档；
  - 用户可点右上角 × 或「知道了，继续创建」关闭弹窗后继续提交，**不阻塞创建**。
- 实例下拉标签文案更新为新 session 语义。

### 读取存档

- 工具栏新增「读取存档」按钮（`data-archives-button`），点击打开 `Surface` 弹窗（`data-archive-dialog`）：
  - 拉取 `/api/ad-hoc-tasks/archived` 与 `/api/instances`；
  - 列表展示归档记录（名称、任务 id、原实例、sessionId、归档时间、对话数）；
  - 选中记录后展示 sessionId / 原工作目录，选择目标实例（启用且未被员工独占的实例可用），点击「读取存档并继续」提交 `POST /api/ad-hoc-tasks/{id}/restore {instanceId}`；
  - 成功：关闭弹窗、Toast 提示、刷新列表并跳转 `/ad-hoc?task=<id>` 进入该任务详情继续对话；
  - 失败（尤其磁盘无 session）：在弹窗内 `data-restore-error` 与原样 Toast 展示后端中文错误，弹窗保留可换实例重试，不跳转。
- 现有 Playwright 测试中因选中实例后新增弹窗的用例同步更新（关闭弹窗后继续创建）。

## 验收标准

- [x] AC1 创建临时需求时后端调用 `newSession` 强制实例使用新 session，并设置实例当前会话归属；旧会话持久化 id 被清空。
- [x] AC2 详情页最下面有「📦 归档」按钮；点击后发送 `POST /api/ad-hoc-tasks/{id}/archive`，记录任务 id/名称/实例 id/实例名/工作目录/sessionId/归档时间等字段，任务从默认列表消失并进入存档列表。
- [x] AC3 新建任务选中实例时若该实例存在未归档需求，弹窗逐个列出；点 × 或「知道了，继续创建」可关闭并成功提交创建。
- [x] AC4 归档任务禁止对话/修改材料/编译等；实例当前会话归属其它任务时也拒绝误用。
- [x] AC5 「读取存档」弹窗展示归档记录；选择实例后调用 restore，成功时恢复该 session 并把任务重新置为未归档、绑定目标实例、可继续对话。
- [x] AC6 磁盘中不存在对应 session 文件（或未记录 session）时返回 `SESSION_MISSING`/`SESSION_EMPTY` 及可读中文「读取不了存档…」，前端弹窗内展示错误、不跳转、不改任务状态。
- [x] AC7 `TerminalSession` 严格恢复模式：`--resume` 启动失败时抛错，不回退全新会话；单测覆盖。
- [x] AC8 后端单测（服务层+MockMvc 控制器出口+终端严格恢复+session 路径编码/磁盘检查）与前端 Playwright 新增用例全绿；相关旧测试回归通过。
- [x] AC9 `npm run build` 更新静态资源；从 clean worktree `origin/master` 打包成功（`D:/build-adhoc-archive/target/feishu-claude-v2-1.0-SNAPSHOT.jar`，107,388,435 bytes）。用户中途要求「做完先不要重启服务，目前我在用这个服务」，因此暂未停止/重启后端，部署与线上冒烟留待用户通知后执行。
- [x] AC10 变更提交并合并回 master、推送远端；Trellis 任务归档。


## 交付记录（2026-12-23）

- 功能提交：`5b7ce43 feat(临时需求): 归档、读取存档与新建强制新会话`（worktree `Z:/YIXI/work/feishu-claude-V2-wt-adhoc-archive`，分支 `feat/adhoc-archive`，已 ff 合并回 master 并推送 origin/master）。
- 后端测试（离线 `mvn -o test` 目标批次，148 条 0 失败 0 错误）：`AdHocArchiveTest` 15、`ClaudeCodeArchiveTest` 7、`TerminalStartupRecoveryTest` 16、`SessionResumeTest` 16、`AdHocServiceTest` 47、`AdHocAppendSourcesTest` 14、`AdHocKbDeleteTest` 5、`AdHocManualStageControllerTest` 7、`AdHocSiteCrawlTest` 12、`TerminalQueueBoundaryTest` 2、`InstanceStatusLaneTest` 7；`git diff --check` 通过。
- 前端验证：`npm run build` 成功；Playwright `adhoc-archive.spec.js` 5/5、`adhoc-manual-stages/site-crawl/layout` 16/16、`adhoc-chat-select/chat-scroll/kb-delete` 16/16 全部通过。
- 评审加固（trellis-check）：strictResume 不受 `terminal.resumeOnRestart=false` 影响；删除/跨实例恢复清理旧实例 `activeAdHocTaskId`；`activeAdHocTaskId` 更新改为按 id 重载只写目标列；按 PRD 对齐归档拒绝文案。
- 干净构建：从 `origin/master` 建 detached worktree `D:/build-adhoc-archive` 执行 `mvn -DskipTests package` 成功，jar 107,388,435 bytes。
- 部署状态：**按用户 2026-12-23 中途要求暂不重启服务**（当前后端 PID 53460 继续运行旧 jar）；未覆盖 `D:/feishu-claude-data/run/app.jar`，未执行 taskkill / 启动脚本 / 线上接口冒烟。
