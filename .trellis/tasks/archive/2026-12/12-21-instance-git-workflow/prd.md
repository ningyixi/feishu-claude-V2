# 飞书实例对话注入 worktree 工作流指令

## Goal
用户原话：「优化一下这个项目，就是后面我通过飞书跟实例说话的时候，都要让他们知道在帮我干活的时候，要用上 worktree，开新的分支，在新的分支里可以自己 commit，做完之后，如果是 eBooking，就自动合并进本地的 master，如果是 SupplierV2，就自动合并进本地 Dev 分支」

即：用户通过飞书和任意实例对话时，注入一段系统指令，让实例里的 Claude 知道：
1. 帮用户干活（改代码）时必须用 `git worktree` 新建独立 worktree，并在其中新开分支工作；
2. 在新分支里可以自由 `git commit`；
3. 做完后自动合并回主仓库本地分支：
   - 仓库是 **eBooking**（`D:\dida\eBooking`）→ 合并进本地 `master`；
   - 仓库是 **SupplierV2**（`D:\dida\SupplierV2`）→ 合并进本地 `Dev`；
   - 其他仓库未配置合并目标，不自动合并（只在回复里告知分支名）。

## 设计
- 沿用现有「系统注入，非用户消息」机制（`InstanceKnowledgePointers.composePointers` 的既有约定）：
  在 `FeishuBotService` CHAT 分支组装最终文本时，在知识库指针之后再追加一段 worktree 工作流指令块。
- 新增 `InstanceKnowledgePointers.composeGitWorkflow(String workingDir, String userText)`
  （纯静态、可单测）：
  - 根据 `workingDir`（规范化路径、Windows 大小写不敏感，复用 `PathMatch.normalize`）匹配仓库：
    - 路径含 `/ebooking` 段 → 目标分支 `master`
    - 路径含 `/supplierv2` 段 → 目标分支 `Dev`
    - 其他目录 → 不带自动合并目标（提示保留工作分支、不要自动合并）
  - 文案要求：普通问答不需要走流程；只有改代码/干活时才走；给出可执行命令示例：
    `git worktree add <同级 worktree 目录> -b <新分支名> <目标分支>`；
    做完后回主仓库 `git checkout <目标分支> && git merge --no-edit <新分支名>`，
    冲突解决/无法解决如实告知；合并后 `git worktree remove` 清理；只合并本地分支不 push；
    不要丢弃主工作区已有未提交改动（有异常就如实报告）。
  - 原文必须保留在最前；无 `workingDir` 时也必须能给出通用 worktree 指令（或容错不抛异常）。
- 注入点：`FeishuBotService` CHAT 模式 `finalText` 组装处（知识库指针之后）；Shell/命令分支不注入；
  Router 代答（`RouterDispatchService`，纯问答场景）不注入。
- 不改 DB / 前端 / 其他对话入口（SupplierJob/E2E/Employee 有自己的工作区 git 流程，不动）。

## Requirements
- R1 `InstanceKnowledgePointers.composeGitWorkflow(workingDir, userText)` 纯函数：eBooking → master、
  SupplierV2 → Dev（大小写/斜杠方向/子目录容错）、其他 → 无自动合并目标；不改变用户原文。
- R2 `FeishuBotService` CHAT 分支把工作流指令拼在 finalText 中，知识库指针机制保持不变。
- R3 单测覆盖：eBooking（正反斜杠/大小写/子目录）含 `worktree`+`master`；SupplierV2 含 `Dev`；
  其他目录不出现自动合并目标；空/异常路径不抛异常；用户原文完整保留；普通问答说明不丢。
- R4 全量 `mvn test` 零回归；打包 jar 重启后端；`/api/workflows` 200 冒烟。

## Acceptance Criteria
- [x] AC1 新单测全绿、既有相关测试（SupplierFeishuPointerTest）全绿
- [x] AC2 CHAT 路径真实拼入指令块（FeishuBotService CHAT 分支 finalText 追加）
- [x] AC3 `mvn test` 全量通过（564 项中仅既有 Windows 环境问题 GitPrServiceTest/WorkspaceGitServiceTest 4 项失败，与本次无关）
- [x] AC4 干净 worktree 从 origin/master 打包 jar 部署并重启，8080 冒烟通过

## 交付记录（2026-12-21，f05a0ac）
- 新增 `InstanceKnowledgePointers.composeGitWorkflow(workingDir, userText)` / `gitWorkflowBlock` / `gitMergeTarget`：
  按工作目录路径段识别 eBooking→`master`、SupplierV2→`Dev`，每次飞书 CHAT 消息以「（系统注入，非用户消息）」块追加
  （worktree + 新分支 + 自由 commit + 完成后本地合并回目标分支 + 清理 worktree；其它仓库只要求 worktree+分支、不自动合并）。
- 注入点：`FeishuBotService` CHAT 分支（位于知识库指针之后，Shell 模式/Router 不注入）。
- 单测：`InstanceGitWorkflowTest` 7 项全绿；`SupplierFeishuPointerTest` 13 项全绿。
- 全量 `mvn test`：564 run / 3 failures / 1 error，均为既有 Windows 环境问题（GitPrServiceTest 假 gh/上传脚本无法在
  Windows 执行、WorkspaceGitServiceTest 假 qpr.sh 路径被 bash 破坏），与本次改动无关。
- 部署：origin/master f05a0ac → 干净 worktree `mvn -DskipTests package` → 替换 `D:\feishu-claude-data\run\app.jar`
  → `scripts/run-backend-detached.ps1` 重启（新 PID 17092），16 个实例 WS 全部连上，`/api/workflows` 200，启动 0 ERROR。

## Out of Scope
- 自动检测模型是否真的执行了 worktree（仅注入指令，不做后端强校验/钩子拦截）；
- 部门/实例级自定义合并目标配置页；
- Router 代答、数字员工（WorkspaceGitService）、SupplierJob/E2E 等其它链路。