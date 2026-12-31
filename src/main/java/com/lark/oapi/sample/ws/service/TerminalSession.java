package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 常驻终端会话 — 包装一个长运行的 Claude CLI 进程。
 * <p>
 * 使用 {@code --input-format stream-json --output-format stream-json --include-partial-messages}，
 * 通过 stdin 发送 NDJSON user 消息，通过 stdout 接收 NDJSON 事件流。
 * <p>
 * <b>完成判定是事件驱动的，不靠超时猜测</b>：协议的 {@code result} 事件是每轮唯一且确定的终局信号
 * （实测含子 Agent 场景也是每轮恰好一个 result），收到即完成、零等待。
 * 增量文本来自 {@code stream_event} 的 {@code content_block_delta}（text_delta / thinking_delta），
 * 工具步骤来自 {@code assistant} 的 tool_use 块与 {@code user} 的 tool_result 块。
 * <p>
 * 超时只作为进程卡死的兜底（{@link #NO_EVENT_IDLE_MS} 无任何输出 / {@link #HARD_TURN_TIMEOUT_MS} 硬上限），
 * 不参与正常完成判定。轮次之间用 {@link ReentrantLock} 串行化，杜绝两轮事件串写同一 buffer 的竞态。
 * <p>
 * 生命周期回调全部在 reader 虚拟线程上触发（见 {@link TurnListener}），实现方（卡片控制器）不得阻塞。
 */
public class TerminalSession {

    private static final Logger log = LoggerFactory.getLogger(TerminalSession.class);

    /** 单轮硬性最大时长兜底：超过判定进程失控，强制终止并重启。
     *  默认 60 分钟（真实开发任务可以很长），可用 -Dterminal.hardTurnTimeoutMinutes=90 调整 */
    private static final long HARD_TURN_TIMEOUT_MS = Long.getLong("terminal.hardTurnTimeoutMinutes", 60L) * 60_000L;
    /** stdout 完全无输出的兜底：thinking/tool/status 事件都会刷新它。
     *  工具执行期间（如长编译）stdout 可能静默，此时豁免——只有"无工具在跑且完全静默"才判定卡死 */
    private static final long NO_EVENT_IDLE_MS = 120_000L;
    /** 看门狗检查周期 */
    private static final long WATCHDOG_PERIOD_MS = 10_000L;
    /** future.get 相对硬上限的额外宽限，确保看门狗先触发 */
    private static final long FUTURE_GRACE_MS = 60_000L;
    /** 全新启动后的存活确认窗口：覆盖可执行文件缺失/包装脚本失效等“启动即死” */
    private static final long SPAWN_LIVENESS_MS = 300L;
    /** --resume 启动后的存活确认窗口：会话不存在/损坏时 CLI 会立刻退出 */
    private static final long RESUME_LIVENESS_MS = 1500L;
    /**
     * 全新启动即退的重试预算：默认 7 次、指数退避（0.5s/1s/2s/4s/8s/8s ≈ 23.5s），
     * 覆盖 Claude CLI 自更新/npm 重装替换可执行文件的空窗（常见 10–25s）；可用系统属性
     * terminal.spawnMaxAttempts / terminal.spawnRetryBaseMs 调整。
     */
    private static final int DEFAULT_SPAWN_MAX_ATTEMPTS = 7;
    private static final long DEFAULT_SPAWN_RETRY_BASE_MS = 500L;
    private static final long SPAWN_RETRY_MAX_DELAY_MS = 8_000L;
    /** Windows 下解析不到 claude 可执行文件时的可读错误（由 start() 重试循环继续退避重试） */
    static final String UNRESOLVED_CLAUDE_COMMAND_MESSAGE = "找不到 claude 命令（可能正在自动更新，请稍后重试）";

    private static int spawnMaxAttempts() {
        return Math.max(1, Integer.getInteger("terminal.spawnMaxAttempts", DEFAULT_SPAWN_MAX_ATTEMPTS));
    }

    private static long spawnRetryBaseMs() {
        return Math.max(0L, Long.getLong("terminal.spawnRetryBaseMs", DEFAULT_SPAWN_RETRY_BASE_MS));
    }

    private final String sessionKey;   // 会话标识（用于日志）
    private final String workingDir;
    private final String model;
    private final int sandboxLevel;    // 沙箱档位（SandboxPolicy.LEVEL_*），进程启动旗标的一部分
    /** stdin 写入互斥：常规轮次写入 vs 中途注入（steer）——保证 NDJSON 行完整与顺序 */
    private final Object stdinLock = new Object();

    private volatile Process process;
    private volatile BufferedWriter writer;
    private volatile BufferedReader reader;
    private volatile String claudeSessionId;
    /**
     * sessionID 变化回调（②b）— 每当 init 事件给 claudeSessionId 赋新值时触发，让上层把"每轮最新"
     * sessionID 持久化到实例行（--resume 会派生新 id，必须每轮更新而非存一次）。
     * 回调在 reader 协议解析线程上执行，实现方不得阻塞、不得抛异常（本类会吞掉并打 warn）。
     */
    private volatile java.util.function.Consumer<String> sessionIdListener;
    /** 进程崩溃/看门狗重启时用 --resume 接回原会话上下文（-Dterminal.resumeOnRestart=false 关闭；严格恢复模式不受此开关影响） */
    static boolean resumeOnRestart() {
        return Boolean.parseBoolean(System.getProperty("terminal.resumeOnRestart", "true"));
    }
    /** 本次进程启动是否带了 --resume；若进程在收到 init 前就退出，视为恢复失败，下次改为全新会话 */
    private volatile String resumingFrom;
    /**
     * 严格恢复模式（12-23-adhoc-archive「读取存档」）：为 true 时 --resume 启动失败直接抛 IOException，
     * <b>绝不回退全新启动</b>；reader 在 init 前退出也不清空 claudeSessionId（不能静默变成全新会话）。
     */
    private volatile boolean strictResume;
    private volatile boolean initSeen;
    private volatile String detectedModel;
    private volatile boolean alive;
    /** 进程代际：每次 attach 新进程递增；旧 reader 线程只允许操作自己代际的状态/轮次 */
    private volatile long generation;
    private volatile long lastEventTime;
    /** 最近一次启动失败原因（含 stderr 摘要），供上层错误提示复用 */
    private volatile String lastStartFailure = "";

    private Thread readerThread;

    /** 轮次串行化锁 — 同一时刻只有一轮在跑。公平锁：保证排队显示顺序 == 实际消费顺序 */
    private final ReentrantLock turnLock = new ReentrantLock(true);

    /**
     * 排队中的消息快照（10-30-instance-queue-panel）— tryLock 失败时登记，拿到锁即移除。
     * 仅用于前端可视化，不参与调度（调度仍由 turnLock 决定）。
     */
    private final java.util.concurrent.ConcurrentMap<Long, QueuedMsg> pendingQueue = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong queueSeq = new java.util.concurrent.atomic.AtomicLong();

    /** 排队条目：ticket 保序，preview 摘要，enqueuedAt 入队时刻，kind 来源渠道 */
    public record QueuedMsg(long ticket, String preview, String kind, long enqueuedAt) {}

    /** 当前排队快照（旧→新按 ticket 排序），供 REST 轮询 */
    public java.util.List<QueuedMsg> queuedSnapshot() {
        return pendingQueue.values().stream()
                .sorted(java.util.Comparator.comparingLong(QueuedMsg::ticket))
                .toList();
    }

    private static String queuePreview(String msg) {
        if (msg == null) return "";
        String one = msg.strip().replaceAll("\\s+", " ");
        return one.length() > 80 ? one.substring(0, 80) + "…" : one;
    }
    /** 当前活跃轮次（reader 线程路由事件的目标），受 turnLock 保护 */
    private volatile Turn currentTurn;

    /** 轮次活动阶段 — 供实例状态展示（思考中/工具执行/生成回复） */
    public enum ActivityPhase { IDLE, THINKING, TOOL_RUNNING, GENERATING }
    private volatile ActivityPhase activityPhase = ActivityPhase.IDLE;
    private volatile String currentToolName;
    private volatile long lastTurnEndTime;

    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "terminal-watchdog");
        t.setDaemon(true);
        return t;
    });

    public TerminalSession(String sessionKey, String workingDir, String model) {
        this(sessionKey, workingDir, model, SandboxPolicy.LEVEL_FULL);
    }

    /** @param sandboxLevel 沙箱档位（SandboxPolicy.LEVEL_*）——决定 start() 拼哪些权限旗标 */
    public TerminalSession(String sessionKey, String workingDir, String model, int sandboxLevel) {
        this.sessionKey = sessionKey;
        this.workingDir = workingDir != null ? workingDir : "";
        this.model = model != null ? model : "";
        this.sandboxLevel = sandboxLevel;
    }

    public int getSandboxLevel() { return sandboxLevel; }

    /** 严格恢复模式开关（读取存档场景）：true 时 --resume 失败直接抛错、不回退全新会话 */
    public void setStrictResume(boolean strictResume) { this.strictResume = strictResume; }
    public boolean isStrictResume() { return strictResume; }

    /** 额外授权目录（多工作区需求：除 cwd 外的其它仓库，拼成 --add-dir） */
    private List<String> extraDirs = List.of();
    public void setExtraDirs(List<String> dirs) { this.extraDirs = dirs != null ? List.copyOf(dirs) : List.of(); }
    public List<String> getExtraDirs() { return extraDirs; }

    /** 额外环境变量（数字员工会话：身份令牌等）；非员工会话为空，且会主动清掉继承来的令牌变量 */
    private java.util.Map<String, String> extraEnv = java.util.Map.of();
    public void setExtraEnv(java.util.Map<String, String> env) { this.extraEnv = env != null ? java.util.Map.copyOf(env) : java.util.Map.of(); }
    public java.util.Map<String, String> getExtraEnv() { return extraEnv; }

    // ===== 生命周期 =====

    /** 启动 Claude CLI 常驻进程 */
    public synchronized void start() throws IOException {
        if (alive && process != null && process.isAlive()) {
            return;
        }
        alive = false;
        generation++;   // 旧进程 reader 立即失效（start 可能阻塞在存活确认/重试期间，旧 reader 不得回写状态）
        lastStartFailure = "";
        initSeen = false;
        detectedModel = null;

        // 曾经拿到过 session_id（说明是重启而非首次启动）→ 尝试接回上下文，避免崩溃一次就"失忆"。
        // 严格恢复（读取存档）必须尝试 --resume：即使全局关了 terminal.resumeOnRestart 也绝不静默变全新会话。
        boolean resuming = (strictResume || resumeOnRestart()) && claudeSessionId != null && !claudeSessionId.isBlank();
        resumingFrom = resuming ? claudeSessionId : null;

        if (resuming) {
            SpawnResult r = null;
            IOException spawnError = null;
            try {
                r = spawn(resumingFrom, RESUME_LIVENESS_MS);
            } catch (InterruptedIOException ie) {
                throw ie;
            } catch (IOException e) {
                spawnError = e;
            }
            if (r != null && r.process != null) {
                attach(r.process);
                return;
            }
            if (strictResume) {
                // 严格恢复：读不到就报错——绝不静默回退全新会话（否则用户以为恢复了旧上下文，实际是空白会话）
                String reason = spawnError != null
                        ? spawnError.getMessage()
                        : describeStartFailure(r.exitCode, r.stderr);
                String msg = "恢复会话失败（--resume " + resumingFrom + "）：" + reason;
                lastStartFailure = msg;
                log.warn("[Terminal] {}", msg);
                throw spawnError != null ? new IOException(msg, spawnError) : new IOException(msg);
            }
            if (spawnError != null) {
                log.warn("[Terminal] --resume {} 启动失败（{}），改为全新会话", resumingFrom, spawnError.getMessage());
            } else {
                log.warn("[Terminal] --resume {} 启动即退出（{}），改为全新会话",
                        resumingFrom, describeStartFailure(r.exitCode, r.stderr));
            }
            claudeSessionId = null;
            resumingFrom = null;
        }

        // 全新启动同样做存活确认 + 有限指数退避重试：CLI 自更新替换可执行文件时的新进程会“启动即死”
        String lastFailure = "";
        int maxAttempts = spawnMaxAttempts();
        long retryDelay = spawnRetryBaseMs();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                SpawnResult r = spawn(null, SPAWN_LIVENESS_MS);
                if (r.process != null) {
                    attach(r.process);
                    return;
                }
                lastFailure = describeStartFailure(r.exitCode, r.stderr);
                log.warn("[Terminal] 进程启动即退出（第 {}/{} 次尝试）：{}", attempt, maxAttempts, lastFailure);
            } catch (InterruptedIOException ie) {
                throw ie;
            } catch (IOException e) {
                lastFailure = "启动 claude 进程失败: " + e.getMessage();
                log.warn("[Terminal] 进程启动失败（第 {}/{} 次尝试）：{}", attempt, maxAttempts, e.getMessage());
            }
            lastStartFailure = lastFailure;
            if (attempt < maxAttempts) {
                sleepQuietly(retryDelay);
                retryDelay = Math.min(retryDelay <= 0 ? 0 : retryDelay * 2, SPAWN_RETRY_MAX_DELAY_MS);
            }
        }
        throw new IOException(lastFailure.isBlank() ? "Claude 终端进程启动失败" : lastFailure);
    }

    /** 最近一次启动失败原因（无失败时为空串） */
    public String getLastStartFailure() { return lastStartFailure; }

    private record SpawnResult(Process process, int exitCode, String stderr) {}

    /** 按参数拉起一次进程并做短存活确认；启动即退返回 process=null + exit/stderr，存活返回 process */
    private SpawnResult spawn(String resumeId, long livenessMs) throws IOException {
        List<String> command = buildCommand();
        if (resumeId != null) {
            command.add("--resume");
            command.add(resumeId);
            log.info("[Terminal] 重启并恢复会话上下文: --resume {}", resumeId);
        }
        log.info("[Terminal] 启动常驻进程: {}", String.join(" ", command));
        Process proc = launchProcess(command);
        try {
            if (waitForEarlyExit(proc, livenessMs)) {
                return new SpawnResult(null, safeExitValue(proc), drainStderr(proc));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            killDescendants(proc);
            proc.destroyForcibly();
            throw new InterruptedIOException("终端启动被中断");
        }
        return new SpawnResult(proc, -1, "");
    }

    private static boolean waitForEarlyExit(Process proc, long livenessMs) throws InterruptedException {
        if (proc.waitFor(livenessMs, TimeUnit.MILLISECONDS)) return true;
        return !proc.isAlive();
    }

    private static int safeExitValue(Process proc) {
        try { return proc.exitValue(); } catch (Exception e) { return -1; }
    }

    private static String drainStderr(Process proc) {
        try {
            InputStream err = proc.getErrorStream();
            if (err == null) return "";
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            Thread t = new Thread(() -> {
                try { err.transferTo(buf); } catch (Exception ignored) {}
            }, "stderr-drain-" + proc.pid());
            t.setDaemon(true);
            t.start();
            // 进程已退出应立即 EOF；若被孙进程继承句柄占住读端，最多等 200ms 后关流返回已读部分，避免启动路径卡死
            t.join(200);
            if (t.isAlive()) {
                try { err.close(); } catch (Exception ignored) {}
                t.join(50);
            }
            synchronized (buf) { return buf.toString(StandardCharsets.UTF_8).trim(); }
        } catch (Exception e) {
            return "";
        }
    }

    private static String describeStartFailure(int exitCode, String stderr) {
        String detail = excerpt(stderr, 200);
        boolean missingBinary = detail.contains("not recognized")
                || detail.contains("不是内部或外部命令")
                || detail.contains("No such file")
                || detail.contains("cannot find");
        if (missingBinary) {
            return "Claude CLI 暂时不可用（可能正在自动更新，exit=" + exitCode + "）"
                    + (detail.isEmpty() ? "" : "：" + detail);
        }
        return "Claude 终端进程启动后立即退出（exit=" + exitCode + "）"
                + (detail.isEmpty() ? "" : "：" + detail);
    }

    private static String excerpt(String s, int max) {
        if (s == null) return "";
        String one = s.strip().replaceAll("\\s+", " ");
        return one.length() > max ? one.substring(0, max) + "…" : one;
    }

    private static void sleepQuietly(long ms) throws InterruptedIOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("终端启动被中断");
        }
    }

    /** 挂接存活进程的管道与读线程（调用前已通过存活确认；generation 递增使旧进程 reader 失效） */
    private void attach(Process proc) {
        long gen = generation + 1;
        generation = gen;
        process = proc;
        writer = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
        BufferedReader in = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
        reader = in;
        lastEventTime = System.currentTimeMillis();

        alive = true;   // 必须先于 reader 线程置位，否则 readerLoop 首次检查 alive 可能直接退出
        // 长驻管道读必须平台线程（BlockingIoThreads/12-01：JDK21 虚拟线程阻塞 Windows
        // 子进程管道会永久钉死 FJP 载体，11 会话即耗尽调度器 → 机器人全网静默）
        BlockingIoThreads.start("stderr-" + sessionKey, () -> readStderr(proc));
        readerThread = BlockingIoThreads.start("reader-" + sessionKey, () -> readerLoop(proc, in, gen));

        alive = true;
        lastStartFailure = "";
        log.info("[Terminal] 常驻进程已启动: key={}, pid={}", sessionKey, proc.pid());
    }

    /** 构造 ProcessBuilder 并启动进程（包级可见，供测试覆写注入假进程） */
    Process launchProcess(List<String> command) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command);
        if (!workingDir.isBlank()) {
            File dir = new File(workingDir);
            if (dir.isDirectory()) {
                pb.directory(dir);
            }
        }
        pb.redirectErrorStream(false);
        pb.environment().remove(EmployeeTokenService.ENV_TOKEN);
        pb.environment().remove(EmployeeTokenService.ENV_ID);
        for (var e : extraEnv.entrySet()) {
            if ("FEISHU_API_BIN".equals(e.getKey())) {
                String path = pb.environment().getOrDefault("PATH", pb.environment().getOrDefault("Path", ""));
                pb.environment().put("PATH", e.getValue() + File.pathSeparator + path);
            }
            pb.environment().put(e.getKey(), e.getValue());
        }

        // 严格沙箱档（--restricted）会忽略 user/project/local settings 文件（防供应链提权），
        // 网关凭证（ANTHROPIC_AUTH_TOKEN/BASE_URL 等，通常配在 ~/.claude/settings.json 的 env 块）
        // 会随之丢失 → CLI 报 "Invalid API key · Please run /login"。
        // 进程环境变量不受 restricted 影响：这里把 settings 的 env 块显式注入子进程环境兜底（所有档位统一注入）。
        injectClaudeEnv(pb);

        try {
            return pb.start();
        } catch (IOException e) {
            log.error("[Terminal] 进程启动失败: command={}", command, e);
            throw e;
        }
    }

    /** 销毁进程，释放资源。若有活跃轮次则以中止收尾。 */
    public synchronized void destroy() {
        alive = false;
        generation++;   // 使旧 reader 线程失效，避免其 finally 回写会话状态
        Turn t = currentTurn;
        if (t != null && !t.future.isDone()) {
            t.listener.onTurnError("会话已销毁", true);
            t.future.complete(errorResult(t, "会话已销毁", true));
        }
        closeQuietly(writer);
        if (process != null) {
            killDescendants(process);   // Windows 下实际是 cmd.exe → node(claude)，只杀父进程会遗留孤儿
            process.destroy();
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
        watchdog.shutdownNow();
        log.info("[Terminal] 常驻进程已销毁: key={}", sessionKey);
    }

    /**
     * 中途注入（steering）— 把一条 user 消息直接写进<b>正在执行中的轮次</b>：
     * CLI 会在下一个工具边界把它呈给模型，模型当场调整并并入同一个 result 回复。
     * <p>
     * 已实测验证（verify/steer/probe2.py，CLI 2.1.267）：Bash 工具飞行中注入，
     * 注入指令出现在同一轮 result 里——与桌面交互式 Claude 的"排队消息中途送达"行为一致。
     * <p>
     * 不新建轮次、不经过 turnLock（正是为了绕开排队）；与常规写入共用 stdinLock 保证行完整。
     *
     * @return true=已注入进行中轮次；false=无活跃轮次/进程未就绪（调用方应回退排队 sendMessage）
     */
    public boolean steer(String text) {
        if (text == null || text.isBlank()) return false;
        synchronized (stdinLock) {
            Turn t = currentTurn;
            if (!isAlive() || t == null || t.future.isDone() || t.generation != generation) return false;
            try {
                JsonObject msg = new JsonObject();
                msg.addProperty("type", "user");
                msg.addProperty("session_id", "");
                JsonObject messageObj = new JsonObject();
                messageObj.addProperty("role", "user");
                messageObj.addProperty("content", text);
                msg.add("message", messageObj);
                msg.add("parent_tool_use_id", JsonNull.INSTANCE);
                writer.write(msg.toString());
                writer.newLine();
                writer.flush();
                log.info("[Terminal] >> [steer 中途注入] {} ({}字)",
                        text.substring(0, Math.min(80, text.length())), text.length());
                return true;
            } catch (Exception e) {
                log.warn("[Terminal] steer 写入失败（调用方将回退排队）: {}", e.getMessage());
                return false;
            }
        }
    }

    /** 仅中止当前轮次（/new、/stop），不销毁进程。对照 openclaw-lark 的 abortCard 快路径。 */
    public void abortCurrentTurn() {
        Turn t = currentTurn;
        if (t != null && !t.future.isDone()) {
            log.info("[Terminal] 主动中止当前轮次: key={}", sessionKey);
            t.listener.onTurnError("已停止", true);
            t.future.complete(errorResult(t, "已停止", true));
        }
    }

    public boolean isAlive() {
        return alive && process != null && process.isAlive();
    }

    public String getClaudeSessionId() { return claudeSessionId; }

    /**
     * 注册 sessionID 变化监听（②b 持久化用）。init 事件每赋新 session_id 一次即回调一次。
     * 传 null 可解除。回调异常由本类吞掉（见 {@link #fireSessionId}），不影响协议解析线程。
     */
    public void setSessionIdListener(java.util.function.Consumer<String> l) { this.sessionIdListener = l; }

    /** 触发 sessionID 回调：null-safe（无监听器/空 id 直接返回），吞掉并 warn 回调异常，绝不影响协议解析。包级可见供单测 */
    void fireSessionId(String id) {
        java.util.function.Consumer<String> l = sessionIdListener;
        if (l == null || id == null || id.isBlank()) return;
        try { l.accept(id); }
        catch (Exception e) { log.warn("[Terminal] sessionID 持久化回调失败（忽略）: key={}, {}", sessionKey, e.getMessage()); }
    }

    /** 替换一个已死的旧会话对象时，把它的 session_id 交给新对象，start() 会用 --resume 接回上下文 */
    public void inheritSessionId(String id) {
        if (id != null && !id.isBlank() && claudeSessionId == null) claudeSessionId = id;
    }
    public String getWorkingDir() { return workingDir; }
    /** 展示用生效模型：配置为空时回落 CLI init 上报的 detectedModel */
    public String getModel() { return model != null && !model.isBlank() ? model : detectedModel; }

    /** 配置模型（构造参数，null→""）：会话复用/重建比对必须用本方法，不能用 getModel()（空模型会回落 detectedModel） */
    public String getConfiguredModel() { return model != null ? model : ""; }

    // ===== 活动状态（供实例状态服务读取，全部 volatile 无锁） =====

    /** 当前活动阶段：IDLE / THINKING / TOOL_RUNNING / GENERATING */
    public ActivityPhase getActivityPhase() { return activityPhase; }

    /** 正在执行的工具名（TOOL_RUNNING 时非空） */
    public String getCurrentToolName() { return currentToolName; }

    /** 是否有活跃轮次（已写入 stdin、尚未 result） */
    public boolean isTurnActive() {
        Turn t = currentTurn;
        return t != null && !t.future.isDone();
    }

    /** 当前轮次已进行毫秒数（无活跃轮次为 0） */
    public long getTurnElapsedMs() {
        Turn t = currentTurn;
        return isTurnActive() ? System.currentTimeMillis() - t.startTime : 0;
    }

    /** 排队等待的轮次数（turnLock 队列长度） */
    public int getQueuedCount() { return turnLock.getQueueLength(); }

    /** 上一轮结束时间戳（0 = 本进程还没完成过任何轮次） */
    public long getLastTurnEndTime() { return lastTurnEndTime; }

    /** stdout 最后一次有输出的时间戳（看门狗同源数据） */
    public long getLastEventTime() { return lastEventTime; }

    // ===== 消息发送 =====

    /**
     * 图片附件 — base64 + mediaType，随 user 消息的 content 数组发给 CLI。
     * 实测 stream-json 输入原生支持 Anthropic image content block（网关视觉模型直接读取）。
     */
    public static class ImageAttachment {
        public final String mediaType;   // image/png, image/jpeg, image/gif, image/webp
        public final String base64Data;

        public ImageAttachment(String mediaType, String base64Data) {
            this.mediaType = mediaType;
            this.base64Data = base64Data;
        }
    }

    /**
     * 向常驻进程发送消息并等待本轮完成（阻塞至 result 事件）。
     * 流式增量、工具步骤、终局都通过 {@code listener} 回调推送。
     * 同一会话的多轮消息串行化：上一轮未完成时，本轮先触发 {@link TurnListener#onQueued()} 再排队等待。
     *
     * @return 本轮最终文本（出错时以 ❌/⏰ 前缀）
     */
    public String sendMessage(String message, TurnListener listener) {
        return sendMessage(message, null, listener);
    }

    /**
     * 带图片附件的消息发送 — content 变成 [text块, image块...] 数组（Anthropic 消息格式）。
     */
    public String sendMessage(String message, List<ImageAttachment> images, TurnListener listener) {
        return sendMessage(message, images, listener, "其他");
    }

    /** sourceKind: 排队面板显示的消息来源标签（飞书/工作台/A2A/其他） */
    public String sendMessage(String message, List<ImageAttachment> images, TurnListener listener, String sourceKind) {
        if (listener == null) listener = new NullTurnListener();

        // 排队提示：若锁被占用说明上一轮还在跑；登记进可枚举队列供前端展示（拿到锁即摘除=消费）
        Long qTicket = null;
        if (!turnLock.tryLock()) {
            qTicket = queueSeq.incrementAndGet();
            pendingQueue.put(qTicket, new QueuedMsg(qTicket, queuePreview(message), sourceKind, System.currentTimeMillis()));
            listener.onQueued();
            turnLock.lock();
        }
        if (qTicket != null) pendingQueue.remove(qTicket);
        try {
            if (!isAlive()) {
                try {
                    log.info("[Terminal] 进程已死，重启中...");
                    start();
                } catch (IOException e) {
                    listener.onTurnError("无法重启终端: " + e.getMessage(), false);
                    return "❌ 无法重启终端: " + e.getMessage();
                }
            }

            // 组装 NDJSON user 消息（有图片时 content 为块数组）；统一注入 CLI 登录卡点规则（全功能生效）
            final String json;
            try {
                json = buildUserMessageJson(CliLoginGuard.appendTo(message), images);
            } catch (Exception e) {
                log.error("[Terminal] 组装消息失败", e);
                String reply = "❌ 发送失败: " + e.getMessage();
                listener.onTurnError(reply, false);
                return reply;
            }
            log.info("[Terminal] >> {} ({}字, 图片{}张)",
                    json.substring(0, Math.min(200, json.length())), message != null ? message.length() : 0,
                    images != null ? images.size() : 0);

            // 最多 2 次尝试：首次空闲超时（无输出/无工具步骤）且尚未重试过 → 静默重发同一消息一次
            for (int attempt = 0; attempt < 2; attempt++) {
                final Turn turn = new Turn(listener);
                turn.allowIdleRetry = (attempt == 0);
                turn.generation = generation;

                // turn 装配 + stdin 写入 与 steer() 的检查+写入 用同一把锁互斥，保证消息顺序
                Exception writeFailure = attemptWrite(turn, json, attempt == 0);
                if (writeFailure instanceof IOException) {
                    // 进程恰在写前退出（如 CLI 自更新/外部强杀）：重启终端并重试写入一次，本轮消息不丢
                    log.warn("[Terminal] 写入 stdin 失败（{}），重启终端后重试一次: key={}",
                            writeFailure.getMessage(), sessionKey);
                    currentTurn = null;
                    activityPhase = ActivityPhase.IDLE;
                    currentToolName = null;
                    restartProcess();
                    if (isAlive()) {
                        synchronized (turn) { turn.generation = generation; }
                        log.info("[Terminal] 终端已重启，重发本轮消息: key={}", sessionKey);
                        writeFailure = attemptWrite(turn, json, false);   // onTurnStart 只在首轮触发一次
                        if (writeFailure != null) {
                            log.error("[Terminal] 重试写入 stdin 失败", writeFailure);
                        }
                    }
                }
                if (writeFailure != null) {
                    currentTurn = null;
                    activityPhase = ActivityPhase.IDLE;
                    currentToolName = null;
                    lastTurnEndTime = System.currentTimeMillis();
                    String reply;
                    if (writeFailure instanceof IOException) {
                        if (!isAlive() && lastStartFailure != null && !lastStartFailure.isBlank()) {
                            reply = "❌ 终端重启失败：" + lastStartFailure;
                        } else {
                            reply = "❌ 终端进程已断开，请重试";
                        }
                    } else {
                        log.error("[Terminal] 写入 stdin 失败", writeFailure);
                        reply = "❌ 发送失败: " + writeFailure.getMessage();
                    }
                    listener.onTurnError(reply, false);
                    return reply;
                }

                // 看门狗：仅兜底进程卡死/失控，不参与正常完成判定
                ScheduledFuture<?> wd = watchdog.scheduleAtFixedRate(
                        () -> checkWatchdog(turn), WATCHDOG_PERIOD_MS, WATCHDOG_PERIOD_MS, TimeUnit.MILLISECONDS);

                TurnResult result;
                try {
                    result = turn.future.get(HARD_TURN_TIMEOUT_MS + FUTURE_GRACE_MS, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    log.error("[Terminal] future 等待超时（看门狗应已先触发）: key={}", sessionKey);
                    listener.onTurnError("⏰ Claude 响应超时", false);
                    restartProcess();
                    return "⏰ Claude 响应超时，已重启终端，请重试";
                } catch (Exception e) {
                    log.error("[Terminal] 等待回复失败", e);
                    listener.onTurnError("等待回复失败: " + e.getMessage(), false);
                    return "❌ 等待回复失败: " + e.getMessage();
                } finally {
                    wd.cancel(false);
                    currentTurn = null;
                    activityPhase = ActivityPhase.IDLE;
                    currentToolName = null;
                    lastTurnEndTime = System.currentTimeMillis();
                }

                if (attempt == 0 && result.idleTimeout) {
                    // 首次空闲超时且本轮尚无正文输出/工具步骤：看门狗已重启终端，
                    // 静默重发同一消息一次（不重复 onTurnStart、不回调 onTurnError）
                    log.warn("[Terminal] 空闲超时，重启后自动重发本轮: key={}", sessionKey);
                    continue;
                }
                return result.isError || result.aborted
                        ? (result.text != null && !result.text.isBlank() ? result.text : "❌ 本轮未成功")
                        : result.text;
            }
            return "⏰ Claude 无响应，已重启终端，请重试";
        } finally {
            turnLock.unlock();
        }
    }

    /** 组装 stream-json user NDJSON 行（有图片时 content 为块数组） */
    private static String buildUserMessageJson(String message, List<ImageAttachment> images) {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "user");
        msg.addProperty("session_id", "");
        JsonObject messageObj = new JsonObject();
        messageObj.addProperty("role", "user");
        if (images == null || images.isEmpty()) {
            messageObj.addProperty("content", message);
        } else {
            JsonArray content = new JsonArray();
            if (message != null && !message.isBlank()) {
                JsonObject textBlock = new JsonObject();
                textBlock.addProperty("type", "text");
                textBlock.addProperty("text", message);
                content.add(textBlock);
            }
            for (ImageAttachment img : images) {
                JsonObject imageBlock = new JsonObject();
                imageBlock.addProperty("type", "image");
                JsonObject source = new JsonObject();
                source.addProperty("type", "base64");
                source.addProperty("media_type", img.mediaType);
                source.addProperty("data", img.base64Data);
                imageBlock.add("source", source);
                content.add(imageBlock);
            }
            messageObj.add("content", content);
        }
        msg.add("message", messageObj);
        msg.add("parent_tool_use_id", JsonNull.INSTANCE);
        return msg.toString();
    }

    /**
     * 在 stdinLock + turn.writePending 保护下写入一轮消息。
     * writePending 让 reader 线程在进程恰好死亡时等待写入结果：写成功才允许它收尾本轮；
     * 写失败则作废本轮（turn.generation=-1），避免旧 reader 把重试中的新进程轮次提前终结。
     */
    private Exception attemptWrite(Turn turn, String json, boolean notifyStart) {
        synchronized (turn) { turn.writePending = true; }
        Exception failure = null;
        synchronized (stdinLock) {
            currentTurn = turn;
            activityPhase = ActivityPhase.THINKING;
            currentToolName = null;
            // 新一轮派发即重置看门狗计时基准：常驻进程空闲 > NO_EVENT_IDLE_MS 后 lastEventTime 是上一轮的旧值，
            // 不重置会导致本轮第一次看门狗检查（发消息后 ≤10s）就误判「stdout 静默 120s」并强杀健康进程。
            lastEventTime = System.currentTimeMillis();
            try {
                if (notifyStart) turn.listener.onTurnStart();
                writer.write(json);
                writer.newLine();
                writer.flush();
            } catch (Exception e) {
                failure = e;
            }
            synchronized (turn) {
                if (failure != null) turn.generation = -1;
                turn.writePending = false;
                turn.notifyAll();
            }
        }
        return failure;
    }

    // ===== 内部：构建启动命令 =====

    /**
     * 把 ~/.claude/settings.json 的 env 块注入 CLI 子进程环境。
     * <p>
     * 背景：--restricted（严格沙箱档）忽略 settings 文件，而本网关的认证恰好配置在
     * settings 的 env 块里（ANTHROPIC_AUTH_TOKEN/ANTHROPIC_BASE_URL/...），不注入则严格档必然认证失败。
     * 规则：已存在的进程环境变量优先（putIfAbsent 不覆盖 OS 级配置）；文件缺失/解析失败静默跳过；
     * 只记数量不打值（凭证不落日志）。
     */
    private static void injectClaudeEnv(ProcessBuilder pb) {
        try {
            // 配置目录：优先 CLAUDE_CONFIG_DIR 环境变量（用户可能已把配置转移，如 Z:\YIXI\claude\config），
            // 回退 ~/.claude/settings.json（老位置）
            java.nio.file.Path home = java.nio.file.Path.of(System.getProperty("user.home"), ".claude", "settings.json");
            String cfgDir = System.getenv("CLAUDE_CONFIG_DIR");
            java.nio.file.Path settings = (cfgDir != null && !cfgDir.isBlank())
                    ? java.nio.file.Path.of(cfgDir, "settings.json")
                    : home;
            if (!java.nio.file.Files.exists(settings)) {
                if (settings.equals(home) || !java.nio.file.Files.exists(home)) return;
                settings = home;   // CLAUDE_CONFIG_DIR 指向的目录没有 settings.json → 回退老位置
            }
            String json = java.nio.file.Files.readString(settings, java.nio.charset.StandardCharsets.UTF_8);
            com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
            if (!root.has("env") || !root.get("env").isJsonObject()) return;
            int n = 0;
            for (var e : root.getAsJsonObject("env").entrySet()) {
                if (e.getValue().isJsonPrimitive()
                        && pb.environment().putIfAbsent(e.getKey(), e.getValue().getAsString()) == null) {
                    n++;
                }
            }
            if (n > 0) {
                log.info("[Terminal] 已注入 {} 的 env 块 {} 个环境变量到 CLI 进程（值不落日志）", settings, n);
            }
        } catch (Exception ex) {
            log.warn("[Terminal] settings.json env 注入失败（CLI 将按自身认证逻辑运行）: {}", ex.getMessage());
        }
    }

    List<String> buildCommand() throws IOException {
        List<String> cmd = new ArrayList<>();
        boolean windows = isWindows();
        String resolved = resolveCommand("claude");
        if (windows && resolved == null) {
            // Windows 下绝不把裸 "claude" 交给 ProcessBuilder（CreateProcess error=2 不可读且无法区分更新窗口），
            // 抛出可读 IOException（含“自动更新”提示）由 start() 重试循环继续退避重试。
            log.warn("[Terminal] {}", UNRESOLVED_CLAUDE_COMMAND_MESSAGE);
            throw new IOException(UNRESOLVED_CLAUDE_COMMAND_MESSAGE);
        }

        if (windows && resolved != null
                && (resolved.endsWith(".cmd") || resolved.endsWith(".bat"))) {
            cmd.add("cmd.exe");
            cmd.add("/c");
            cmd.add(resolved);
            log.info("[Terminal] 使用 cmd.exe 运行: {}", resolved);
        } else {
            cmd.add(resolved != null ? resolved : "claude");
        }

        cmd.add("-p");
        cmd.add("--input-format");  cmd.add("stream-json");
        cmd.add("--output-format"); cmd.add("stream-json");
        cmd.add("--include-partial-messages");   // ★ token 级增量流（text_delta / thinking_delta）
        cmd.add("--verbose");
        // 权限旗标按沙箱档位拼装（L1 策略沙箱，旗标组合经真实 CLI 实测验证）：
        // 0=全权限 bypassPermissions（现状默认）；1=宽松（白名单+自动拒绝）；2=严格（--restricted 结构圈禁）。
        // 详见 SandboxPolicy 与 docs/沙箱方案与威胁模型.md。
        SandboxPolicy.appendFlags(cmd, sandboxLevel);
        for (String d : extraDirs) {
            if (d != null && !d.isBlank()) { cmd.add("--add-dir"); cmd.add(d); }
        }
        if (!model.isBlank()) {
            cmd.add("--model");
            // 网关 1M 上下文标记：裸模型名统一补 [1m] 后缀（兼容库中已存的旧配置）
            cmd.add(model.endsWith("[1m]") ? model : model + "[1m]");
        }
        return cmd;
    }

    /** 当前是否 Windows（包级可见，供测试覆写模拟 Windows 行为） */
    boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 解析命令绝对路径；Windows 下找不到返回 null（非 Windows 原样返回命令名） */
    String resolveCommand(String command) {
        boolean windows = isWindows();
        String path = System.getenv("PATH");
        List<String> fallbackDirs = windows ? windowsNpmFallbackDirs() : List.of();
        String resolved = resolveCommandIn(command, path, fallbackDirs, windows);
        if (windows && resolved != null) {
            log.info("[Terminal] 解析命令路径: {} -> {}", command, resolved);
        }
        return resolved;
    }

    /**
     * 纯查找逻辑（可单测）：Windows 下依次扫描 PATH 目录与回退目录（全局 npm 目录），
     * 扩展名 .exe/.cmd/.bat；都找不到返回 null。非 Windows 原样返回命令名。
     */
    static String resolveCommandIn(String command, String pathEnv, List<String> fallbackDirs, boolean windows) {
        if (!windows) return command;
        java.util.Set<String> dirs = new java.util.LinkedHashSet<>();
        if (pathEnv != null) {
            for (String dir : pathEnv.split(";")) {
                if (!dir.isBlank()) dirs.add(dir);
            }
        }
        if (fallbackDirs != null) {
            for (String dir : fallbackDirs) {
                if (dir != null && !dir.isBlank()) dirs.add(dir);
            }
        }
        for (String dir : dirs) {
            for (String ext : new String[]{".exe", ".cmd", ".bat"}) {
                File f = new File(dir, command + ext);
                if (f.exists()) {
                    return f.getAbsolutePath();
                }
            }
        }
        return null;
    }

    /** 全局 npm 常见安装目录（PATH 遗漏时兜底）：%APPDATA%\npm、%USERPROFILE%\AppData\Roaming\npm、%LOCALAPPDATA%\npm */
    static List<String> windowsNpmFallbackDirs() {
        List<String> dirs = new ArrayList<>();
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            dirs.add(appData + File.separator + "npm");
        }
        String userProfile = System.getenv("USERPROFILE");
        if (userProfile != null && !userProfile.isBlank()) {
            dirs.add(userProfile + File.separator + "AppData" + File.separator + "Roaming" + File.separator + "npm");
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            dirs.add(localAppData + File.separator + "npm");
        }
        return dirs;
    }

    // ===== 内部：stdout 事件读取循环 =====

    /** 强杀整棵子进程树（claude 会再起 node / bash 工具子进程，父进程退出不会带走它们） */
    static void killDescendants(Process p) {
        try {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {}
    }

    private void readerLoop(Process proc, BufferedReader in, long gen) {
        try {
            String line;
            // 阻塞 readLine 跑在每会话独占的平台守护线程上（12-01 起，见 BlockingIoThreads；
            // "独占读流、不用 commonPool"的本意不变——变的只是线程载体模型）
            while (alive && generation == gen && process == proc && proc.isAlive() && (line = in.readLine()) != null) {
                // readLine 返回后再核对代际：旧进程退出前的最后一行不得投递给新进程的轮次
                if (generation != gen || !alive) break;
                line = line.trim();
                if (line.isEmpty()) continue;

                lastEventTime = System.currentTimeMillis();   // 任何输出都刷新看门狗

                // 高频噪声：thinking_tokens 计数、task_progress 只刷新时间不打日志
                // stream_event（--include-partial-messages 的 token 级增量）每个 token 一行：
                // 以前逐行 INFO → 控制台 + SseLogAppender（同步、加锁、逐个 SSE 客户端网络写）
                // 全部跑在本 reader 线程上，日志页开着时直接拖慢 stdout 消费 → CLI 输出反压，整轮变慢。
                boolean noisy = line.contains("\"type\":\"stream_event\"")
                        || line.contains("\"thinking_tokens\"") || line.contains("\"task_progress\"");
                if (!noisy) {
                    log.info("[Terminal] << {}", line.substring(0, Math.min(400, line.length())));
                }

                try {
                    processEvent(JsonParser.parseString(line).getAsJsonObject(), gen);
                } catch (Exception e) {
                    log.debug("[Terminal] [非JSON] {}", line.substring(0, Math.min(200, line.length())));
                }
            }
        } catch (IOException e) {
            log.info("[Terminal] reader 读取结束: {}", e.getMessage());
        } finally {
            // 只有"当前代际"的 reader 线程才能改写会话状态：旧进程 reader 晚退出时不得清掉新进程的 alive/currentTurn
            boolean current;
            synchronized (this) {
                current = (gen == generation);
                if (current) {
                    alive = false;
                    if (resumingFrom != null && !initSeen) {
                        if (strictResume) {
                            log.warn("[Terminal] --resume {} 失败（进程在 init 前退出），严格恢复模式保留 sessionID",
                                    resumingFrom);
                        } else {
                            log.warn("[Terminal] --resume {} 失败（进程在 init 前退出），下次启动改为全新会话", resumingFrom);
                            claudeSessionId = null;
                        }
                    }
                }
            }
            if (current) {
                // 进程退出：未完成轮次以错误收尾（不阻塞 future）；若该轮次正在写 stdin/等待写入结论，先等写入结果
                Turn t = currentTurn;
                if (t != null) {
                    boolean complete = false;
                    synchronized (t) {
                        while (t.writePending) {
                            try { t.wait(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                        }
                        if (!t.future.isDone() && t.generation == gen) complete = true;
                    }
                    if (complete) {
                        String partial = t.answerText.toString();
                        log.info("[Terminal] 进程退出，收尾未完成轮次 ({}字)", partial.length());
                        t.listener.onTurnError("终端进程意外退出", false);
                        t.future.complete(errorResult(t, partial.isBlank() ? "⚠️ 终端进程意外退出" : partial, false));
                    }
                }
            }
            log.info("[Terminal] reader 线程退出: key={}", sessionKey);
        }
    }

    private void processEvent(JsonObject event) {
        processEvent(event, generation);
    }

    private void processEvent(JsonObject event, long gen) {
        if (gen != generation) return;
        String type = event.has("type") ? event.get("type").getAsString() : "";
        String subtype = event.has("subtype") ? event.get("subtype").getAsString() : "";
        boolean isSubAgent = event.has("parent_tool_use_id") && !event.get("parent_tool_use_id").isJsonNull();

        switch (type) {
            case "system" -> handleSystem(event, subtype, gen);
            case "stream_event" -> { if (!isSubAgent) handleStreamEvent(event); }
            case "assistant" -> { if (!isSubAgent) handleAssistant(event); }
            case "user" -> handleUser(event);   // tool_result 反馈（含子 Agent 的，用 tool_use_id 匹配）
            case "result" -> handleResult(event);
            case "control_response" -> log.debug("[Terminal] [control_response] {}", subtype);
            default -> log.debug("[Terminal] [{}]", type);
        }
    }

    private void handleSystem(JsonObject event, String subtype, long gen) {
        if (gen != generation) return;
        switch (subtype) {
            case "init" -> {
                initSeen = true;
                if (event.has("session_id")) {
                    claudeSessionId = event.get("session_id").getAsString();
                    fireSessionId(claudeSessionId);   // ②b 每轮最新 sessionID → 上层持久化（--resume 会派生新 id）
                }
                if (event.has("model") && !event.get("model").isJsonNull()) detectedModel = event.get("model").getAsString();
                log.info("[Terminal] [init] session_id={}, model={}", claudeSessionId, detectedModel);
            }
            case "task_started", "task_updated", "task_notification" ->
                log.debug("[Terminal] [task:{}] {}", subtype, event.has("status") ? event.get("status").getAsString() : "");
            case "thinking_tokens", "status", "hook_started", "hook_response" -> { /* 忽略 */ }
            default -> log.debug("[Terminal] [system:{}] {}", subtype, event);
        }
    }

    /** stream_event 携带原始 Anthropic 流事件；只取主 Agent 的 text_delta / thinking_delta。 */
    private void handleStreamEvent(JsonObject event) {
        Turn turn = currentTurn;
        if (turn == null || !event.has("event") || turn.generation != generation) return;
        JsonObject inner = event.getAsJsonObject("event");
        String innerType = inner.has("type") ? inner.get("type").getAsString() : "";
        if (!"content_block_delta".equals(innerType) || !inner.has("delta")) return;

        JsonObject delta = inner.getAsJsonObject("delta");
        String dType = delta.has("type") ? delta.get("type").getAsString() : "";
        long now = System.currentTimeMillis();

        if ("text_delta".equals(dType) && delta.has("text")) {
            String text = delta.get("text").getAsString();
            if (text.isEmpty()) return;
            if (turn.thinkingStartMs > 0 && turn.thinkingEndMs == 0) turn.thinkingEndMs = now;  // 思考结束
            turn.answerText.append(text);
            activityPhase = ActivityPhase.GENERATING;
            turn.listener.onTextDelta(text);
        } else if ("thinking_delta".equals(dType) && delta.has("thinking")) {
            String th = delta.get("thinking").getAsString();
            if (th.isEmpty()) return;
            if (turn.thinkingStartMs == 0) turn.thinkingStartMs = now;
            turn.thinkingText.append(th);
            if (activityPhase != ActivityPhase.TOOL_RUNNING) activityPhase = ActivityPhase.THINKING;
            turn.listener.onThinkingDelta(th);
        }
        // input_json_delta / signature_delta 忽略
    }

    /** assistant 完整块 — 只用于提取主 Agent 的 tool_use 步骤（文本增量已由 stream_event 处理）。 */
    private void handleAssistant(JsonObject event) {
        Turn turn = currentTurn;
        if (turn == null || !event.has("message") || turn.generation != generation) return;
        JsonObject msg = event.getAsJsonObject("message");
        if (!msg.has("content")) return;
        for (JsonElement item : msg.getAsJsonArray("content")) {
            if (!item.isJsonObject()) continue;
            JsonObject obj = item.getAsJsonObject();
            String ct = obj.has("type") ? obj.get("type").getAsString() : "";
            if ("tool_use".equals(ct)) {
                String id = obj.has("id") ? obj.get("id").getAsString() : ("anon-" + System.nanoTime());
                String name = obj.has("name") ? obj.get("name").getAsString() : "?";
                String detail = extractToolDetail(name, obj.has("input") ? obj.getAsJsonObject("input") : null);
                ToolStep step = new ToolStep(id, name, detail, "Task".equalsIgnoreCase(name));
                if (SupplierProbeEvidence.isExecutionTool(name, obj.has("input") ? obj.get("input") : null)) {
                    step.evidenceInput = SupplierProbeEvidence.capture(obj.get("input"));
                }
                turn.toolSteps.add(step);
                turn.stepsById.put(id, step);
                activityPhase = ActivityPhase.TOOL_RUNNING;
                currentToolName = name;
                log.info("[Terminal] [tool_use] {} {}", name, detail);
                turn.listener.onToolStart(step);
            }
        }
    }

    /** user 事件的 tool_result — 按 tool_use_id 匹配步骤并标记完成/失败。 */
    private void handleUser(JsonObject event) {
        Turn turn = currentTurn;
        if (turn == null || !event.has("message") || turn.generation != generation) return;
        JsonObject msg = event.getAsJsonObject("message");
        if (!msg.has("content") || !msg.get("content").isJsonArray()) return;
        for (JsonElement item : msg.getAsJsonArray("content")) {
            if (!item.isJsonObject()) continue;
            JsonObject obj = item.getAsJsonObject();
            if (!"tool_result".equals(obj.has("type") ? obj.get("type").getAsString() : "")) continue;
            String toolUseId = obj.has("tool_use_id") ? obj.get("tool_use_id").getAsString() : null;
            if (toolUseId == null) continue;
            ToolStep step = turn.stepsById.get(toolUseId);
            if (step == null || step.status != ToolStep.Status.RUNNING) continue;
            boolean isError = obj.has("is_error") && obj.get("is_error").getAsBoolean();
            if (step.evidenceInput != null) step.evidenceOutput = SupplierProbeEvidence.capture(obj.get("content"));
            step.markEnd(isError ? ToolStep.Status.ERROR : ToolStep.Status.SUCCESS);
            turn.listener.onToolEnd(step);
            // 所有工具都结束了 → 回到"等模型下一步动作"的思考态
            String stillRunning = turn.toolSteps.stream()
                    .filter(s -> s.status == ToolStep.Status.RUNNING)
                    .map(s -> s.name).findFirst().orElse(null);
            if (stillRunning == null) {
                activityPhase = ActivityPhase.THINKING;
                currentToolName = null;
            } else {
                currentToolName = stillRunning;
            }
        }
    }

    /** result 事件 = 本轮终局（确定性完成信号，零等待）。每轮恰好一个。 */
    private void handleResult(JsonObject event) {
        Turn turn = currentTurn;
        if (turn == null || turn.future.isDone() || turn.generation != generation) {
            log.warn("[Terminal] 收到 result 但无活跃轮次（或已完成），忽略");
            return;
        }

        boolean isError = event.has("is_error") && event.get("is_error").getAsBoolean();
        String resultText = event.has("result") && !event.get("result").isJsonNull()
                ? event.get("result").getAsString() : "";
        String finalText = resultText.isBlank() ? turn.answerText.toString() : resultText;

        TurnResult r = new TurnResult(finalText, isError);
        r.thinkingText = turn.thinkingText.toString();
        r.thinkingMs = (turn.thinkingStartMs > 0)
                ? ((turn.thinkingEndMs > 0 ? turn.thinkingEndMs : System.currentTimeMillis()) - turn.thinkingStartMs)
                : 0;
        r.toolSteps.addAll(turn.toolSteps);
        r.toolElapsedMs = computeToolElapsed(turn.toolSteps);
        r.model = getModel() != null ? getModel() : "";

        // result 事件携带的 metrics
        if (event.has("duration_ms") && !event.get("duration_ms").isJsonNull()) {
            r.durationMs = event.get("duration_ms").getAsLong();
        } else {
            r.durationMs = System.currentTimeMillis() - turn.startTime;
        }
        if (event.has("total_cost_usd") && !event.get("total_cost_usd").isJsonNull()) {
            r.costUsd = event.get("total_cost_usd").getAsDouble();
        }
        if (event.has("usage") && event.get("usage").isJsonObject()) {
            JsonObject u = event.getAsJsonObject("usage");
            r.inputTokens = optLong(u, "input_tokens");
            r.outputTokens = optLong(u, "output_tokens");
            r.cacheReadTokens = optLong(u, "cache_read_input_tokens");
            r.cacheWriteTokens = optLong(u, "cache_creation_input_tokens");
        }
        if ((r.model == null || r.model.isBlank()) && event.has("modelUsage") && event.get("modelUsage").isJsonObject()) {
            var keys = event.getAsJsonObject("modelUsage").keySet();
            if (!keys.isEmpty()) r.model = keys.iterator().next();
        }

        log.info("[Terminal] [result] 完成: isError={}, {}字, {}ms, tools={}",
                isError, finalText.length(), r.durationMs, r.toolSteps.size());

        try { turn.listener.onResultAvailable(r); }
        catch (RuntimeException ex) { log.warn("[Terminal] result observer failed", ex); }
        turn.future.complete(r);          // 先 complete，解锁 sendMessage 等待线程
        turn.listener.onTurnComplete(r);  // 再回调收尾卡片
    }

    // ===== 内部：看门狗（仅兜底进程卡死/失控） =====

    private void checkWatchdog(Turn turn) {
        checkWatchdog(turn, System.currentTimeMillis());
    }

    /** 包级可见（now 可注入供单测验证边界）：看门狗检查本体 */
    void checkWatchdog(Turn turn, long now) {
        if (turn.future.isDone()) return;

        if (now - turn.startTime > HARD_TURN_TIMEOUT_MS) {
            log.error("[Terminal] 硬上限超时 ({}min)，强制终止并重启进程", HARD_TURN_TIMEOUT_MS / 60_000);
            turn.listener.onTurnError("⏰ Claude 处理超时（" + HARD_TURN_TIMEOUT_MS / 60_000 + "分钟）", false);
            turn.future.complete(errorResult(turn, "⏰ Claude 处理超时，请重试", false));
            restartProcess();
            return;
        }
        // 工具执行期间 stdout 可能长时间静默（编译/测试/长命令），豁免空闲判定防误杀
        boolean toolRunning = false;
        for (ToolStep s : turn.toolSteps) {
            if (s.status == ToolStep.Status.RUNNING) { toolRunning = true; break; }
        }
        // 空闲判定基准必须同时包含本轮开始时间：上一轮遗留的旧 lastEventTime 绝不允许误杀本轮
        long lastActivity = Math.max(lastEventTime, turn.startTime);
        if (!toolRunning && now - lastActivity > NO_EVENT_IDLE_MS) {
            String partial = turn.answerText.toString();
            if (turn.allowIdleRetry && partial.isBlank() && turn.toolSteps.isEmpty()) {
                // 首次空闲超时且本轮尚无正文输出、无工具步骤：不向用户报错，重启终端后由 sendMessage 静默重发一次
                log.warn("[Terminal] stdout 静默 {}s 且无工具在执行（本轮无输出），空闲超时，重启后自动重发本轮: key={}",
                        NO_EVENT_IDLE_MS / 1000, sessionKey);
                restartProcess();   // 必须在 future.complete 之前，确保 sendMessage 被唤醒时新进程已启动
                TurnResult retry = errorResult(turn, "⏰ Claude 无响应，重启后自动重发本轮", false);
                retry.idleTimeout = true;
                turn.future.complete(retry);
            } else {
                log.error("[Terminal] stdout 静默 {}s 且无工具在执行，判定进程卡死，终止并重启", NO_EVENT_IDLE_MS / 1000);
                turn.listener.onTurnError("⏰ Claude 无响应，可能进程卡住", false);
                restartProcess();   // 先重启再完成 future，避免 sendMessage 醒来时新进程尚未启动
                turn.future.complete(errorResult(turn,
                        partial.isBlank() ? "⏰ Claude 无响应，已重启终端，请重试" : partial, false));
            }
        } else if (toolRunning && now - lastActivity > NO_EVENT_IDLE_MS) {
            log.debug("[Terminal] stdout 静默但有工具在执行，豁免空闲判定");
        }
    }

    private synchronized void restartProcess() {
        log.info("[Terminal] 重启进程: key={}", sessionKey);
        alive = false;
        generation++;   // 旧进程 reader 立即失效
        closeQuietly(writer);
        // 不能从其他线程 close BufferedReader：reader 线程阻塞在 readLine 时持有内部锁，close 会死等；
        // destroyForcibly 关闭子进程管道后 readLine 自然 EOF/IOException 退出
        if (process != null) {
            killDescendants(process);
            process.destroyForcibly();
            try { process.waitFor(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        try {
            start();
        } catch (IOException e) {
            log.error("[Terminal] 重启失败: key={}", sessionKey, e);
        }
    }

    // ===== 工具方法 =====

    private TurnResult errorResult(Turn turn, String text, boolean aborted) {
        TurnResult r = new TurnResult(text, !aborted);
        r.aborted = aborted;
        r.thinkingText = turn.thinkingText.toString();
        r.toolSteps.addAll(turn.toolSteps);
        r.toolElapsedMs = computeToolElapsed(turn.toolSteps);
        r.durationMs = System.currentTimeMillis() - turn.startTime;
        r.model = getModel() != null ? getModel() : "";
        return r;
    }

    private static long computeToolElapsed(List<ToolStep> steps) {
        if (steps.isEmpty()) return 0;
        long min = Long.MAX_VALUE, max = 0;
        for (ToolStep s : steps) {
            min = Math.min(min, s.startMs);
            long end = s.endMs > 0 ? s.endMs : System.currentTimeMillis();
            max = Math.max(max, end);
        }
        return min == Long.MAX_VALUE ? 0 : Math.max(0, max - min);
    }

    private static long optLong(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsLong() : -1;
    }

    /** 从 tool_use 的 input 提取一行摘要（命令/路径/查询等，脱敏截断）。 */
    private static String extractToolDetail(String toolName, JsonObject input) {
        if (input == null) return "";
        String n = toolName == null ? "" : toolName.toLowerCase();
        String raw = null;
        switch (n) {
            case "bash", "exec" -> raw = firstPresent(input, "command", "description");
            case "read", "edit", "write", "multiedit", "notebookedit" -> raw = firstPresent(input, "file_path", "path", "notebook_path");
            case "grep" -> raw = firstPresent(input, "pattern");
            case "glob" -> raw = firstPresent(input, "pattern");
            case "websearch", "web_search" -> raw = firstPresent(input, "query", "q");
            case "webfetch", "web_fetch" -> raw = firstPresent(input, "url");
            case "task", "agent" -> raw = firstPresent(input, "description", "prompt", "task");
            default -> raw = firstPresent(input, "description", "path", "command", "query");
        }
        if (raw == null) return "";
        raw = raw.replaceAll("\\s+", " ").trim();
        return raw.length() > 100 ? raw.substring(0, 100) + "…" : raw;
    }

    private static String firstPresent(JsonObject o, String... keys) {
        for (String k : keys) {
            if (o.has(k) && !o.get(k).isJsonNull()) {
                JsonElement e = o.get(k);
                return e.isJsonPrimitive() ? e.getAsString() : e.toString();
            }
        }
        return null;
    }

    private void readStderr(Process proc) {
        if (proc == null) return;
        try (BufferedReader errReader = new BufferedReader(
                new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = errReader.readLine()) != null) {
                log.info("[Terminal] stderr: {}", line);
            }
        } catch (IOException ignored) {}
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) { try { c.close(); } catch (IOException ignored) {} }
    }

    // ===== 内部数据结构 =====

    /** 一轮对话的状态容器 — 每条用户消息一个，reader 线程按此路由事件。 */
    private static class Turn {
        final TurnListener listener;
        final CompletableFuture<TurnResult> future = new CompletableFuture<>();
        final StringBuilder answerText = new StringBuilder();
        final StringBuilder thinkingText = new StringBuilder();
        final List<ToolStep> toolSteps = new ArrayList<>();
        final ConcurrentMap<String, ToolStep> stepsById = new ConcurrentHashMap<>();
        final long startTime = System.currentTimeMillis();
        volatile long thinkingStartMs;
        volatile long thinkingEndMs;
        /** 产生该轮次的进程代际；跨重启重试时更新为重启后的代际 */
        volatile long generation;
        /** 首次写入 stdin 期间为 true：进程恰好死亡时 reader 线程等待写入结论，避免抢先把待重试的轮次判死 */
        boolean writePending;
        /** 允许空闲超时后静默重试一次（仅 sendMessage 首轮为 true；直接构造的测试 Turn 默认 false） */
        volatile boolean allowIdleRetry;

        Turn(TurnListener listener) {
            this.listener = listener;
        }
    }

    /** 无 UI 回调场景（测试/兼容）用的空监听器。 */
    private static class NullTurnListener implements TurnListener {
        public void onTurnStart() {}
        public void onThinkingDelta(String delta) {}
        public void onTextDelta(String delta) {}
        public void onToolStart(ToolStep step) {}
        public void onToolEnd(ToolStep step) {}
        public void onTurnComplete(TurnResult result) {}
        public void onTurnError(String message, boolean aborted) {}
    }
}
