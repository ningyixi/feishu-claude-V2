package com.lark.oapi.sample.ws.service;

import org.junit.jupiter.api.Test;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 终端空闲看门狗误杀修复（12-27-fix-terminal-watchdog-false-idle-restart）。
 * <p>
 * 覆盖：
 * <ul>
 *   <li>上一轮/空闲期的旧 {@code lastEventTime} 不得触发本轮误杀（空闲判定基准含 {@code turn.startTime}）；</li>
 *   <li>新一轮派发（写入 stdin）时重置 {@code lastEventTime}；</li>
 *   <li>真卡死：本轮开始后超过 NO_EVENT_IDLE_MS 无任何输出且无工具运行 → 仍重启并返回原错误文案；</li>
 *   <li>工具执行中豁免逻辑保持不变。</li>
 * </ul>
 * 全程用假进程 + 反射装配 turn，不起真实 CLI 进程，也不 sleep。
 */
class TerminalWatchdogIdleTest {

    private static final long NO_EVENT_IDLE_MS = 120_000L;

    // ===== 反射 / 假会话工具 =====

    private static void set(TerminalSession s, String field, Object value) throws Exception {
        Field f = TerminalSession.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(s, value);
    }

    private static Object get(TerminalSession s, String field) throws Exception {
        Field f = TerminalSession.class.getDeclaredField(field);
        f.setAccessible(true);
        return f.get(s);
    }

