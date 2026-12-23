package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 12-23-adhoc-archive：session 文件路径编码/磁盘检查 + ClaudeCodeService.restoreSession 严格恢复。
 * 纯单测：不拉起真实 CLI 进程（测试子类覆写 sessionFileExists / createSession 返回 mock TerminalSession）。
 */
class ClaudeCodeArchiveTest {

    @TempDir
    Path tmp;

    // ===== encodeProjectDir / sessionFilePath / sessionFileExists =====

    @Test
    void encodeProjectDirMatchesClaudeProjectsNaming() {
        assertEquals("D--dida-SupplierV2", ClaudeCodeService.encodeProjectDir("D:\\dida\\SupplierV2"));
        assertEquals("D--dida-SupplierV2--claude-skills-create-supplier",
                ClaudeCodeService.encodeProjectDir("D:\\dida\\SupplierV2\\.claude\\skills\\create-supplier"));
        assertEquals("D--dida-SupplierV2", ClaudeCodeService.encodeProjectDir("D:\\dida\\SupplierV2\\"), "尾部反斜杠先去掉");
        assertEquals("D--dida-SupplierV2", ClaudeCodeService.encodeProjectDir("D:/dida/SupplierV2/"), "尾部斜杠先去掉");
        assertEquals("", ClaudeCodeService.encodeProjectDir(""), "空串返回空串");
        assertEquals("", ClaudeCodeService.encodeProjectDir(null));
        assertEquals("D--", ClaudeCodeService.encodeProjectDir("D:\\"), "盘符根保留原样（冒号+分隔符两个横线）");
        assertEquals("-work", ClaudeCodeService.encodeProjectDir("/work/"));
    }

    @Test
    void sessionFileChecksDiskPathAndRejectsPathTraversal() throws Exception {
        Path config = tmp.resolve("config");
        Path projectDir = config.resolve("projects").resolve("D--dida-SupplierV2");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("sid-abc_1.jsonl"), "{}");

