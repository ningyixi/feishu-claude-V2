package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 12-22 临时需求「管道已结束」回归测试 — 不起真实 claude CLI，用 FakeProcess 走 TerminalSession 启动/写入路径。
 * <p>
 * 覆盖三类根因：
 * 1) 空配置模型实例的配置比对不能拿 init 上报的 detectedModel 比对（否则每轮误重建终端）；
 * 2) 全新启动 / --resume 回退进程启动即退时，必须识别并重试，连续失败抛出含 stderr 摘要的 IOException；
 * 3) stdin 断管写失败后自动重启终端并重试写入一次，本轮正常拿到结果；无法恢复时返回可读错误而非裸「管道已结束」。
 */
class TerminalStartupRecoveryTest {

    @BeforeEach
    void shrinkRetryBudgetForTests() {
        System.setProperty("terminal.spawnMaxAttempts", "3");
        System.setProperty("terminal.spawnRetryBaseMs", "300");
    }

    @AfterEach
    void clearRetryBudget() {
        System.clearProperty("terminal.spawnMaxAttempts");
        System.clearProperty("terminal.spawnRetryBaseMs");
        System.clearProperty("terminal.resumeOnRestart");
    }

    // ===== 1) 配置模型 vs 检测模型 =====

    @Test
    void configuredModelDoesNotFollowDetectedModel() throws Exception {
        TerminalSession blank = new TerminalSession("k", "D:/work", "");
        JsonObject init = JsonParser.parseString(
                "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"sid-1\",\"model\":\"deepseek-v4.1-flash[1m]\"}")
                .getAsJsonObject();
        var processEvent = TerminalSession.class.getDeclaredMethod("processEvent", JsonObject.class);
        processEvent.setAccessible(true);
        processEvent.invoke(blank, init);

        assertEquals("deepseek-v4.1-flash[1m]", blank.getModel(), "展示用模型应回落 detectedModel");
        assertEquals("", blank.getConfiguredModel(), "配置比对用模型必须保持空串（默认模型）");

        TerminalSession explicit = new TerminalSession("k", "D:/work", "custom-model");
        processEvent.invoke(explicit, init);
        assertEquals("custom-model", explicit.getModel());
        assertEquals("custom-model", explicit.getConfiguredModel());
    }

    @Test
    void configCompareUsesConfiguredModelNotDetectedModel() {
        TerminalSession s = mock(TerminalSession.class);
        when(s.getConfiguredModel()).thenReturn("");
        when(s.getModel()).thenReturn("deepseek-v4.1-flash[1m]");
        when(s.getWorkingDir()).thenReturn("D:/work");
        when(s.getSandboxLevel()).thenReturn(SandboxPolicy.LEVEL_FULL);

        assertTrue(ClaudeCodeService.sameModelConfig(s, ""), "空配置 vs 空配置应视为不变");
        assertTrue(ClaudeCodeService.sameModelConfig(s, null), "null 与空串应归一为相同");
        assertFalse(ClaudeCodeService.sameModelConfig(s, "deepseek-v4.1-flash[1m]"));

        // 真实复用判断：空模型实例 init 后 detectedModel=deepseek... 不应判定配置变更
        assertFalse(ClaudeCodeService.needsRebuild(s, "D:/work", "", SandboxPolicy.LEVEL_FULL));
        assertFalse(ClaudeCodeService.needsRebuild(s, "D:/work", null, SandboxPolicy.LEVEL_FULL));
        assertTrue(ClaudeCodeService.needsRebuild(s, "D:/work", "other-model", SandboxPolicy.LEVEL_FULL));
        assertTrue(ClaudeCodeService.needsRebuild(s, "D:/other", "", SandboxPolicy.LEVEL_FULL));

        TerminalSession emptyDir = mock(TerminalSession.class);
        when(emptyDir.getWorkingDir()).thenReturn("");
        when(emptyDir.getConfiguredModel()).thenReturn("");
        when(emptyDir.getSandboxLevel()).thenReturn(SandboxPolicy.LEVEL_FULL);
        assertFalse(ClaudeCodeService.needsRebuild(emptyDir, null, null, SandboxPolicy.LEVEL_FULL),
                "workingDir=null 应与存储归一后的空串一致，不能误重建");
    }

