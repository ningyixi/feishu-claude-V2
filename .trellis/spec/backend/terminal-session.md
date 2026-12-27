# Terminal Session Contract

## 1. Scope / Trigger
Persistent Claude CLI terminal sessions: stdin NDJSON dispatch, stdout event routing, turn completion and watchdog fallback. Triggers when changing `TerminalSession` lifecycle, timeouts, or restart behavior.

## 2. Signatures
- `TerminalSession.sendMessage(String message, List<ImageAttachment> images, TurnListener listener, String sourceKind) -> String`
- `private Exception attemptWrite(Turn turn, String json, boolean notifyStart)` — called under `stdinLock` for first dispatch and retry after process restart.
- `void checkWatchdog(Turn turn, long now)` — package-private testable core; `checkWatchdog(Turn)` passes `System.currentTimeMillis()`.
- `NO_EVENT_IDLE_MS = 120_000L`, `WATCHDOG_PERIOD_MS = 10_000L`, `HARD_TURN_TIMEOUT_MS = 60 min`.

## 3. Contracts
- `lastEventTime` is the session's last observed stdout timestamp. It MUST be refreshed when a new turn is dispatched in `attemptWrite` (before `onTurnStart`/writing stdin), in addition to `start()` and every stdout line in `readerLoop`.
- Turn idle detection MUST use `lastActivity = Math.max(lastEventTime, turn.startTime)`. A stale `lastEventTime` from a previous turn or idle period (e.g. process idle > 120s before the user sends a message) must never count toward the current turn's silence window.
- A turn is considered hung only when `!toolRunning && now - lastActivity > NO_EVENT_IDLE_MS`:
  - `onTurnError("⏰ Claude 无响应，可能进程卡住", false)`
  - complete future with `"⏰ Claude 无响应，已重启终端，请重试"` when no partial text (or partial text when present)
  - `restartProcess()`.
- If any `ToolStep` in the current turn has status `RUNNING`, the idle check is exempted (long compiles/tests may be silent), but the 60-minute hard timeout still applies (`now - turn.startTime > HARD_TURN_TIMEOUT_MS`).
- `readerLoop` updates `lastEventTime` after generation check so events from old process generations cannot refresh a new turn's timer.

## 4. Validation & Error Matrix
- Idle session > 120s, then user sends message, first watchdog tick ≤10s later, no tool running -> must NOT restart; turn proceeds normally.
- New turn start, no stdout and no running tool for > 120s -> restart and return original error text.
- Running tool with stdout silent > 120s (but within 60min) -> exempt, no restart.
- Turn exceeds 60min -> hard timeout restart.
- No permission/approval handling changes; tool execution flow unchanged.

## 5. Good/Base/Bad Cases
- Good: `lastEventTime` reset in `attemptWrite`; `lastActivity = max(lastEventTime, turn.startTime)` protects fresh turns after long idle.
- Base: a genuinely stuck CLI produces no stdout and no tool events for 120s -> watchdog still recovers by restarting and returning the retry message.
- Bad: comparing `now - lastEventTime` directly where `lastEventTime` comes from a previous turn; a healthy process idle for 120s is killed 10s after the next user message with "stdout 静默 120s". (2026-12-27 incident: last stdout 15:04:23, send 16:29:11, watchdog 16:29:21.)

## 6. Tests Required
`TerminalWatchdogIdleTest`:
- `staleLastEventTimeFromIdlePeriodDoesNotTriggerWatchdogForFreshTurn`: old `lastEventTime` (now-200s), fresh turn, check at start+10s -> no future completion, no `start()`, no error callback.
- `sendMessageResetsLastEventTimeBaseline`: send over stale session -> `getLastEventTime()` refreshed; watchdog at start+10s does not kill; completing future returns answer.
- `realHangStillRestartsAndReturnsOriginalErrorText`: no stdout for 121s -> error text and one restart.
- `lastEventTimeEarlierThanTurnStartStillTriggersAfterIdleWindow`: stale timestamp older than turn start -> still judged against turn start.
- `runningToolExemptionStillHoldsBeyondIdleWindow`: RUNNING tool exempt beyond 120s.
Also keep `TerminalStartupRecoveryTest`, `SessionResumeTest`, `TerminalQueueBoundaryTest` green.

## 7. Wrong vs Correct
Wrong:
```java
if (!toolRunning && now - lastEventTime > NO_EVENT_IDLE_MS) { ... }
```
with `lastEventTime` only written by `start()` and stdout lines.

Correct:
```java
// attemptWrite(...) under stdinLock
lastEventTime = System.currentTimeMillis();

// checkWatchdog(Turn turn, long now)
long lastActivity = Math.max(lastEventTime, turn.startTime);
if (!toolRunning && now - lastActivity > NO_EVENT_IDLE_MS) { ... }
```
