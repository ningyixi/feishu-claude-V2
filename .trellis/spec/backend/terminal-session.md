# Terminal Session Contract

## 1. Scope / Trigger
Persistent Claude CLI terminal sessions: stdin NDJSON dispatch, stdout event routing, turn completion and watchdog fallback. Triggers when changing `TerminalSession` lifecycle, timeouts, or restart behavior.

## 2. Signatures
- `TerminalSession.sendMessage(String message, List<ImageAttachment> images, TurnListener listener, String sourceKind) -> String` — 最多 2 次尝试（首次空闲超时且无输出/无工具步骤时静默重发一次）。
- `private Exception attemptWrite(Turn turn, String json, boolean notifyStart)` — called under `stdinLock` for first dispatch and retry after process restart; `notifyStart=true` only on the first attempt's first write so `onTurnStart` fires exactly once.
- `void checkWatchdog(Turn turn, long now)` — package-private testable core; `checkWatchdog(Turn)` passes `System.currentTimeMillis()`.
- `Turn.allowIdleRetry` (volatile boolean, default false; set true only on attempt 0 of `sendMessage`), `TurnResult.idleTimeout` (public boolean, default false; internal retry marker, never surfaced to the user).
- `NO_EVENT_IDLE_MS = 120_000L`, `WATCHDOG_PERIOD_MS = 10_000L`, `HARD_TURN_TIMEOUT_MS = 60 min`.

## 3. Contracts
- `lastEventTime` is the session's last observed stdout timestamp. It MUST be refreshed when a new turn is dispatched in `attemptWrite` (before `onTurnStart`/writing stdin), in addition to `start()` and every stdout line in `readerLoop`.
- Turn idle detection MUST use `lastActivity = Math.max(lastEventTime, turn.startTime)`. A stale `lastEventTime` from a previous turn or idle period (e.g. process idle > 120s before the user sends a message) must never count toward the current turn's silence window.
- A turn is considered hung only when `!toolRunning && now - lastActivity > NO_EVENT_IDLE_MS`. The idle-timeout branch has two sub-cases, and in both `restartProcess()` MUST run BEFORE `turn.future.complete(...)` so `sendMessage` wakes only after the new process is up:
  - **Auto-retry (first attempt, blank output, no tool steps)**: `turn.allowIdleRetry && turn.answerText.toString().isBlank() && turn.toolSteps.isEmpty()`:
    - do NOT call `listener.onTurnError`;
    - `restartProcess()` then complete future with `errorResult` carrying `idleTimeout = true` (text is an internal marker, never exposed);
    - log warn containing 「空闲超时，重启后自动重发本轮」.
  - **Final failure (second attempt, or partial text / any tool steps present)**: keep original behavior:
    - `onTurnError("⏰ Claude 无响应，可能进程卡住", false)`
    - `restartProcess()` then complete future with `"⏰ Claude 无响应，已重启终端，请重试"` when no partial text (or partial text when present)
    - `idleTimeout` remains false.
- If any `ToolStep` in the current turn has status `RUNNING`, the idle check is exempted (long compiles/tests may be silent), but the 60-minute hard timeout still applies (`now - turn.startTime > HARD_TURN_TIMEOUT_MS`).
- `sendMessage` attempt loop (max 2):
  - Attempt 0: `Turn.allowIdleRetry = true`, first write `attemptWrite(turn, json, true)` (`onTurnStart` once). Attempt 1: `Turn.allowIdleRetry = false`, write `attemptWrite(turn, json, false)` with the exact same `json`.
  - Write-failure recovery (IOException → restart → retry write once with `notifyStart=false`) is preserved.
  - When attempt 0's future result has `idleTimeout == true`, the watchdog future is cancelled, `currentTurn` / `activityPhase` / `currentToolName` cleared, `lastTurnEndTime` set, and the loop silently continues to attempt 1 (no `onTurnStart`, no `onTurnError`). A second timeout (attempt 1 has `allowIdleRetry=false`) returns the original error text.
  - Directly constructed `Turn` in tests has `allowIdleRetry = false` → original single-attempt semantics.
- `readerLoop` updates `lastEventTime` after generation check so events from old process generations cannot refresh a new turn's timer.
- **Spawn/CLI auto-update window**: `DEFAULT_SPAWN_MAX_ATTEMPTS = 7` with exponential backoff (0.5/1/2/4/8/8s ≈ 23.5s + liveness), overridable via `-Dterminal.spawnMaxAttempts` / `-Dterminal.spawnRetryBaseMs`. Must cover npm replacing `@anthropic-ai/claude-code` (`claude.cmd` and `bin/claude.exe` temporarily missing; observed ~10s window on 2026-12-27 17:10:11–17:10:21).
- **Windows command resolution**: `resolveCommandIn(command, PATH, fallbackDirs, windows)` scans PATH dirs then fallback global npm dirs (`%APPDATA%\npm`, `%USERPROFILE%\AppData\Roaming\npm`, `%LOCALAPPDATA%\npm`) for `.exe/.cmd/.bat`; returns `null` on Windows if not found (non-Windows returns command name). `buildCommand()` throws `IOException("找不到 claude 命令（可能正在自动更新，请稍后重试）")` when Windows resolution returns null; it must NEVER pass bare `"claude"` to `ProcessBuilder` (which would surface `CreateProcess error=2`). `.cmd`/`.bat` resolves are wrapped with `cmd.exe /c`.
- `start()` catches spawn `IOException` (including unresolved command / transient missing CLI) in the same retry loop as early-exit failures; when CLI returns, the pending start succeeds without restarting the backend.

