package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.VerifyTask;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.VerifyTaskRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * verify 工作池服务 mockito 单测（不依赖 Spring/MySQL/Claude CLI）：
 * 创建校验、成功/失败状态与结果、工具摘要、lane 销毁、同实例串行 + 不同实例并行、启动恢复。
 */
class VerifyTaskServiceTest {

    private static class Harness {
        final Map<Long, VerifyTask> store = new ConcurrentHashMap<>();
        final AtomicLong seq = new AtomicLong();
        final VerifyTaskRepository taskRepo = mock(VerifyTaskRepository.class);
        final BotInstanceRepository instanceRepo = mock(BotInstanceRepository.class);
        final ClaudeCodeService claude = mock(ClaudeCodeService.class);
        final VerifyTaskService service;
        final List<Runnable> started = Collections.synchronizedList(new ArrayList<>());

        Harness() {
            when(taskRepo.save(any(VerifyTask.class))).thenAnswer(inv -> {
                VerifyTask t = inv.getArgument(0);
                if (t.getId() == null) t.setId(seq.incrementAndGet());
                store.put(t.getId(), t);
                return t;
            });
            when(taskRepo.findById(anyLong())).thenAnswer(inv -> {
                Long id = inv.getArgument(0);
                return Optional.ofNullable(store.get(id));
            });
            when(taskRepo.findByStatusIn(anyCollection())).thenAnswer(inv -> {
                Collection<String> statuses = inv.getArgument(0);
                return store.values().stream()
                        .filter(t -> statuses.contains(t.getStatus()))
                        .collect(Collectors.toList());
            });
            when(taskRepo.findAllByOrderByIdDesc()).thenAnswer(inv -> store.values().stream()
                    .sorted(Comparator.comparing(VerifyTask::getId).reversed())
                    .collect(Collectors.toList()));
            when(taskRepo.findByKindOrderByIdDesc(anyString())).thenAnswer(inv -> {
                String kind = inv.getArgument(0);
                return store.values().stream()
                        .filter(t -> kind.equals(t.getKind()))
                        .sorted(Comparator.comparing(VerifyTask::getId).reversed())
                        .collect(Collectors.toList());
            });
            service = new VerifyTaskService(taskRepo, instanceRepo, claude);
            service.starter = (name, r) -> started.add(r);
        }

        BotInstance addInstance(long id, boolean enabled, String claudeDir, String shellDir, String model) {
            BotInstance inst = new BotInstance();
            inst.setId(id);
            inst.setName("实例" + id);
            inst.setEnabled(enabled);
            inst.setClaudeWorkingDir(claudeDir);
            inst.setShellWorkingDir(shellDir);
            inst.setClaudeModel(model);
            when(instanceRepo.findById(id)).thenReturn(Optional.of(inst));
            return inst;
        }

        VerifyTask runQueued() {
            assertFalse(started.isEmpty(), "任务应已入队启动 worker");
            started.remove(0).run();
            return store.values().stream().max(Comparator.comparing(VerifyTask::getId)).orElseThrow();
        }
    }

    private static TurnResult result(String text, boolean isError, long durationMs, ToolStep... steps) {
        TurnResult r = new TurnResult(text, isError);
        r.durationMs = durationMs;
        for (ToolStep s : steps) r.toolSteps.add(s);
        return r;
    }

    // ===== 创建校验 =====

    @Test
    void createValidatesKindRequirementInstanceAndEnabled() {
        Harness h = new Harness();
        h.addInstance(1L, true, "D:/work", "D:/shell", "model-x");
        h.addInstance(2L, false, "D:/work2", "", "");

        assertThrows(IllegalArgumentException.class, () -> h.service.create("BAD", "t", "req", 1L));
        assertThrows(IllegalArgumentException.class, () -> h.service.create(null, "t", "req", 1L));
        assertThrows(IllegalArgumentException.class, () -> h.service.create("GEN", "t", "   ", 1L));
        assertThrows(IllegalArgumentException.class, () -> h.service.create("GEN", "t", "req", null));
        assertThrows(IllegalArgumentException.class, () -> h.service.create("GEN", "t", "req", 999L));
        IllegalArgumentException disabled = assertThrows(IllegalArgumentException.class,
                () -> h.service.create("TEST", "t", "req", 2L));
        assertTrue(disabled.getMessage().contains("停用"));
        assertThrows(IllegalArgumentException.class,
                () -> h.service.create("GEN", "x".repeat(501), "req", 1L));

        assertTrue(h.store.isEmpty());
        assertTrue(h.started.isEmpty());
    }