    // ===== 2) 启动存活确认 + 重试 / resume 回退 =====

    @Test
    void freshSpawnEarlyExitRetriesThenThrowsReadableError() {
        String stderr = "'\"C:\\Users\\yixi.ning\\AppData\\Roaming\\npm\\\\node_modules\\@anthropic-ai\\claude-code\\bin\\claude.exe\"' "
                + "is not recognized as an internal or external command,\noperable program or batch file.";
        TestSession s = new TestSession("", cmd -> new FakeProcess(false, 1, stderr, false));

        long t0 = System.currentTimeMillis();
        IOException ex = assertThrows(IOException.class, s::start);
        long elapsed = System.currentTimeMillis() - t0;

        assertEquals(3, s.launched.size(), "全新启动即退应重试满 3 次（测试预算）");
        assertFalse(s.isAlive(), "连续失败后不得把死进程当存活");
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertTrue(msg.contains("not recognized"), "启动失败错误应包含 stderr 原始摘要: " + msg);
        assertTrue(msg.contains("自动更新"), "二进制缺失应提示可能正在自动更新: " + msg);
        assertTrue(elapsed >= 800, "重试之间应有指数退避等待，实际 " + elapsed + "ms");
    }

    @Test
    void freshSpawnEarlyExitIncludesNonBinaryStderrDetail() {
        TestSession s = new TestSession("", cmd -> new FakeProcess(false, 2, "fatal: config file broke", false));

        IOException ex = assertThrows(IOException.class, s::start);

        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertTrue(msg.contains("fatal: config file broke"), "非二进制缺失场景也要带 stderr 摘要: " + msg);
        assertTrue(msg.contains("exit=2"), "应含退出码: " + msg);
    }

    @Test
    void freshSpawnEarlyExitThenSuccessReturnsLiveSession() {
        int[] calls = {0};
        TestSession s = new TestSession("", cmd -> ++calls[0] == 1
                ? new FakeProcess(false, 1, "transient update", false)
                : new FakeProcess(true, 0, "", false));

        assertDoesNotThrow(s::start);

        assertEquals(2, s.launched.size(), "第一次启动即退后应重试成功");
        assertTrue(s.isAlive());
        s.destroy();
    }

    @Test
    void freshStartWaitsLivenessWindowBeforeDeclaringAlive() {
        TestSession s = new TestSession("", cmd -> new FakeProcess(true, 0, "", false, null, 1000L));

        long t0 = System.currentTimeMillis();
        assertDoesNotThrow(s::start);
        long elapsed = System.currentTimeMillis() - t0;

        assertTrue(elapsed >= 250, "start() 应等待存活确认窗口（300ms），实际 " + elapsed + "ms");
        assertTrue(s.isAlive());
        s.destroy();
    }

    @Test
    void resumeEarlyExitFallsBackToFreshWithLivenessCheck() {
        int[] fresh = {0};
        TestSession s = new TestSession("", cmd -> {
            if (cmd.contains("--resume")) return new FakeProcess(false, 1, "resume failed", false);
            return ++fresh[0] == 1
                    ? new FakeProcess(false, 1, "still updating", false)
                    : new FakeProcess(true, 0, "", false);
        });
        s.inheritSessionId("sid-resume");

        assertDoesNotThrow(s::start);

        assertEquals(3, s.launched.size(), "1 次 resume 失败 + 1 次全新启动即退 + 1 次全新启动成功");
        assertTrue(s.launched.get(0).contains("--resume"));
        assertTrue(s.launched.get(0).contains("sid-resume"));
        assertFalse(s.launched.get(1).contains("--resume"));
        assertFalse(s.launched.get(2).contains("--resume"));
        assertNull(s.getClaudeSessionId(), "resume 失败后应放弃旧 sessionID");
        assertTrue(s.isAlive());
        s.destroy();
    }