        assertEquals(config.resolve("projects").resolve("D--dida-SupplierV2").resolve("sid-abc_1.jsonl"),
                ClaudeCodeService.sessionFilePath(config, "D:\\dida\\SupplierV2", "sid-abc_1"));
        assertTrue(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2", "sid-abc_1"));
        assertTrue(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2\\", "sid-abc_1"),
                "尾部斜杠不影响定位");
        assertFalse(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2", "sid-missing"));
        assertFalse(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\Other", "sid-abc_1"));
        assertFalse(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2", ""), "空 sessionId 拒绝");
        assertFalse(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2", "   "));
        assertFalse(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2", "../sid-abc_1"),
                "路径穿越 sessionId 拒绝");
        assertFalse(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2", "a/b"));
        assertFalse(ClaudeCodeService.sessionFileExists(config, "D:\\dida\\SupplierV2", ".."));
    }

    // ===== restoreSession =====

    private BotInstanceRepository repoWithInstance(BotInstance inst) {
        BotInstanceRepository repo = mock(BotInstanceRepository.class);
        when(repo.findById(inst.getId())).thenReturn(Optional.of(inst));
        when(repo.save(any(BotInstance.class))).thenAnswer(inv -> inv.getArgument(0));
        return repo;
    }

    @SuppressWarnings("unchecked")
    private static void seedSession(ClaudeCodeService svc, Long instanceId, TerminalSession session) throws Exception {
        Field f = ClaudeCodeService.class.getDeclaredField("sessions");
        f.setAccessible(true);
        ((Map<Long, TerminalSession>) f.get(svc)).put(instanceId, session);
    }

    /** 可覆写的测试子类：不触磁盘、不拉起真实 CLI */
    static class TestableService extends ClaudeCodeService {
        boolean fileExists = true;
        TerminalSession nextCreated;
        int createCalls;
        final List<String> keys = new ArrayList<>();
        final List<String> dirs = new ArrayList<>();
        final List<String> models = new ArrayList<>();

        TestableService(BotInstanceRepository repo) {
            super(repo);
        }

        @Override
        public boolean sessionFileExists(String workingDir, String sessionId) {
            return fileExists;
        }

        @Override
        TerminalSession createSession(String key, String workingDir, String model, int sandboxLevel) {
            createCalls++;
            keys.add(key);
            dirs.add(workingDir);
            models.add(model);
            return nextCreated;
        }
    }

    private BotInstance instance(long id) {
        BotInstance inst = new BotInstance();
        inst.setId(id);
        inst.setSandboxLevel(0);
        return inst;
    }

    private TerminalSession oldSession(String sid) {
        TerminalSession old = mock(TerminalSession.class);
        when(old.getClaudeSessionId()).thenReturn(sid);
        when(old.isAlive()).thenReturn(true);
        when(old.getWorkingDir()).thenReturn("/work");
        when(old.getConfiguredModel()).thenReturn("sonnet");
        when(old.getSandboxLevel()).thenReturn(0);
        return old;
    }

    @Test
    void restoreSessionReplacesMainSessionWithStrictResumeAndPersists() throws Exception {
        BotInstance inst = instance(5L);
        BotInstanceRepository repo = repoWithInstance(inst);
        TestableService svc = new TestableService(repo);
        TerminalSession old = oldSession("sid-old");
        seedSession(svc, 5L, old);
        TerminalSession restored = mock(TerminalSession.class);
        when(restored.getClaudeSessionId()).thenReturn("sid-A");
        svc.nextCreated = restored;

        svc.restoreSession(5L, "/work", "sonnet", "sid-A");

        assertEquals(1, svc.createCalls, "磁盘存在且配置变化 → 新建严格恢复会话");
        assertEquals("5:/work", svc.keys.get(0));
        assertEquals("/work", svc.dirs.get(0));
        assertEquals("sonnet", svc.models.get(0));
        verify(restored).setStrictResume(true);
        verify(restored).inheritSessionId("sid-A");
        verify(restored).start();
        verify(restored).setSessionIdListener(any());
        assertSame(restored, svc.getSession(5L), "新会话替换实例主会话");
        verify(old).destroy();
        verify(repo).save(inst);
        assertEquals("sid-A", inst.getLastClaudeSessionId());
        assertEquals("/work", inst.getLastClaudeSessionDir());
    }

    @Test
    void restoreSessionKeepsOldSessionWhenStrictStartFails() throws Exception {
        BotInstance inst = instance(5L);
        BotInstanceRepository repo = repoWithInstance(inst);
        TestableService svc = new TestableService(repo);
        TerminalSession old = oldSession("sid-old");
        seedSession(svc, 5L, old);
        TerminalSession restored = mock(TerminalSession.class);
        doThrow(new IOException("恢复会话失败（--resume sid-A）：resume boom")).when(restored).start();
        svc.nextCreated = restored;

        IOException ex = assertThrows(IOException.class,
                () -> svc.restoreSession(5L, "/work", "sonnet", "sid-A"));

        assertTrue(ex.getMessage().contains("恢复会话失败"), ex.getMessage());
        assertSame(old, svc.getSession(5L), "启动失败不得替换原实例主会话");
        verify(old, never()).destroy();
        verify(restored).destroy();
        verify(repo, never()).save(any());
        assertEquals("", inst.getLastClaudeSessionId(), "启动失败不得持久化恢复 session id");
    }

    @Test
    void restoreSessionFailsFastWhenSessionFileMissing() throws Exception {
        BotInstanceRepository repo = mock(BotInstanceRepository.class);
        TestableService svc = new TestableService(repo);
        svc.fileExists = false;
        TerminalSession old = oldSession("sid-old");
        seedSession(svc, 5L, old);

        assertThrows(IOException.class, () -> svc.restoreSession(5L, "/work", "sonnet", "sid-A"));

        assertEquals(0, svc.createCalls, "磁盘找不到 session 文件时不得创建/启动新终端");
        assertSame(old, svc.getSession(5L));
        verify(old, never()).destroy();
        verify(repo, never()).save(any());
    }

    @Test
    void restoreSessionRejectsBlankSessionId() throws Exception {
        BotInstanceRepository repo = mock(BotInstanceRepository.class);
        TestableService svc = new TestableService(repo);
        svc.fileExists = false;

        assertThrows(IOException.class, () -> svc.restoreSession(5L, "/work", "sonnet", "  "));
        assertEquals(0, svc.createCalls);
    }

    @Test
    void restoreSessionReusesLiveMatchingSession() throws Exception {
        BotInstance inst = instance(5L);
        BotInstanceRepository repo = repoWithInstance(inst);
        TestableService svc = new TestableService(repo);
        TerminalSession current = oldSession("sid-A");
        seedSession(svc, 5L, current);

        svc.restoreSession(5L, "/work", "sonnet", "sid-A");

        assertEquals(0, svc.createCalls, "当前存活主会话就是目标 session 且配置一致 → 复用");
        assertSame(current, svc.getSession(5L));
        verify(current, never()).start();
        verify(current, never()).destroy();
        verify(repo).save(inst);
        assertEquals("sid-A", inst.getLastClaudeSessionId());
    }
}