    @Test
    void createSavesPendingDerivesTitleAndEnqueues() {
        Harness h = new Harness();
        h.addInstance(1L, true, "D:/work", "D:/shell", "");

        VerifyTask t = h.service.create("GEN", "  ", "\n查询订单状态\n补充说明", 1L);
        assertNotNull(t.getId());
        assertEquals("GEN", t.getKind());
        assertEquals("查询订单状态", t.getTitle());
        assertEquals("查询订单状态\n补充说明", t.getRequirement());
        assertEquals(VerifyTask.STATUS_PENDING, t.getStatus());
        assertEquals(1L, t.getInstanceId());
        assertEquals(1, h.started.size(), "创建后立即入队");
        assertTrue(h.service.list("GEN").contains(t));
    }

    // ===== 成功执行 =====

    @Test
    void executeSuccessSavesReplyToolsElapsedAndDestroysLane() {
        Harness h = new Harness();
        h.addInstance(7L, true, "D:/claude-dir", "D:/shell-dir", null);

        ToolStep step = ToolStep.restore("Bash", "antcli order get A123 --json", ToolStep.Status.SUCCESS, 88);
        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenAnswer(inv -> {
                    TurnListener l = inv.getArgument(5);
                    l.onTurnComplete(result("查询完成：已支付", false, 1234, step));
                    return "查询完成：已支付";
                });

        VerifyTask created = h.service.create("GEN", "订单查询", "查询订单 A123", 7L);
        long id = created.getId();
        assertTrue(h.started.size() == 1);

        VerifyTask done = h.runQueued();
        assertEquals(VerifyTask.STATUS_DONE, done.getStatus());
        assertEquals("查询完成：已支付", done.getResult());
        assertEquals(1234L, done.getElapsedMs());
        assertNotNull(done.getStartedAt());
        assertNotNull(done.getFinishedAt());

        JsonArray tools = JsonParser.parseString(done.getToolsJson()).getAsJsonArray();
        assertEquals(1, tools.size());
        var tool = tools.get(0).getAsJsonObject();
        assertEquals("Bash", tool.get("name").getAsString());
        assertEquals("antcli order get A123 --json", tool.get("detail").getAsString());
        assertEquals("SUCCESS", tool.get("status").getAsString());
        assertEquals(88L, tool.get("elapsedMs").getAsLong());

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(h.claude).chatInLane(eq("verify-task-" + id), eq(7L), prompt.capture(),
                eq("D:/claude-dir"), eq(""), any(TurnListener.class));
        assertTrue(prompt.getValue().contains("antcli"));
        assertTrue(prompt.getValue().contains("查询订单 A123"));
        verify(h.claude).destroyLane("verify-task-" + id);
    }

    @Test
    void executeFallsBackToShellDirAndUsesInstanceModel() {
        Harness h = new Harness();
        h.addInstance(3L, true, "  ", "D:/shell-only", "my-model");
        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenAnswer(inv -> {
                    TurnListener l = inv.getArgument(5);
                    l.onTurnComplete(result("ok", false, 10));
                    return "ok";
                });

        h.service.create("TEST", "t", "测试需求", 3L);
        h.runQueued();

        verify(h.claude).chatInLane(eq("verify-task-1"), eq(3L), contains("SupplierV2"),
                eq("D:/shell-only"), eq("my-model"), any(TurnListener.class));
    }

    // ===== 失败与异常 =====