    @Test
    void resumeLaunchIOExceptionFallsBackToFresh() {
        TestSession s = new TestSession("", cmd -> {
            if (cmd.contains("--resume")) throw new IOException("spawn resume failed");
            return new FakeProcess(true, 0, "", false);
        });
        s.inheritSessionId("sid-resume");

        assertDoesNotThrow(s::start);

        assertEquals(2, s.launched.size(), "resume 抛 IOException 应回退全新启动");
        assertTrue(s.launched.get(0).contains("--resume"));
        assertFalse(s.launched.get(1).contains("--resume"));
        assertTrue(s.isAlive());
        s.destroy();
    }

    @Test
    void resumeSuccessKeepsSessionId() {
        TestSession s = new TestSession("", cmd -> new FakeProcess(true, 0, "", false));
        s.inheritSessionId("sid-resume");

        assertDoesNotThrow(s::start);

        assertEquals(1, s.launched.size());
        assertTrue(s.launched.get(0).contains("--resume"));
        assertEquals("sid-resume", s.getClaudeSessionId(), "resume 存活时不得清空 sessionID");
        assertTrue(s.isAlive());
        s.destroy();
    }

    // ===== 12-23-adhoc-archive：strictResume 严格恢复（失败即报错，绝不回退全新会话） =====

    @Test
    void strictResumeEarlyExitThrowsAndNeverFallsBackToFresh() {
        TestSession s = new TestSession("", cmd -> new FakeProcess(false, 1, "resume failed", false));
        s.setStrictResume(true);
        s.inheritSessionId("sid-resume");

        IOException ex = assertThrows(IOException.class, s::start);

        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertTrue(msg.contains("恢复会话失败"), "严格恢复失败应给出可读错误: " + msg);
        assertTrue(msg.contains("sid-resume"), msg);
        assertEquals(1, s.launched.size(), "只应 launch resume 一次，绝不回退全新启动");
        assertTrue(s.launched.get(0).contains("--resume"));
        assertFalse(s.isAlive());
        assertEquals("sid-resume", s.getClaudeSessionId(), "严格恢复失败不得清空 sessionID");
        assertEquals(msg, s.getLastStartFailure(), "lastStartFailure 应保留可读失败原因");
    }

    @Test
    void strictResumeSpawnIOExceptionThrowsAndNeverFallsBackToFresh() {
        TestSession s = new TestSession("", cmd -> {
            if (cmd.contains("--resume")) throw new IOException("spawn resume failed");
            return new FakeProcess(true, 0, "", false);
        });
        s.setStrictResume(true);
        s.inheritSessionId("sid-resume");

        IOException ex = assertThrows(IOException.class, s::start);

        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertTrue(msg.contains("恢复会话失败"), "严格恢复 spawn 异常应给出可读错误: " + msg);
        assertTrue(msg.contains("spawn resume failed"), msg);
        assertEquals(1, s.launched.size(), "只应 launch resume 一次，绝不回退全新启动");
        assertTrue(s.launched.get(0).contains("--resume"));
        assertFalse(s.isAlive());
        assertEquals("sid-resume", s.getClaudeSessionId(), "spawn 失败不得清空 sessionID");
    }

    @Test
    void strictResumeIgnoresResumeOnRestartDisabled() {
        System.setProperty("terminal.resumeOnRestart", "false");
        TestSession s = new TestSession("", cmd -> new FakeProcess(true, 0, "", false));
        s.setStrictResume(true);
        s.inheritSessionId("sid-strict");

        assertDoesNotThrow(s::start);

        assertEquals(1, s.launched.size());
        assertTrue(s.launched.get(0).contains("--resume"),
                "严格恢复不受 terminal.resumeOnRestart=false 影响，必须 --resume 而不是静默全新会话");
        assertTrue(s.launched.get(0).contains("sid-strict"), s.launched.get(0).toString());
        s.destroy();
    }

