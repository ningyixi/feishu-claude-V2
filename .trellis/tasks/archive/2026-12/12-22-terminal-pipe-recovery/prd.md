# 临时需求对话「管道已结束」修复：终端会话模型比对与启动即退自愈

## 现象
2026-12-22 14:54:51 临时需求任务 14 对话（实例 113，默认模型）显示 `❌ 发送失败: 管道已结束。`，本轮消息丢失。

## 根因（日志 + 源码证据）
1. **默认模型实例每轮对话都误判"配置变更"重建终端**
   - 实例 113 的 `claudeModel` 为空串（用 CLI 默认模型）。
   - `TerminalSession.getModel()` 在配置模型为空时回落返回 CLI init 事件报告的 `detectedModel`（`deepseek-v4.1-flash[1m]`）。
   - `ClaudeCodeService.getOrCreate` / `getOrCreateLane` 与 `SkillHookService.maintainerSession` 用 `session.getModel()` 与实例配置（`""`）比对，首轮 init 后必然不等 → 每轮都打 `配置变更，重建终端: model: deepseek-v4.1-flash[1m] -> `，销毁常驻进程并重新 `--resume`。日志 14:47:36、14:54:50 两次复现。
2. **CLI 自更新瞬间启动即退未被识别**
   - 14:54:50 重建时恰逢 Claude Code CLI 自动更新替换 `npm\claude.cmd` / `node_modules\@anthropic-ai\claude-code\bin\claude.exe`（两者 mtime 14:55:05，失败发生在 14:54:51）。
   - `--resume` 进程启动 130ms 即 exit=1；回退全新启动的进程也在 ~80ms 后因 `'"C:\...\bin\claude.exe"' is not recognized...` 退出。
   - `TerminalSession.start()` 只对 `--resume` 做了 1500ms 存活确认，全新启动不确认存活，仍打印 `常驻进程已启动` 并返回。
   - `sendMessage()` 随后写 stdin 碰到已关闭管道 → `IOException: 管道已结束。`，直接作为回复写入对话（FAILED）。

## 修复方案
1. 分离「配置模型」与「检测到的实际模型」：
   - `TerminalSession.getConfiguredModel()` 返回构造时的配置模型（null→""），供配置比对；`getModel()` 保留展示用途（配置为空时回落 detectedModel）。
   - `ClaudeCodeService.getOrCreate` / `getOrCreateLane` / `SkillHookService.maintainerSession` 的复用比对改用 `getConfiguredModel()`（null/空串归一），空模型实例不再每轮重建。
2. `TerminalSession.start()` 启动健壮性：
   - 全新启动也做短存活确认（约 300ms）；进程启动即退时记录 exit code + stderr 摘要。
   - 全新启动即退时重试（交付实现：默认 5 次指数退避 0.5/1/2/4s，约 7.5s；可用系统属性调整），覆盖 CLI 自更新替换二进制文件的短暂窗口。
   - 全部失败时抛出带可读原因的 IOException，而不是返回"已启动"的死进程。
   - `--resume` 启动即退仍回退全新会话；回退后同样经过存活确认与重试。
3. `sendMessage()` 管道写入自愈：
   - 写 stdin 抛 IOException 时（进程恰在写前退出），自动重启终端并重试写入一次；旧轮次作废并避免旧 reader 线程误收尾新轮次。
   - 重试仍失败时返回明确中文错误（含原因/启动失败信息），不再只抛出裸「管道已结束」。

## 验收标准
- [x] AC1 空模型实例（配置 `""`）在 init 上报 `deepseek-v4.1-flash[1m]` 后，`getConfiguredModel()` 仍为 `""`，配置比对判定未变更，不重建终端。
- [x] AC2 全新启动进程启动即退（模拟 `claude.exe not recognized`）时，`start()` 能识别并重试；重试成功则正常返回，连续失败抛出含 stderr 摘录的 IOException。
- [x] AC3 `--resume` 启动即退时回退全新会话，回退进程同样经过存活确认与重试。
- [x] AC4 stdin 写入遇断管时自动重启并重试一次，本轮正常拿到结果；无法恢复时返回可读错误而非裸「管道已结束」。
- [x] AC5 新增 Java 单测全绿，既有 `SessionResumeTest` / `TerminalQueueBoundaryTest` 等回归全绿。
- [x] AC6 clean worktree 从 origin/master 打包部署并重启后端，服务健康、19 个实例 WS 连接、0 ERROR；下次访问新建 CLI 进程加载最新 `~/.claude/settings.json`（autoCompactWindow=786432）。（未向真实实例发送对话以免打断任务，行为由单测覆盖）