    @Test
    void executeMarksFailedWhenReplyHasErrorPrefixOrIsBlank() {
        Harness h = new Harness();
        h.addInstance(1L, true, "D:/work", "", "");
        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenAnswer(inv -> {
                    TurnListener l = inv.getArgument(5);
                    l.onTurnComplete(result("❌ antcli 未登录", false, 50));
                    return "❌ antcli 未登录";
                });

        h.service.create("GEN", "t", "需求一", 1L);
        VerifyTask failed = h.runQueued();
        assertEquals(VerifyTask.STATUS_FAILED, failed.getStatus());
        assertEquals("❌ antcli 未登录", failed.getResult());
        assertEquals(50L, failed.getElapsedMs());
        verify(h.claude).destroyLane("verify-task-1");

        // ⏰ 开头（超时/阻断）同样 FAILED
        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenReturn("⏰ 超时");
        h.service.create("GEN", "t2", "需求二", 1L);
        VerifyTask failed2 = h.runQueued();
        assertEquals(VerifyTask.STATUS_FAILED, failed2.getStatus());
        assertEquals("⏰ 超时", failed2.getResult());

        // result.isError 即使回复正文正常也 FAILED
        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenAnswer(inv -> {
                    TurnListener l = inv.getArgument(5);
                    l.onTurnComplete(result("部分输出", true, 60));
                    return "部分输出";
                });
        h.service.create("GEN", "t3", "需求三", 1L);
        VerifyTask failed3 = h.runQueued();
        assertEquals(VerifyTask.STATUS_FAILED, failed3.getStatus());
        assertEquals("部分输出", failed3.getResult());
    }

    @Test
    void executeExceptionMarksFailedAndDoesNotBlockQueue() {
        Harness h = new Harness();
        h.addInstance(1L, true, "D:/work", "", "");
        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenThrow(new RuntimeException("boom"))
                .thenAnswer(inv -> {
                    TurnListener l = inv.getArgument(5);
                    l.onTurnComplete(result("第二个任务完成", false, 20));
                    return "第二个任务完成";
                });

        h.service.create("GEN", "t1", "需求一", 1L);
        h.service.create("GEN", "t2", "需求二", 1L);
        assertEquals(1, h.started.size(), "同实例只启动一个 worker");

        VerifyTask first = h.store.get(1L);
        h.started.get(0).run();
        assertEquals(VerifyTask.STATUS_FAILED, first.getStatus());
        assertTrue(first.getResult().contains("boom"), first.getResult());
        assertNotNull(first.getFinishedAt());
        verify(h.claude).destroyLane("verify-task-1");

        // 同实例后一任务在同一次 worker 循环中继续执行
        VerifyTask second = h.store.get(2L);
        assertEquals(VerifyTask.STATUS_DONE, second.getStatus());
        assertEquals("第二个任务完成", second.getResult());
        verify(h.claude).destroyLane("verify-task-2");
    }

    @Test
    void executeMarksFailedWhenPreChatStepFailsInsteadOfLeavingRunning() {
        Harness h = new Harness();
        BotInstance inst = h.addInstance(1L, true, "D:/work", "", "");
        // 创建后实例被停用：执行前校验即失败，任务应落 FAILED 而不是卡在 RUNNING
        VerifyTask created = h.service.create("GEN", "t", "需求", 1L);
        inst.setEnabled(false);
        VerifyTask failed = h.runQueued();
        assertEquals(VerifyTask.STATUS_FAILED, failed.getStatus());
        assertTrue(failed.getResult().contains("停用"), failed.getResult());
        assertNotNull(failed.getFinishedAt());
        verify(h.claude).destroyLane("verify-task-" + created.getId());

        // 提示词拼装失败（如库中需求为空）同样应落 FAILED
        inst.setEnabled(true);
        VerifyTask blank = task(99L, "GEN", VerifyTask.STATUS_PENDING);
        blank.setRequirement("   ");
        h.store.put(99L, blank);
        h.service.enqueue(99L, 1L);
        h.runQueued();
        assertEquals(VerifyTask.STATUS_FAILED, h.store.get(99L).getStatus());
        assertNotNull(h.store.get(99L).getFinishedAt());
    }

    // ===== 并发：同实例串行、不同实例并行 =====