    @Test
    void nonStrictResumeHonorsResumeOnRestartDisabled() {
        System.setProperty("terminal.resumeOnRestart", "false");
        TestSession s = new TestSession("", cmd -> new FakeProcess(true, 0, "", false));
        s.inheritSessionId("sid-strict");

        assertDoesNotThrow(s::start);

        assertEquals(1, s.launched.size());
        assertFalse(s.launched.get(0).contains("--resume"),
                "非严格模式下 terminal.resumeOnRestart=false 仍应走全新启动");
        s.destroy();
    }

    @Test
    void strictResumeReaderExitBeforeInitKeepsSessionId() throws Exception {
        FakeProcess[] proc = new FakeProcess[1];
        TestSession s = new TestSession("", cmd -> {
            proc[0] = new FakeProcess(true, 0, "", false);
            return proc[0];
        });
        s.setStrictResume(true);
        s.inheritSessionId("sid-resume");

        assertDoesNotThrow(s::start);
        // resume 进程在 init 事件前退出（stdout EOF，reader 线程走 finally 分支）
        proc[0].stdoutWriter.close();
        long deadline = System.currentTimeMillis() + 3000;
        while (s.isAlive() && System.currentTimeMillis() < deadline) Thread.sleep(20);

        assertFalse(s.isAlive());
        assertEquals("sid-resume", s.getClaudeSessionId(),
                "strictResume 下 reader 在 init 前退出也不得清空 sessionID（不能静默变全新会话）");
        s.destroy();
    }

    // ===== 3) stdin 断管自愈 =====

    @Test
    void brokenPipeAutoRetriesAndDeliversResult() {
        int[] calls = {0};
        TestSession s = new TestSession("", cmd -> ++calls[0] == 1
                ? new FakeProcess(true, 0, "", true)                              // 首次写抛「管道已结束」
                : new FakeProcess(true, 0, "", false, "retry-ok", 0L));           // 重启后正常写入并回 result
        RecordingListener listener = new RecordingListener();

        String reply = s.sendMessage("hello", listener);

        assertEquals("retry-ok", reply, "重启后应自动重发同一条消息并拿到本轮结果");
        assertEquals(2, s.launched.size(), "断管后应重启终端并重试写入一次");
        assertEquals(1, listener.starts, "onTurnStart 只应触发一次（重试不重复触发）");
        assertTrue(listener.errors.isEmpty(), "重试成功不应回调 onTurnError: " + listener.errors);
        assertTrue(s.isAlive());
        s.destroy();
    }

    @Test
    void brokenPipeRestartFailureReturnsReadableErrorWithoutRawPipeMessage() {
        int[] calls = {0};
        TestSession s = new TestSession("", cmd -> ++calls[0] == 1
                ? new FakeProcess(true, 0, "", true)
                : new FakeProcess(false, 1, "'claude.exe' is not recognized", false));
        RecordingListener listener = new RecordingListener();

        String reply = s.sendMessage("hello", listener);

        assertTrue(reply.startsWith("❌"), reply);
        assertFalse(reply.contains("管道已结束"), "不应把裸 JDK 管道异常甩给用户: " + reply);
        assertTrue(reply.contains("重启失败") || reply.contains("请重试"), "应给出可读中文提示: " + reply);
        assertEquals(4, s.launched.size(), "1 次首启 + 重启重试 3 次（测试预算）");
        assertFalse(listener.errors.isEmpty(), "应通知监听器本轮失败");
        assertTrue(listener.starts >= 1);
        s.destroy();
    }

    // ===== 4) 12-27 CLI 自动更新窗口：扩大重试预算 + Windows 命令解析回退 + 可读错误 =====

    @Test
    void transientMissingCommandIOPExceptionRetriesThenSucceeds() {
        int[] calls = {0};
        TestSession s = new TestSession("", cmd -> {
            if (++calls[0] <= 2) throw new IOException(TerminalSession.UNRESOLVED_CLAUDE_COMMAND_MESSAGE);
            return new FakeProcess(true, 0, "", false);
        });

        assertDoesNotThrow(s::start, "CLI 命令短暂不可用恢复后应在重试预算内成功启动");

        assertEquals(3, s.launched.size(), "前两次解析/启动 IOException 后第 3 次成功");
        assertTrue(s.isAlive());
        s.destroy();
    }

