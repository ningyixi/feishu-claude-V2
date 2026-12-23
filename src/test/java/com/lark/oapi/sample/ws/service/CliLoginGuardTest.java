package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 全功能 CLI 登录卡点规则：规则内容、幂等拼接、以及 TerminalSession 实际写入 stdin 的消息包含规则。
 */
class CliLoginGuardTest {

    @Test
    void ruleRequiresImmediateInterruptAndLoginExplanation() {
        String rule = CliLoginGuard.RULE;
        assertTrue(rule.contains("立即中断"), "必须要求立即中断当前任务");
        assertTrue(rule.contains("未登录") && rule.contains("授权过期"), "必须识别未登录/授权过期等登录卡点");
        assertTrue(rule.contains("不要反复重试") && rule.contains("不要绕过"), "必须禁止重试和绕过");
        assertTrue(rule.contains("不要继续后续步骤"), "不得继续后续步骤");
        assertTrue(rule.contains("lark-cli auth login") && rule.contains("meegle auth login")
                && rule.contains("gh auth login"), "必须给出常见 CLI 的登录命令示例");
        assertTrue(rule.contains("等待用户登录完成后再继续"), "登录前必须暂停等待用户");
    }

    @Test
    void appendToPreservesUserTextAndUsesSystemMarker() {
        String out = CliLoginGuard.appendTo("帮我看看这个报错");
        assertTrue(out.startsWith("帮我看看这个报错"), "用户原文必须保留在最前");
        assertTrue(out.contains(CliLoginGuard.MARKER), "规则必须以系统注入标记开头");
        assertTrue(out.endsWith(CliLoginGuard.RULE), "规则应追加在消息末尾");
    }

    @Test
    void appendToIsIdempotentAndNullSafe() {
        String once = CliLoginGuard.appendTo("hello");
        assertEquals(once, CliLoginGuard.appendTo(once), "已包含规则时不得重复追加");
        String empty = CliLoginGuard.appendTo(null);
        assertTrue(empty.startsWith("\n\n" + CliLoginGuard.MARKER), "null 应归一为空串后安全拼接");
    }

    @Test
    void terminalSendMessageInjectsRuleIntoStdinJson() throws Exception {
        ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        TerminalSession s = fakeSession(stdin);
        try {
            AtomicReference<String> reply = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread.ofVirtual().name("cli-login-guard-test").start(() -> {
                try { reply.set(s.sendMessage("我需要检查登录状态", null, new NoopListener(), "飞书")); }
                finally { done.countDown(); }
            });

            awaitTrue(() -> stdin.toString(StandardCharsets.UTF_8).contains("我需要检查登录状态"), "消息应写入 stdin");
            String line = stdin.toString(StandardCharsets.UTF_8).trim();
            JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
            String content = obj.getAsJsonObject("message").get("content").getAsString();
            assertTrue(content.startsWith("我需要检查登录状态"));
            assertTrue(content.contains(CliLoginGuard.MARKER));
            assertTrue(content.contains(CliLoginGuard.RULE), "实际发给 Claude 的消息必须包含 CLI 登录卡点规则");

            Object turn = get(s, "currentTurn");
            futureOf(turn).complete(new TurnResult("ok", false));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals("ok", reply.get());
        } finally {
            s.destroy();
        }
    }

    // ===== 假会话工具（不拉起真实 CLI 进程）=====

    private static TerminalSession fakeSession(ByteArrayOutputStream stdin) throws Exception {
        TerminalSession s = new TerminalSession("cli-login-guard-test", "", "");
        Process p = mock(Process.class);
        when(p.isAlive()).thenReturn(true);
        set(s, "process", p);
        set(s, "alive", true);
        set(s, "writer", new BufferedWriter(new OutputStreamWriter(stdin, StandardCharsets.UTF_8)));
        set(s, "lastEventTime", System.currentTimeMillis());
        return s;
    }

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

    @SuppressWarnings("unchecked")
    private static CompletableFuture<TurnResult> futureOf(Object turn) throws Exception {
        Field f = turn.getClass().getDeclaredField("future");
        f.setAccessible(true);
        return (CompletableFuture<TurnResult>) f.get(turn);
    }

    private static void awaitTrue(BooleanSupplier cond, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) fail("等待超时: " + what);
            Thread.sleep(20);
        }
    }

    private static class NoopListener implements TurnListener {
        public void onTurnStart() {}
        public void onThinkingDelta(String d) {}
        public void onTextDelta(String d) {}
        public void onToolStart(ToolStep step) {}
        public void onToolEnd(ToolStep step) {}
        public void onTurnComplete(TurnResult r) {}
        public void onTurnError(String m, boolean a) {}
    }
}