    @Test
    void sameInstanceTasksRunSeriallyInFifoOrder() throws Exception {
        Harness h = new Harness();
        h.addInstance(1L, true, "D:/work", "", "");
        h.service.starter = (name, r) -> new Thread(r, name).start();

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        List<String> order = Collections.synchronizedList(new ArrayList<>());

        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenAnswer(inv -> {
                    String lane = inv.getArgument(0);
                    order.add(lane);
                    int cur = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(cur, Math::max);
                    if (lane.equals("verify-task-1")) {
                        firstStarted.countDown();
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                    }
                    inFlight.decrementAndGet();
                    TurnListener l = inv.getArgument(5);
                    l.onTurnComplete(result("ok-" + lane, false, 5));
                    return "ok-" + lane;
                });

        h.service.create("GEN", "t1", "需求一", 1L);
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "第一个任务应已开始");
        h.service.create("GEN", "t2", "需求二", 1L);

        Thread.sleep(150);
        verify(h.claude, times(1)).chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(),
                any(TurnListener.class));
        assertEquals(VerifyTask.STATUS_PENDING, h.store.get(2L).getStatus());

        releaseFirst.countDown();
        awaitStatus(h, 2L, VerifyTask.STATUS_DONE, 5000);
        assertEquals(VerifyTask.STATUS_DONE, h.store.get(1L).getStatus());
        assertEquals(List.of("verify-task-1", "verify-task-2"), order);
        assertEquals(1, maxInFlight.get(), "同实例同时只允许一个任务执行");
    }

    @Test
    void differentInstancesRunInParallel() throws Exception {
        Harness h = new Harness();
        h.addInstance(1L, true, "D:/w1", "", "");
        h.addInstance(2L, true, "D:/w2", "", "");
        h.service.starter = (name, r) -> new Thread(r, name).start();

        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();

        when(h.claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any(TurnListener.class)))
                .thenAnswer(inv -> {
                    int cur = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(cur, Math::max);
                    bothStarted.countDown();
                    boolean both = bothStarted.await(5, TimeUnit.SECONDS);
                    inFlight.decrementAndGet();
                    if (!both) throw new AssertionError("不同实例未并行执行");
                    TurnListener l = inv.getArgument(5);
                    l.onTurnComplete(result("ok", false, 5));
                    return "ok";
                });

        h.service.create("GEN", "t1", "需求一", 1L);
        h.service.create("TEST", "t2", "需求二", 2L);

        assertTrue(bothStarted.await(5, TimeUnit.SECONDS), "两个实例应同时开始");
        awaitStatus(h, 1L, VerifyTask.STATUS_DONE, 5000);
        awaitStatus(h, 2L, VerifyTask.STATUS_DONE, 5000);
        assertEquals(2, maxInFlight.get(), "不同实例应并行（同时 2 个）");
    }

    // ===== 启动恢复 =====

    @Test
    void recoverInterruptedMarksStalePendingAndRunningAsFailed() {
        Harness h = new Harness();
        VerifyTask pending = task(10L, "GEN", VerifyTask.STATUS_PENDING);
        VerifyTask running = task(11L, "TEST", VerifyTask.STATUS_RUNNING);
        VerifyTask done = task(12L, "GEN", VerifyTask.STATUS_DONE);
        done.setResult("已完成的回复");
        h.store.put(10L, pending);
        h.store.put(11L, running);
        h.store.put(12L, done);

        h.service.recoverInterrupted();

        assertEquals(VerifyTask.STATUS_FAILED, pending.getStatus());
        assertEquals(VerifyTaskService.RESTART_INTERRUPTED_MSG, pending.getResult());
        assertNotNull(pending.getFinishedAt());
        assertEquals(VerifyTask.STATUS_FAILED, running.getStatus());
        assertEquals("服务重启，任务已中断，请重新创建", running.getResult());
        assertEquals(VerifyTask.STATUS_DONE, done.getStatus());
        assertEquals("已完成的回复", done.getResult());
    }

    // ===== helpers =====

    private static VerifyTask task(long id, String kind, String status) {
        VerifyTask t = new VerifyTask();
        t.setId(id);
        t.setKind(kind);
        t.setTitle("t" + id);
        t.setRequirement("req");
        t.setStatus(status);
        return t;
    }

    private static void awaitStatus(Harness h, long id, String status, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            VerifyTask t = h.store.get(id);
            if (t != null && status.equals(t.getStatus())) return;
            Thread.sleep(20);
        }
        VerifyTask t = h.store.get(id);
        fail("等待任务 " + id + " 变为 " + status + " 超时，当前=" + (t == null ? "null" : t.getStatus()));
    }
}