    @Test
    void windowsUnresolvedCommandThrowsReadableErrorNotCreateProcess() {
        int[] buildCalls = {0};
        WindowsStubSession s = new WindowsStubSession("", cmd -> new FakeProcess(true, 0, "", false), true);
        s.resolveResult = null;
        s.onBuildCommand = () -> buildCalls[0]++;

        IOException ex = assertThrows(IOException.class, s::start);

        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertTrue(msg.contains("自动更新"), "未找到 claude 应提示可能正在自动更新: " + msg);
        assertFalse(msg.contains("CreateProcess"), "不得暴露裸 CreateProcess error=2: " + msg);
        assertFalse(msg.contains("Cannot run program"), msg);
        assertTrue(s.launched.isEmpty(), "解析不到命令时不得调用 ProcessBuilder 启动裸 claude");
        assertEquals(3, buildCalls[0], "未找到命令也应在重试预算内继续重试（测试预算 3 次）");
        assertFalse(s.isAlive());
        assertTrue(s.getLastStartFailure().contains("自动更新"), "lastStartFailure 应保留可读原因");
    }

    @Test
    void windowsTransientlyUnresolvedCommandRetriesThenStarts() {
        WindowsStubSession s = new WindowsStubSession("", cmd -> new FakeProcess(true, 0, "", false), true);
        s.resolveResult = null;
        s.resolveSequence = new String[]{null, "C:\\Users\\test\\AppData\\Roaming\\npm\\claude.cmd"};

        assertDoesNotThrow(s::start, "命令短暂缺失后恢复应重试成功");

        assertEquals(1, s.launched.size(), "恢复后只启动一次");
        List<String> launchedCmd = s.launched.get(0);
        assertEquals(List.of("cmd.exe", "/c", "C:\\Users\\test\\AppData\\Roaming\\npm\\claude.cmd"),
                launchedCmd.subList(0, 3), "Windows 下 .cmd 必须经 cmd.exe /c 包装");
        assertTrue(s.isAlive());
        s.destroy();
    }

    @Test
    void windowsResolvedCmdWrapsWithCmdExe() throws Exception {
        WindowsStubSession s = new WindowsStubSession("", cmd -> new FakeProcess(true, 0, "", false), true);
        s.resolveResult = "C:\\Users\\test\\AppData\\Roaming\\npm\\claude.cmd";

        List<String> cmd = s.buildCommand();

        assertEquals("cmd.exe", cmd.get(0));
        assertEquals("/c", cmd.get(1));
        assertEquals("C:\\Users\\test\\AppData\\Roaming\\npm\\claude.cmd", cmd.get(2));
    }

    @Test
    void resolveCommandInScansPathThenFallbackNpmDirs(@TempDir Path tempDir) throws Exception {
        Path pathDir = Files.createDirectories(tempDir.resolve("path"));
        Path fallbackDir = Files.createDirectories(tempDir.resolve("npm"));

        // PATH 里没有 claude，但回退目录（%APPDATA%\npm）有 → 应找到
        Path fallbackCmd = Files.createFile(fallbackDir.resolve("claude.cmd"));
        assertEquals(fallbackCmd.toAbsolutePath().toString(),
                TerminalSession.resolveCommandIn("claude", pathDir.toString(),
                        List.of(fallbackDir.toString()), true),
                "PATH 无 npm 目录时应回退查找全局 npm 目录");

        // 完全不存在 → 返回 null（不再回退裸命令名）
        assertNull(TerminalSession.resolveCommandIn("claude", pathDir.toString(),
                List.of(tempDir.resolve("missing").toString()), true),
                "Windows 下找不到命令必须返回 null");

        // PATH 优先于回退目录
        Path pathExe = Files.createFile(pathDir.resolve("claude.exe"));
        assertEquals(pathExe.toAbsolutePath().toString(),
                TerminalSession.resolveCommandIn("claude", pathDir.toString(),
                        List.of(fallbackDir.toString()), true),
                "PATH 中已存在时应优先返回 PATH 解析结果");

        // 非 Windows 原样返回命令名
        assertEquals("claude", TerminalSession.resolveCommandIn("claude", null, List.of(), false));
    }

