# 优化终端空闲看门狗：无响应时自动重启并重试一次，而不是直接报错

## 现象（2026-12-31 10:16 实例 3 / 飞书群聊）

用户给实例 3（`3:D:\dida\SupplierV2`）发消息：10:16:44 写入 stdin，之后 120 秒内没有任何 stdout（连 `status:requesting` 都没有），10:18:44 看门狗判定「stdout 静默 120s 且无工具在执行，判定进程卡死」，重启终端并返回：
`⏰ Claude 无响应，可能进程卡住` / 卡片 `Error: ...`。

进程从 12-30 12:15 启动后已长时间空闲（最后一次使用 12-30 16:21），属于常驻 CLI 进程僵死场景；用户需要重新发一次消息才可能成功，体验差。

## 目标

看门狗检测到本轮空闲超时（无 stdout 且无工具运行）时，不要立刻把错误抛给用户，而是**自动重启终端并用 `--resume` 重发本轮消息一次**；只有第二次仍超时才返回原错误。保留真实卡死兜底、工具运行豁免与 60 分钟硬上限。

## 修复要求（`TerminalSession`）

1. `Turn` 增加 `allowIdleRetry` 标志（默认 false，保持现有直接构造 Turn 的单测/调用语义）；新增 `sendMessage` 创建首轮 Turn 时设 true。
2. `checkWatchdog` 空闲超时分支：
   - 若 `turn.allowIdleRetry` 为 true 且本轮尚无正文输出、无工具步骤（`answerText` 为空、`toolSteps` 为空）：**不调用 `listener.onTurnError`**；先 `restartProcess()`（确保新进程已拉起），再以带 `idleTimeout` 标记的 TurnResult 完成 future；日志记录「空闲超时，重启后自动重发本轮」。
   - 其他情况（第二次尝试、已有部分输出/工具步骤）保持原行为：`onTurnError("⏰ Claude 无响应，可能进程卡住", false)` + 完成错误结果 + `restartProcess()`；最终用户可见错误文案保持「⏰ Claude 无响应，已重启终端，请重试」。
   - 注意 `restartProcess()` 需在 `turn.future.complete(...)` 之前执行，避免 `sendMessage` 被唤醒时新进程尚未启动。
3. `sendMessage` 改为最多 2 次尝试：
   - 首次尝试 `allowIdleRetry=true`；若 future 结果带 `idleTimeout` 标记（且 attempt 0），取消看门狗、清理 currentTurn 状态后 **静默重发同一 json**（不重复 `onTurnStart`，不打印错误/不调用 onTurnError），第二次 Turn `allowIdleRetry=false`。
   - 第二次仍超时则按原错误返回。
   - 首次写入 stdin 失败后的重启重试逻辑保持原样；重试轮次使用 `attemptWrite(..., notifyStart=false)`。
4. `TurnResult` 增加内部/公开标记 `public boolean idleTimeout`（默认 false），用于 sendMessage 识别可重试超时；不影响现有构造/序列化。
5. 看门狗工具执行豁免、60 分钟硬上限、`lastEventTime` 重置与 `max(lastEventTime, turn.startTime)` 逻辑保持不变。

## 测试要求

在 `TerminalWatchdogIdleTest`（或新增测试类）中覆盖：
- 首次空闲超时且无输出：使用可控制的 TerminalSession（模拟 sendMessage 流程或抽出可测 helper）验证会重启一次并自动重发同一消息，第二次成功返回结果，且 `onTurnError` 未被调用；请求次数=2、同一消息文本。
- 第二次仍超时：返回错误文案「⏰ Claude 无响应，已重启终端，请重试」，onTurnError 被调用一次。
- 已有部分输出/工具步骤时首次超时直接报错，不自动重发。
- 现有 `TerminalWatchdogIdleTest` 5 条、`TerminalStartupRecoveryTest` 22 条、`TerminalQueueBoundaryTest` 2 条保持通过。

## 验收标准

- AC1 首次空闲超时可静默自动重启并重发一次，用户无需手动再发；重试成功时本轮正常返回。
- AC2 第二次仍失败时才显示原错误提示。
- AC3 现有终端相关测试全部通过，新增测试覆盖上述分支。
- AC4 更新 `.trellis/spec/backend/terminal-session.md`；提交、推送并重启后端生效（当前无进行中的临时需求/供应商任务，重启前再次确认日志）。