## 4. Validation & Error Matrix
- Idle session > 120s, then user sends message, first watchdog tick ≤10s later, no tool running -> must NOT restart; turn proceeds normally.
- First attempt, blank output, no tool steps, stdin silent > 120s -> no `onTurnError`, restart process, return `idleTimeout=true` marker; `sendMessage` silently resends the same NDJSON message once (attempt 1, `allowIdleRetry=false`). If attempt 1 succeeds, user sees normal result.
- Second attempt also > 120s silent -> `onTurnError("⏰ Claude 无响应，可能进程卡住", false)` once, return `"⏰ Claude 无响应，已重启终端，请重试"`, restart again.
- First attempt has partial text or any tool step, then > 120s silent -> no auto retry; original error behavior (partial text returned when present) and one `onTurnError`.
- Running tool with stdout silent > 120s (but within 60min) -> exempt, no restart.
- Turn exceeds 60min -> hard timeout restart.
- Windows `claude` missing from PATH but present in `%APPDATA%\npm` -> resolves to `.cmd` and runs via `cmd.exe /c`.
- Windows `claude` temporarily absent during npm update -> clear IOException containing `自动更新`, retried with backoff; no `CreateProcess error=2`.
- CLI becomes available within ~23.5s retry budget -> start succeeds on later attempt.
- No permission/approval handling changes; tool execution flow unchanged.

## 5. Good/Base/Bad Cases
- Good: `lastEventTime` reset in `attemptWrite`; `lastActivity = max(lastEventTime, turn.startTime)` protects fresh turns after long idle.
- Good: idle-timeout auto-retry restarts first, then completes the future with `idleTimeout=true`; `sendMessage` wakes only after the new process is up, resends once with `notifyStart=false`, and never shows a transient error to the user.
- Base: a genuinely stuck CLI produces no stdout and no tool events for 120s on both attempts -> watchdog recovers by restarting and returning the retry message on the second timeout.
- Bad: a 5-attempt/7.5s retry budget gives up ~2s before npm finishes reinstalling `claude.cmd`/`bin/claude.exe`; `resolveCommand` returning raw `"claude"` makes `ProcessBuilder` throw `CreateProcess error=2` instead of a readable auto-update message.
- Bad: comparing `now - lastEventTime` directly where `lastEventTime` comes from a previous turn; a healthy process idle for 120s is killed 10s after the next user message with "stdout 静默 120s". (2026-12-27 incident: last stdout 15:04:23, send 16:29:11, watchdog 16:29:21.)
- Bad: completing the future before `restartProcess()`; `sendMessage` wakes while the new process is not started yet and attempt 1 writes to a dead writer. (2026-12-31 idle-process hang incident: instance 3 idle since previous day, send 10:16:44, no stdout for 120s, user saw error.)
- Bad: auto-retrying when partial text or tool steps exist; would duplicate visible output / rerun tools.

## 6. Tests Required
`TerminalWatchdogIdleTest`:
- `staleLastEventTimeFromIdlePeriodDoesNotTriggerWatchdogForFreshTurn`: old `lastEventTime` (now-200s), fresh turn, check at start+10s -> no future completion, no `start()`, no error callback.
- `sendMessageResetsLastEventTimeBaseline`: send over stale session -> `getLastEventTime()` refreshed; watchdog at start+10s does not kill; completing future returns answer.
- `realHangStillRestartsAndReturnsOriginalErrorText`: no stdout for 121s, default turn (`allowIdleRetry=false`) -> error text and one restart.
- `lastEventTimeEarlierThanTurnStartStillTriggersAfterIdleWindow`: stale timestamp older than turn start -> still judged against turn start.
- `runningToolExemptionStillHoldsBeyondIdleWindow`: RUNNING tool exempt beyond 120s.
- `firstIdleTimeoutWithoutOutputSignalsIdleRetryWithoutError`: `allowIdleRetry=true`, blank/no tools -> no `onTurnError`, one restart executed before future completes, result `idleTimeout=true`.
- `partialTextOnFirstIdleTimeoutDoesNotAutoRetry` / `finishedToolStepOnFirstIdleTimeoutDoesNotAutoRetry`: partial text or non-running tool step -> no auto retry, original error path.
- `sendMessageAutoRetriesOnceAfterIdleTimeoutAndReturnsSecondResult`: fake process session; first turn times out via watchdog -> auto restart + same NDJSON written twice, `onTurnStart` once, no `onTurnError`, second result returned.
- `secondIdleTimeoutReturnsOriginalErrorText`: second attempt also times out -> original error text, one `onTurnError`.
Also keep `TerminalStartupRecoveryTest` (including CLI-update window tests: transient missing command retries then succeeds, unresolved Windows command readable error/retry, resolved .cmd wraps with cmd.exe, resolveCommandIn PATH/fallback/null, default retry budget >= 20s), `SessionResumeTest`, `TerminalQueueBoundaryTest` green.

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
if (!toolRunning && now - lastActivity > NO_EVENT_IDLE_MS) {
    if (turn.allowIdleRetry && partial.isBlank() && turn.toolSteps.isEmpty()) {
        restartProcess();                        // before completing the future
        TurnResult retry = errorResult(turn, "...", false);
        retry.idleTimeout = true;
        turn.future.complete(retry);
    } else {
        turn.listener.onTurnError("⏰ Claude 无响应，可能进程卡住", false);
        restartProcess();
        turn.future.complete(errorResult(turn, partial.isBlank() ? "...请重试" : partial, false));
    }
}
```
For spawn, resolve via PATH + npm fallback dirs; if Windows resolution is null throw readable IOException and let `start()` retry with the 7-attempt backoff budget; never call `ProcessBuilder` with unresolved bare `"claude"`.
