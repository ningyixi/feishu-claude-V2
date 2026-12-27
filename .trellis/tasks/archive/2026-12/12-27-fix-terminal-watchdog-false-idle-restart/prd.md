# 修复终端空闲看门狗误杀：实例对话总是提示「Claude 无响应，已重启终端，请重试」

## 现象（2026-12-27 16:29 job 197 / 实例 106 现场）

用户在供应商工作台（web job chat）给实例发消息，马上（约 10 秒内）就收到：

`⏰ Claude 无响应，已重启终端，请重试`

重试后仍反复出现，几乎无法对话。

## 根因

`TerminalSession` 的空闲看门狗判断使用会话级 `lastEventTime`：

```java
if (!toolRunning && now - lastEventTime > NO_EVENT_IDLE_MS) { ... 重启 ... }
```

但 `lastEventTime` 只在构造/启动（`start()` 第 351 行）和 reader 收到 stdout 行时刷新；`sendMessage` / `attemptWrite` 派发新一轮时**没有刷新**。

常驻进程空闲超过 120 秒后，用户再发消息：
- `lastEventTime` 仍是上一轮/启动时的旧时间戳；
- 新回合看门狗每 10 秒检查一次，第一次检查（发消息后 ≤10 秒）即判定「stdout 静默 120s 且无工具在执行」；
- 健康的 Claude 进程被 `restartProcess()` 强杀，本轮返回「⏰ Claude 无响应，已重启终端，请重试」。

日志证据：
- 15:03:14.744 `[job-chat-197]` 发送消息 → 15:03:24.752 `[terminal-watchdog]` 报 stdout 静默 120s 并重启（仅 10 秒后）。
- 16:29:11.647 `[job-chat-197]` 发送消息 → 16:29:21.661 同样 10 秒后被看门狗重启。
- `grep lastEventTime` 仅有 line 351（start）、854（reader 收到输出）两处赋值。

## 修复要求

1. 新一轮消息开始（`sendMessage` 写入 stdin / 看门狗调度前）必须重置看门狗计时基准，使空闲判定从**本轮开始时间**起算；空闲等待超过 `NO_EVENT_IDLE_MS` 仍未收到任何输出且无工具运行，才允许判定卡死。
2. 等价兜底：看门狗使用 `Math.max(lastEventTime, turn.startTime)`（或 per-turn activity）比较，确保上一轮的旧时间戳不会触发本轮误杀；两种都做更稳。
3. 不能破坏真实卡死兜底：如果本轮开始后确实超过 `NO_EVENT_IDLE_MS` 无任何 stdout 且无工具运行，仍应重启并返回原错误提示。
4. 工具执行中豁免逻辑（`toolRunning`）与 60 分钟硬上限保持不变。
5. 仅改 `TerminalSession`（及必要测试/规范），不改动对话协议或前端文案。

## 验收标准

- AC1：常驻进程空闲 > `NO_EVENT_IDLE_MS`（或 `lastEventTime` 被设置为很早的时间）后调用 `sendMessage`，不应被看门狗误杀；本轮正常等待并接收 Claude 结果。
- AC2：本轮开始后超过 `NO_EVENT_IDLE_MS` 无任何 stdout 且无工具运行，看门狗仍触发重启并返回「⏰ Claude 无响应，已重启终端，请重试」。
- AC3：`lastEventTime` 在本轮开始/输出时刷新；判断基准包含 `turn.startTime`。
- AC4：新增/更新的 `TerminalSession` 相关单元测试通过，现有终端相关测试不回归。
- AC5：按用户偏好，验证后提交推送 master；如运行中无正在执行的任务则打包重启后端使修复生效，否则先通知用户。

## 实施建议

- `TerminalSession.attemptWrite`（或 `sendMessage` 在 `attemptWrite` 前）：`lastEventTime = System.currentTimeMillis();`
- `checkWatchdog`：`long lastActivity = Math.max(lastEventTime, turn.startTime); if (!toolRunning && now - lastActivity > NO_EVENT_IDLE_MS)`。
- 新增可注入/可测试的检查方法（如 `checkWatchdogForTest` 或把 `now` 传入），用假的 turn/listener 验证：
  - `lastEventTime` 远早于 `turn.startTime`（模拟空闲 >120s 后再发消息）且 `now = turn.startTime + 10s` → 不重启；
  - `turn.startTime` 已过去 >120s 且 `lastEventTime <= turn.startTime` → 重启一次并回调 `onTurnError`。