    private static Object newTurn(TurnListener listener) throws Exception {
        Class<?> c = Class.forName(TerminalSession.class.getName() + "$Turn");
        Constructor<?> ctor = c.getDeclaredConstructor(TurnListener.class);
        ctor.setAccessible(true);
        return ctor.newInstance(listener);
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<TurnResult> futureOf(Object turn) throws Exception {
        Field f = turn.getClass().getDeclaredField("future");
        f.setAccessible(true);
        return (CompletableFuture<TurnResult>) f.get(turn);
    }

    private static long startTimeOf(Object turn) throws Exception {
        Field f = turn.getClass().getDeclaredField("startTime");
        f.setAccessible(true);
        return f.getLong(turn);
    }

    @SuppressWarnings("unchecked")
    private static void addRunningTool(Object turn, String name) throws Exception {
        Field f = turn.getClass().getDeclaredField("toolSteps");
        f.setAccessible(true);
        List<ToolStep> steps = (List<ToolStep>) f.get(turn);
        steps.add(new ToolStep("tool-" + name, name, "fake", false));   // 默认 Status.RUNNING
    }

    /** 经反射调用包级 checkWatchdog(Turn, long)：now 显式注入，避免真实等待 */
    private static void invokeCheckWatchdog(TerminalSession s, Object turn, long now) throws Exception {
        Class<?> turnClass = Class.forName(TerminalSession.class.getName() + "$Turn");
        Method m = TerminalSession.class.getDeclaredMethod("checkWatchdog", turnClass, long.class);
        m.setAccessible(true);
        m.invoke(s, turn, now);
    }

    /** 测试用会话：不拉起真实 CLI，start() 只记重启次数；假进程始终存活 */
    private static final class NoSpawnSession extends TerminalSession {
        volatile int startCalls;

        NoSpawnSession() {
            super("watchdog-idle-test", "", "");
        }

        @Override
        public synchronized void start() {
            startCalls++;
        }
    }

    private static NoSpawnSession fakeSession(ByteArrayOutputStream stdin) throws Exception {
        NoSpawnSession s = new NoSpawnSession();
        Process p = mock(Process.class);
        when(p.isAlive()).thenReturn(true);
        set(s, "process", p);
        set(s, "alive", true);
        set(s, "writer", new BufferedWriter(new OutputStreamWriter(stdin, StandardCharsets.UTF_8)));
        return s;
    }

    private static void awaitTrue(BooleanSupplier cond, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) fail("等待超时: " + what);
            Thread.sleep(20);
        }
    }

    /** 记录 onTurnError 消息的监听器 */
    private static final class RecordingListener implements TurnListener {
        final List<String> errors = new CopyOnWriteArrayList<>();
        final CountDownLatch started = new CountDownLatch(1);
        public void onTurnStart() { started.countDown(); }
        public void onThinkingDelta(String d) {}
        public void onTextDelta(String d) {}
        public void onToolStart(ToolStep step) {}
        public void onToolEnd(ToolStep step) {}
        public void onTurnComplete(TurnResult r) {}
        public void onTurnError(String message, boolean aborted) { errors.add(message); }
    }

    // ===== AC1/AC3：旧 lastEventTime 不得误杀新一轮 =====

    @Test
    void staleLastEventTimeFromIdlePeriodDoesNotTriggerWatchdogForFreshTurn() throws Exception {
        NoSpawnSession s = fakeSession(new ByteArrayOutputStream());
        try {
            // 常驻进程已空闲 200s：lastEventTime 远早于本轮开始时间
            long now = System.currentTimeMillis();
            set(s, "lastEventTime", now - 200_000L);

            RecordingListener listener = new RecordingListener();
            Object turn = newTurn(listener);   // turn.startTime ≈ now
            long turnStart = startTimeOf(turn);

            // 发消息后第一次看门狗检查（≤10s）：不得重启
            invokeCheckWatchdog(s, turn, turnStart + 10_000L);

            assertFalse(futureOf(turn).isDone(), "新一轮刚开始不得被看门狗终结");
            assertEquals(0, s.startCalls, "健康进程不得被重启");
            assertTrue(listener.errors.isEmpty(), "不得回调 onTurnError");
            assertTrue(s.isAlive(), "会话应保持存活");
        } finally {
            s.destroy();
        }
    }

    @Test
    void sendMessageResetsLastEventTimeBaseline() throws Exception {
        ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        NoSpawnSession s = fakeSession(stdin);
        try {
            long stale = System.currentTimeMillis() - 200_000L;
            set(s, "lastEventTime", stale);

            RecordingListener listener = new RecordingListener();
            AtomicReference<String> reply = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread.ofVirtual().name("watchdog-reset-sender").start(() -> {
                try { reply.set(s.sendMessage("空闲很久后的新消息", null, listener, "飞书")); }
                finally { done.countDown(); }
            });

            assertTrue(listener.started.await(10, TimeUnit.SECONDS), "onTurnStart 应触发");
            awaitTrue(() -> stdin.toString(StandardCharsets.UTF_8).contains("空闲很久后的新消息"), "消息应写入 stdin");

            long refreshed = s.getLastEventTime();
            assertTrue(refreshed >= stale + 100_000L, "新一轮派发必须重置 lastEventTime 基线（实际 " + refreshed + "）");

            // 看门狗在本轮开始 +10s 检查不得误杀
            Object turn = get(s, "currentTurn");
            long turnStart = startTimeOf(turn);
            invokeCheckWatchdog(s, turn, turnStart + 10_000L);
            assertFalse(futureOf(turn).isDone(), "本轮不得被看门狗误杀");
            assertEquals(0, s.startCalls);

            futureOf(turn).complete(new TurnResult("正常回答", false));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals("正常回答", reply.get());
        } finally {
            s.destroy();
        }
    }

    // ===== AC2：真卡死仍触发重启与原错误文案 =====

    @Test
    void realHangStillRestartsAndReturnsOriginalErrorText() throws Exception {
        NoSpawnSession s = fakeSession(new ByteArrayOutputStream());
        try {
            RecordingListener listener = new RecordingListener();
            Object turn = newTurn(listener);
            long turnStart = startTimeOf(turn);
            set(s, "lastEventTime", turnStart);   // 本轮开始后无任何 stdout

            invokeCheckWatchdog(s, turn, turnStart + NO_EVENT_IDLE_MS + 1_000L);

            assertTrue(futureOf(turn).isDone(), "真卡死必须终结本轮");
            TurnResult r = futureOf(turn).get(1, TimeUnit.SECONDS);
            assertEquals("⏰ Claude 无响应，已重启终端，请重试", r.text, "错误文案必须保持不变");
            assertTrue(listener.errors.contains("⏰ Claude 无响应，可能进程卡住"));
            assertEquals(1, s.startCalls, "真卡死必须重启进程一次");
            assertFalse(s.isAlive(), "重启进入 start 前旧进程已被置为死亡");
        } finally {
            s.destroy();
        }
    }

    @Test
    void lastEventTimeEarlierThanTurnStartStillTriggersAfterIdleWindow() throws Exception {
        NoSpawnSession s = fakeSession(new ByteArrayOutputStream());
        try {
            RecordingListener listener = new RecordingListener();
            Object turn = newTurn(listener);
            long turnStart = startTimeOf(turn);
            set(s, "lastEventTime", turnStart - 500_000L);   // 上一轮遗留的更旧时间戳

            // 本轮开始后 121s 无输出：以 turn.startTime 为基准仍判定卡死
            invokeCheckWatchdog(s, turn, turnStart + NO_EVENT_IDLE_MS + 1_000L);

            assertTrue(futureOf(turn).isDone());
            assertEquals("⏰ Claude 无响应，已重启终端，请重试", futureOf(turn).get(1, TimeUnit.SECONDS).text);
            assertEquals(1, s.startCalls);
        } finally {
            s.destroy();
        }
    }

    // ===== AC4：工具执行中豁免逻辑保持不变 =====

    @Test
    void runningToolExemptionStillHoldsBeyondIdleWindow() throws Exception {
        NoSpawnSession s = fakeSession(new ByteArrayOutputStream());
        try {
            RecordingListener listener = new RecordingListener();
            Object turn = newTurn(listener);
            addRunningTool(turn, "Bash");
            long turnStart = startTimeOf(turn);
            set(s, "lastEventTime", turnStart - 500_000L);

            // 超空闲阈值但仍未到硬上限：有工具在跑 → 豁免
            invokeCheckWatchdog(s, turn, turnStart + NO_EVENT_IDLE_MS + 60_000L);

            assertFalse(futureOf(turn).isDone(), "工具执行中不得被空闲看门狗误杀");
            assertEquals(0, s.startCalls, "工具执行中不得重启");
            assertTrue(listener.errors.isEmpty());
        } finally {
            s.destroy();
        }
    }
}