    @Test
    void defaultSpawnRetryBudgetCoversCliUpdateWindow() throws Exception {
        java.lang.reflect.Field attemptsField = TerminalSession.class.getDeclaredField("DEFAULT_SPAWN_MAX_ATTEMPTS");
        attemptsField.setAccessible(true);
        int attempts = attemptsField.getInt(null);
        java.lang.reflect.Field baseField = TerminalSession.class.getDeclaredField("DEFAULT_SPAWN_RETRY_BASE_MS");
        baseField.setAccessible(true);
        long base = baseField.getLong(null);
        java.lang.reflect.Field maxField = TerminalSession.class.getDeclaredField("SPAWN_RETRY_MAX_DELAY_MS");
        maxField.setAccessible(true);
        long maxDelay = maxField.getLong(null);

        assertTrue(attempts >= 7, "默认重试次数应 ≥7，实际 " + attempts);
        long totalWait = 0;
        long delay = base;
        for (int i = 1; i < attempts; i++) {
            totalWait += delay;
            delay = Math.min(delay * 2, maxDelay);
        }
        assertTrue(totalWait >= 20_000L, "默认退避总时长应覆盖 ≥20s 更新窗口，实际 " + totalWait + "ms");
    }

    // ===== 测试替身 =====

    @FunctionalInterface
    interface Launcher {
        Process launch(List<String> command) throws IOException;
    }

    /** 可覆写 spawn 的 TerminalSession：buildCommand/launchProcess 均不拉起真实进程 */
    static final class TestSession extends TerminalSession {
        final List<List<String>> launched = new CopyOnWriteArrayList<>();
        private final Launcher launcher;

        TestSession(String model, Launcher launcher) {
            super("test-session", "", model);
            this.launcher = launcher;
        }

        @Override
        List<String> buildCommand() {
            return new ArrayList<>(List.of("fake-claude"));
        }

        @Override
        Process launchProcess(List<String> command) throws IOException {
            launched.add(List.copyOf(command));
            return launcher.launch(command);
        }
    }

    /** 可模拟 Windows 环境与命令解析结果的会话（不依赖真实 os.name/PATH/APPDATA） */
    static final class WindowsStubSession extends TerminalSession {
        final List<List<String>> launched = new CopyOnWriteArrayList<>();
        private final Launcher launcher;
        private final boolean windows;
        volatile String resolveResult;
        volatile String[] resolveSequence;
        private int resolveCalls;
        volatile Runnable onBuildCommand;

        WindowsStubSession(String model, Launcher launcher, boolean windows) {
            super("test-session-win", "", model);
            this.launcher = launcher;
            this.windows = windows;
        }

        @Override
        boolean isWindows() { return windows; }

        @Override
        String resolveCommand(String command) {
            if (resolveSequence != null && resolveCalls < resolveSequence.length) {
                return resolveSequence[resolveCalls++];
            }
            return resolveResult;
        }

        @Override
        List<String> buildCommand() throws IOException {
            if (onBuildCommand != null) onBuildCommand.run();
            return super.buildCommand();
        }

        @Override
        Process launchProcess(List<String> command) throws IOException {
            launched.add(List.copyOf(command));
            return launcher.launch(command);
        }
    }

    /** 内存假进程：可模拟存活/启动即退/stderr 输出/写 stdin 断管/收到消息后回 result */
    static final class FakeProcess extends Process {
        volatile boolean alive;
        final int exitCode;
        final byte[] stderrBytes;
        final boolean throwOnWrite;
        final String resultOnWrite;
        final long waitBlockMs;
        final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        final PipedInputStream stdoutReader;
        final PipedOutputStream stdoutWriter = new PipedOutputStream();
        final PipedInputStream stderrReader;
        final PipedOutputStream stderrWriter = new PipedOutputStream();

