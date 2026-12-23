package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.VerifyTask;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.VerifyTaskRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * verify 工作池服务（12-23-verify-verify-pool）：创建校验、每实例串行队列、独立 lane 执行与重启恢复。
 * <p>
 * 执行模型：同一实例同时最多 1 个任务（其余 PENDING 按 FIFO 排队），不同实例各自拥有 worker 并行执行。
 * 每个任务使用独立 lane {@code verify-task-<id>}（不复用实例主会话），完成后 always destroyLane。
 * 队列状态只存在进程内存中；重启后 {@link #recoverInterrupted()} 把遗留 PENDING/RUNNING 标 FAILED。
 */
@Service
public class VerifyTaskService {

    private static final Logger log = LoggerFactory.getLogger(VerifyTaskService.class);

    static final String RESTART_INTERRUPTED_MSG = "服务重启，任务已中断，请重新创建";
    static final int MAX_TOOL_DETAIL_CHARS = 300;

    private final VerifyTaskRepository taskRepo;
    private final BotInstanceRepository instanceRepo;
    private final ClaudeCodeService claudeCodeService;

    /** instanceId → 串行队列（条目只增不删，避免与 worker 退出竞态产生双 worker） */
    private final ConcurrentHashMap<Long, InstanceQueue> queues = new ConcurrentHashMap<>();

    /** 异步 worker 启动器：生产=虚拟线程；测试可注入以控制调度/同步执行 */
    BiConsumer<String, Runnable> starter = (name, task) -> Thread.ofVirtual().name(name).start(task);

    private static final class InstanceQueue {
        final Deque<Long> pending = new ArrayDeque<>();
        boolean running = false;
    }

    public VerifyTaskService(VerifyTaskRepository taskRepo,
                             BotInstanceRepository instanceRepo,
                             ClaudeCodeService claudeCodeService) {
        this.taskRepo = taskRepo;
        this.instanceRepo = instanceRepo;
        this.claudeCodeService = claudeCodeService;
    }

    // ===== 启动恢复 =====

    /** 启动时把上次进程遗留的 PENDING/RUNNING 任务标为 FAILED，避免前端误以为仍在运行 */
    @PostConstruct
    public void recoverInterrupted() {
        try {
            List<VerifyTask> stale = taskRepo.findByStatusIn(
                    List.of(VerifyTask.STATUS_PENDING, VerifyTask.STATUS_RUNNING));
            if (stale == null) return;
            for (VerifyTask t : stale) {
                t.setStatus(VerifyTask.STATUS_FAILED);
                t.setResult(RESTART_INTERRUPTED_MSG);
                if (t.getFinishedAt() == null) t.setFinishedAt(LocalDateTime.now());
                taskRepo.save(t);
                log.warn("[Verify] 任务 {} 因重启中断，已置 FAILED", t.getId());
            }
        } catch (Exception e) {
            log.warn("[Verify] 重启恢复扫描失败（不影响启动）: {}", e.getMessage());
        }
    }

    // ===== 创建与查询 =====

    public VerifyTask create(String kind, String title, String requirement, Long instanceId) {
        String k = kind == null ? "" : kind.trim();
        if (!VerifyTask.KIND_GEN.equals(k) && !VerifyTask.KIND_TEST.equals(k)) {
            throw new IllegalArgumentException("任务类型必须是 GEN 或 TEST");
        }
        if (requirement == null || requirement.isBlank()) {
            throw new IllegalArgumentException("需求内容不能为空");
        }
        if (instanceId == null) {
            throw new IllegalArgumentException("请绑定执行实例");
        }
        BotInstance inst = instanceRepo.findById(instanceId)
                .orElseThrow(() -> new IllegalArgumentException("执行实例不存在: " + instanceId));
        if (!inst.isEnabled()) {
            throw new IllegalArgumentException("执行实例已停用，请选择可用实例");
        }

        String req = requirement.strip();
        String t = title == null || title.isBlank()
                ? VerifyPromptBuilder.deriveTitle(req) : title.strip();
        if (t.length() > 500) {
            throw new IllegalArgumentException("标题过长（最多 500 字）");
        }

        VerifyTask task = new VerifyTask();
        task.setKind(k);
        task.setTitle(t);
        task.setRequirement(req);
        task.setInstanceId(instanceId);
        task.setStatus(VerifyTask.STATUS_PENDING);
        task.setResult("");
        task.setToolsJson("[]");
        task.setElapsedMs(0L);
        task = taskRepo.save(task);
        enqueue(task.getId(), instanceId);
        return task;
    }

    public List<VerifyTask> list(String kind) {
        if (kind != null && !kind.isBlank()) {
            String k = kind.trim();
            if (!VerifyTask.KIND_GEN.equals(k) && !VerifyTask.KIND_TEST.equals(k)) {
                throw new IllegalArgumentException("任务类型必须是 GEN 或 TEST");
            }
            return taskRepo.findByKindOrderByIdDesc(k);
        }
        return taskRepo.findAllByOrderByIdDesc();
    }

    public VerifyTask require(Long id) {
        if (id == null) throw new IllegalArgumentException("任务不存在");
        return taskRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + id));
    }

    // ===== 每实例串行队列 =====

    void enqueue(Long taskId, Long instanceId) {
        if (taskId == null || instanceId == null) return;
        InstanceQueue q = queues.computeIfAbsent(instanceId, k -> new InstanceQueue());
        boolean startWorker;
        synchronized (q) {
            q.pending.addLast(taskId);
            if (!q.running) {
                q.running = true;
                startWorker = true;
            } else {
                startWorker = false;
            }
        }
        if (startWorker) {
            try {
                starter.accept("verify-worker-" + instanceId, () -> runWorker(q));
            } catch (RuntimeException e) {
                synchronized (q) {
                    q.running = false;
                }
                throw e;
            }
        }
    }

    private void runWorker(InstanceQueue q) {
        while (true) {
            Long taskId;
            synchronized (q) {
                taskId = q.pending.pollFirst();
                if (taskId == null) {
                    q.running = false;
                    return;
                }
            }
            try {
                execute(taskId);
            } catch (Exception e) {
                log.error("[Verify] 任务 {} 执行异常", taskId, e);
            }
        }
    }

    // ===== 执行 =====

    void execute(Long taskId) {
        VerifyTask task = taskRepo.findById(taskId).orElse(null);
        if (task == null) {
            log.warn("[Verify] 任务 {} 不存在，跳过执行", taskId);
            return;
        }
        LocalDateTime startedAt = LocalDateTime.now();
        long wallStart = System.currentTimeMillis();
        task.setStatus(VerifyTask.STATUS_RUNNING);
        task.setStartedAt(startedAt);
        taskRepo.save(task);

        Long instanceId = task.getInstanceId();
        String kind = task.getKind();
        String title = task.getTitle();
        String requirement = task.getRequirement();
        String lane = "verify-task-" + taskId;
        CaptureListener capture = new CaptureListener();
        try {
            BotInstance inst = instanceId == null ? null : instanceRepo.findById(instanceId).orElse(null);
            if (inst == null) {
                markTerminal(taskId, VerifyTask.STATUS_FAILED, "绑定实例不存在",
                        new JsonArray(), Math.max(0, System.currentTimeMillis() - wallStart));
                return;
            }
            if (!inst.isEnabled()) {
                markTerminal(taskId, VerifyTask.STATUS_FAILED, "绑定实例已停用，无法执行",
                        new JsonArray(), Math.max(0, System.currentTimeMillis() - wallStart));
                return;
            }
            String dir = firstNonBlank(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
            String model = inst.getClaudeModel() == null ? "" : inst.getClaudeModel();
            String prompt = VerifyPromptBuilder.build(kind, title, requirement);
            String reply = claudeCodeService.chatInLane(lane, instanceId, prompt, dir, model, capture);
            TurnResult turn = capture.result;
            JsonArray tools = summarizeTools(turn, capture);
            long elapsed = turn != null && turn.durationMs > 0
                    ? turn.durationMs : Math.max(0, System.currentTimeMillis() - wallStart);
            boolean failed = reply == null || reply.isBlank()
                    || reply.startsWith("❌") || reply.startsWith("⏰")
                    || (turn != null && turn.isError);
            String text = reply != null && !reply.isBlank()
                    ? reply
                    : (capture.error != null ? capture.error
                    : (turn != null && turn.text != null && !turn.text.isBlank() ? turn.text : "（无回复）"));
            markTerminal(taskId, failed ? VerifyTask.STATUS_FAILED : VerifyTask.STATUS_DONE, text, tools, elapsed);
        } catch (Exception e) {
            log.error("[Verify] 任务 {} 执行失败", taskId, e);
            JsonArray tools = summarizeTools(capture.result, capture);
            long elapsed = Math.max(0, System.currentTimeMillis() - wallStart);
            String msg = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            markTerminal(taskId, VerifyTask.STATUS_FAILED, "执行失败: " + msg, tools, elapsed);
        } finally {
            try {
                claudeCodeService.destroyLane(lane);
            } catch (Exception e) {
                log.warn("[Verify] 销毁 lane {} 失败: {}", lane, e.getMessage());
            }
        }
    }

    /**
     * 写终态：按 id 重新加载后只写结果列，不把执行前读到的旧快照整行写回
     * （分钟级对话期间可能有其它写入；对齐 markStandblock 的 reload-then-write 约定）。
     */
    private void markTerminal(Long taskId, String status, String resultText, JsonArray tools, long elapsed) {
        try {
            VerifyTask latest = taskRepo.findById(taskId).orElse(null);
            if (latest == null) {
                log.warn("[Verify] 任务 {} 回写终态时已不存在", taskId);
                return;
            }
            latest.setStatus(status);
            latest.setResult(resultText == null ? "" : resultText);
            latest.setToolsJson(tools == null ? "[]" : tools.toString());
            latest.setElapsedMs(Math.max(0, elapsed));
            latest.setFinishedAt(LocalDateTime.now());
            taskRepo.save(latest);
        } catch (Exception e) {
            log.warn("[Verify] 保存任务 {} 终态失败: {}", taskId, e.getMessage());
        }
    }

    private static JsonArray summarizeTools(TurnResult turn, CaptureListener capture) {
        Collection<ToolStep> steps;
        if (turn != null && turn.toolSteps != null && !turn.toolSteps.isEmpty()) {
            steps = new ArrayList<>(turn.toolSteps);
        } else {
            steps = capture.stepsSnapshot();
        }
        JsonArray arr = new JsonArray();
        for (ToolStep s : steps) {
            if (s == null) continue;
            JsonObject o = new JsonObject();
            o.addProperty("name", s.name == null ? "" : s.name);
            o.addProperty("detail", truncate(s.detail, MAX_TOOL_DETAIL_CHARS));
            o.addProperty("status", s.status == null ? ToolStep.Status.RUNNING.name() : s.status.name());
            o.addProperty("elapsedMs", s.elapsedMs());
            arr.add(o);
        }
        return arr;
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return "";
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }

    /** 轮次监听：捕获终局 TurnResult 与错误文本（及兜底工具步骤） */
    private static final class CaptureListener implements TurnListener {
        volatile TurnResult result;
        volatile String error;
        final List<ToolStep> toolEnds = Collections.synchronizedList(new ArrayList<>());

        public void onTurnStart() {}
        public void onThinkingDelta(String delta) {}
        public void onTextDelta(String delta) {}
        public void onToolStart(ToolStep step) {}
        public void onToolEnd(ToolStep step) { if (step != null) toolEnds.add(step); }
        public void onTurnComplete(TurnResult result) { this.result = result; }
        public void onTurnError(String message, boolean aborted) { this.error = message; }

        List<ToolStep> stepsSnapshot() {
            synchronized (toolEnds) {
                return new ArrayList<>(toolEnds);
            }
        }
    }
}