## 交付记录（2026-12-22，6fd8c0e）
- 根因对照日志：14:54:50.865 实例 113 因空模型被误判 `model: deepseek-v4.1-flash[1m] -> ` 重建终端；14:54:51 恰逢 CLI 自更新替换 `claude.cmd`/`claude.exe`（文件 mtime 14:55:05），`--resume` 与全新启动均启动即退；旧 `start()` 对全新启动无存活检查，`sendMessage` 写死管道抛 `IOException: 管道已结束。` 并直接写进对话。
- 改动：
  - `TerminalSession`：`getConfiguredModel()` 与展示用 `getModel()` 分离；`start()` 全新启动 300ms 存活确认 + 指数退避重试（默认 5 次：0.5/1/2/4s，系统属性 `terminal.spawnMaxAttempts`/`terminal.spawnRetryBaseMs` 可调），`--resume` 启动即退/抛异常回退全新会话，失败抛出含 exit/stderr 摘要的可读 IOException；stderr 有界读取（200ms 超时）；进程代际 `generation` + `turn.writePending` 握手隔离旧 reader 线程；`sendMessage` 写 stdin 遇 IOException 自动重启并重试写入一次（`onTurnStart` 只触发一次，本轮可正常拿到结果），仍失败返回可读中文提示、不再暴露裸「管道已结束」。
  - `ClaudeCodeService`：新增 `needsRebuild`/`sameModelConfig`，主会话与 lane 复用比对改用配置模型并归一 `workingDir=null`；`SkillHookService` 复用统一走 `sameModelConfig`（原空模型 hook 维护会话每轮也会误重建）。
  - 新增 `TerminalStartupRecoveryTest`（11 用例）：配置模型比对/needsRebuild、启动即退重试与 stderr 摘要、存活窗口、resume 早退/抛异常回退与成功保留 sessionID、断管自动重发拿结果、重启失败可读错误。
- 验证：
  - `TerminalStartupRecoveryTest` 11/11；`SessionResumeTest` 16/16、`TerminalQueueBoundaryTest` 2/2、`ResultHandoffTest` 1/1、`SupplierStreamEvidenceTest` 1/1、`SupplierSharedSessionTest` 6/6、`StreamingCardControllerFinalDeliveryTest` 4/4、`InstanceStatusLaneTest` 7/7、`AdHocServiceTest` 47/47、`FeishuBotAccessTest` 12/12、`RouterDispatchServiceTest` 10/10 全绿。
  - clean worktree `6fd8c0e` 打包 app.jar（107,375,222 bytes）→ 重启后端新 PID 45128；`/api/workflows` 200；19 个启用实例 WebSocket 全部已连接；启动日志 0 ERROR。
  - 日志审计确认两份 backend.log 仅 4 处同根因链路（114 首轮重建成功、113 两次重建、14:54 断管），无其他遗漏路径；5 个 Skill hook 维护者会话（78/79/80/81 空模型）为同一隐患，已由配置模型比对修复覆盖。
- 设置加载：`~/.claude/settings.json`（软链到 `Z:\YIXI\claude\config`）mtime 15:02:55，`autoCompactWindow=786432`（top-level，等价于 `CLAUDE_CODE_AUTO_COMPACT_WINDOW`）。旧后端 PID 24264 于 12:32 启动且常驻会话在此之前拉起，不加载新设置；本次 15:38 重启后端销毁全部旧常驻会话，后续访问实例/触发 hook 新建的 CLI 进程会读取最新 settings.json。全权限档下 CLI 直接读 top-level 配置，无需额外注入环境变量（严格沙箱档会忽略用户 settings，若未来使用需把该值放入 env 块）。
- 备注：未向真实实例发送对话测试（避免打断用户任务/会话），行为由单测覆盖；新后端首轮访问会按 DB 持久化 sessionID 走 `--resume` 续接上下文并加载新设置。