        FakeProcess(boolean alive, int exitCode, String stderr, boolean throwOnWrite) {
            this(alive, exitCode, stderr, throwOnWrite, null, 0L);
        }

        FakeProcess(boolean alive, int exitCode, String stderr, boolean throwOnWrite,
                    String resultOnWrite, long waitBlockMs) {
            this.alive = alive;
            this.exitCode = exitCode;
            this.stderrBytes = stderr == null ? new byte[0] : stderr.getBytes(StandardCharsets.UTF_8);
            this.throwOnWrite = throwOnWrite;
            this.resultOnWrite = resultOnWrite;
            this.waitBlockMs = waitBlockMs;
            try {
                stdoutReader = new PipedInputStream(stdoutWriter);
                stderrReader = new PipedInputStream(stderrWriter);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public OutputStream getOutputStream() {
            if (throwOnWrite) {
                return new OutputStream() {
                    @Override public void write(int b) throws IOException { throw new IOException("管道已结束。"); }
                    @Override public void write(byte[] b, int off, int len) throws IOException { throw new IOException("管道已结束。"); }
                };
            }
            if (resultOnWrite != null) {
                return new OutputStream() {
                    final ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    boolean responded;

                    @Override public void write(int b) throws IOException {
                        buf.write(b);
                        maybeRespond();
                    }

                    @Override public void write(byte[] b, int off, int len) throws IOException {
                        buf.write(b, off, len);
                        maybeRespond();
                    }

                    private void maybeRespond() throws IOException {
                        if (responded) return;
                        for (byte c : buf.toByteArray()) {
                            if (c == '\n') {
                                responded = true;
                                String line = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\""
                                        + resultOnWrite + "\"}\n";
                                stdoutWriter.write(line.getBytes(StandardCharsets.UTF_8));
                                stdoutWriter.flush();
                                return;
                            }
                        }
                    }
                };
            }
            return stdin;
        }

        @Override
        public InputStream getInputStream() {
            return stdoutReader;
        }

        @Override
        public InputStream getErrorStream() {
            if (!alive && stderrBytes.length > 0) return new ByteArrayInputStream(stderrBytes);
            return stderrReader;
        }

        @Override
        public int waitFor() {
            return exitCode;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            if (!alive) return true;
            if (waitBlockMs > 0) {
                long sleep = Math.min(waitBlockMs, unit.toMillis(timeout));
                if (sleep > 0) {
                    try { Thread.sleep(sleep); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            }
            return !alive;
        }

        @Override
        public int exitValue() {
            if (alive) throw new IllegalThreadStateException();
            return exitCode;
        }

        @Override
        public void destroy() {
            alive = false;
            closeQuietly(stdoutWriter);
            closeQuietly(stdoutReader);
            closeQuietly(stderrWriter);
            closeQuietly(stderrReader);
        }

        @Override
        public Process destroyForcibly() {
            destroy();
            return this;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public long pid() {
            return 4242L;
        }

        @Override
        public java.util.stream.Stream<ProcessHandle> descendants() {
            return java.util.stream.Stream.empty();
        }

        private static void closeQuietly(java.io.Closeable c) {
            try { c.close(); } catch (IOException ignored) {}
        }
    }

    static final class RecordingListener implements TurnListener {
        final List<String> errors = new ArrayList<>();
        int starts;

        @Override public void onTurnStart() { starts++; }
        @Override public void onThinkingDelta(String delta) {}
        @Override public void onTextDelta(String delta) {}
        @Override public void onToolStart(ToolStep step) {}
        @Override public void onToolEnd(ToolStep step) {}
        @Override public void onTurnComplete(TurnResult result) {}
        @Override public void onTurnError(String message, boolean aborted) { errors.add(message); }
    }
}