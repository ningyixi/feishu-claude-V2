package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.config.RequestIdentity;
import com.lark.oapi.sample.ws.controller.AdHocController;
import com.lark.oapi.sample.ws.model.entity.AdHocChat;
import com.lark.oapi.sample.ws.model.entity.AdHocTask;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SupplierKbEntry;
import com.lark.oapi.sample.ws.repository.AdHocChatRepository;
import com.lark.oapi.sample.ws.repository.AdHocTaskRepository;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SupplierWikiRevisionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 12-23-adhoc-archive：临时需求归档与读取存档 — MockMvc → 真实 AdHocController → 真实 AdHocService
 * （只 mock 仓储 / KB / Wiki / Claude / 飞书 / 员工权限底座）。覆盖 AC1–AC6：
 * create 强制 newSession + 归属、ask 归档/归属拒绝、会话回写（含归属切换竞态）、archive 快照与列表、
 * restore 成功/磁盘缺失/空 session/恢复失败/跨实例。
 */
class AdHocArchiveTest {

    private MockMvc mvc;
    private Harness h;

    private static class Harness {
        AdHocTaskRepository taskRepo = mock(AdHocTaskRepository.class);
        AdHocChatRepository chatRepo = mock(AdHocChatRepository.class);
        BotInstanceRepository instanceRepo = mock(BotInstanceRepository.class);
        SupplierKbService kb = mock(SupplierKbService.class);
        SupplierWikiService wiki = mock(SupplierWikiService.class);
        SupplierWikiRevisionRepository wikiRevisions = mock(SupplierWikiRevisionRepository.class);
        ClaudeCodeService claude = mock(ClaudeCodeService.class);
        FeishuBotService feishu = mock(FeishuBotService.class);
        EmployeeService employees = mock(EmployeeService.class);
        AdHocService service;

        final Map<Long, AdHocTask> tasks = new LinkedHashMap<>();
        final Map<Long, BotInstance> instances = new LinkedHashMap<>();
        final Map<Long, List<AdHocChat>> chats = new LinkedHashMap<>();
        final AtomicLong nextTaskId = new AtomicLong(1);
        final AtomicLong nextChatId = new AtomicLong(1);
        BotInstance inst;

        Harness() {
            service = new AdHocService(taskRepo, chatRepo, instanceRepo, kb, wiki, wikiRevisions, claude, feishu);
            service.starter = (name, r) -> r.run();   // 同步执行对话轮
            service.sleeper = ms -> { };

            when(taskRepo.save(any(AdHocTask.class))).thenAnswer(inv -> {
                AdHocTask t = inv.getArgument(0);
                if (t.getId() == null) t.setId(nextTaskId.getAndIncrement());
                tasks.put(t.getId(), t);
                return t;
            });
            when(taskRepo.findById(anyLong())).thenAnswer(inv ->
                    Optional.ofNullable(tasks.get(inv.getArgument(0, Long.class))));
            when(taskRepo.findAll()).thenAnswer(inv -> List.copyOf(tasks.values()));
            when(taskRepo.findAllByOrderByIdDesc()).thenAnswer(inv -> {
                List<AdHocTask> list = new ArrayList<>(tasks.values());
                list.sort((a, b) -> Long.compare(b.getId(), a.getId()));
                return list;
            });

            inst = new BotInstance();
            inst.setId(5L);
            inst.setEnabled(true);
            inst.setName("测试实例");
            inst.setClaudeWorkingDir("/work");
            inst.setClaudeModel("sonnet");
            instances.put(5L, inst);
            when(instanceRepo.findById(anyLong())).thenAnswer(inv ->
                    Optional.ofNullable(instances.get(inv.getArgument(0, Long.class))));
            when(instanceRepo.save(any(BotInstance.class))).thenAnswer(inv -> inv.getArgument(0));

            when(kb.list(anyString())).thenAnswer(inv -> List.of());
            when(kb.stage(anyString(), anyString(), anyString(), nullable(String.class)))
                    .thenReturn(new SupplierKbEntry());
            when(chatRepo.save(any(AdHocChat.class))).thenAnswer(inv -> {
                AdHocChat c = inv.getArgument(0);
                if (c.getId() == null) c.setId(nextChatId.getAndIncrement());
                chats.computeIfAbsent(c.getTaskId(), k -> new ArrayList<>()).add(c);
                return c;
            });
            when(chatRepo.findByTaskIdOrderByIdAsc(anyLong())).thenAnswer(inv ->
                    List.copyOf(chats.getOrDefault(inv.getArgument(0, Long.class), List.of())));
            when(chatRepo.findByStatus(anyString())).thenReturn(List.of());

            when(claude.chat(anyLong(), anyString(), anyString(), anyString(), nullable(String.class), any(TurnListener.class)))
                    .thenAnswer(inv -> "好的");
            when(claude.getSession(anyLong())).thenReturn(null);
            when(wikiRevisions.findFirstByKbCodeOrderByIdDesc(anyString())).thenReturn(Optional.empty());
            when(wikiRevisions.findFirstByKbCodeAndStatusOrderByIdDesc(anyString(), anyString())).thenReturn(Optional.empty());
            when(feishu.notifyUserChecked(nullable(Long.class), nullable(String.class), nullable(String.class)))
                    .thenReturn(FeishuBotService.NotifyResult.OK);
        }

        AdHocTask addTask(long id, Long instanceId, boolean archived) {
            AdHocTask t = new AdHocTask();
            t.setId(id);
            t.setName("任务-" + id);
            t.setKbCode("adhoc-" + id);
            t.setInstanceId(instanceId);
            t.setStatus("READY");
            t.setWikiStatus("READY");
            t.setError("");
            t.setArchived(archived);
            tasks.put(id, t);
            if (id >= nextTaskId.get()) nextTaskId.set(id + 1);
            return t;
        }

        AdHocTask archivedTask(long id, String sessionId) {
            AdHocTask t = addTask(id, 5L, true);
            t.setSessionId(sessionId);
            t.setArchivedAt(java.time.LocalDateTime.now().minusMinutes(10));
            t.setArchivedInstanceId(5L);
            t.setArchivedInstanceName("测试实例");
            t.setArchivedSessionDir("/work");
            return t;
        }

        void addChat(long taskId, String status) {
            AdHocChat c = new AdHocChat();
            c.setId(nextChatId.getAndIncrement());
            c.setTaskId(taskId);
            c.setRole("agent");
            c.setStatus(status);
            c.setText("");
            chats.computeIfAbsent(taskId, k -> new ArrayList<>()).add(c);
        }

        BotInstance addInstance(long id, String name, String dir, String model) {
            BotInstance b = new BotInstance();
            b.setId(id);
            b.setEnabled(true);
            b.setName(name);
            b.setClaudeWorkingDir(dir);
            b.setClaudeModel(model);
            instances.put(id, b);
            return b;
        }
    }

    @BeforeEach
    void setUp() {
        h = new Harness();
        mvc = MockMvcBuilders.standaloneSetup(new AdHocController(h.service, h.employees)).build();
    }

    private static MockHttpServletRequestBuilder asAdmin(MockHttpServletRequestBuilder b) {
        return b.requestAttr(RequestIdentity.ATTR_KIND, RequestIdentity.Kind.ADMIN);
    }

    private String json(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonObject postJson(MockHttpServletRequestBuilder b, String body) throws Exception {
        return JsonParser.parseString(json(b.contentType("application/json").content(body))).getAsJsonObject();
    }

    // ===== AC1：创建强制新 session + 记录实例会话归属 =====

    @Test
    void createForcesNewSessionAndSetsActiveOwner() throws Exception {
        JsonObject resp = postJson(asAdmin(post("/api/ad-hoc-tasks")),
                "{\"name\":\"新任务\",\"instanceId\":5}");

        assertEquals("DRAFT", resp.get("status").getAsString(), resp.toString());
        assertFalse(resp.get("archived").getAsBoolean());
        assertEquals("", resp.get("sessionId").getAsString());
        verify(h.claude).newSession(5L, "/work", "sonnet");
        assertEquals(Long.valueOf(1L), h.inst.getActiveAdHocTaskId(), "实例当前主会话归属新任务 id");
        verify(h.instanceRepo).save(h.inst);
        assertEquals(1, h.service.listJson().size());
    }

    // ===== 删除任务：悬空 activeAdHocTaskId 清理 =====

    @Test
    void deleteClearsInstanceActiveOwnerOnlyWhenItPointsToDeletedTask() {
        h.addTask(1, 5L, false);
        h.inst.setActiveAdHocTaskId(1L);

        h.service.delete(1L);

        assertNull(h.inst.getActiveAdHocTaskId(), "删除实例当前主会话归属的任务后必须清空悬空 owner");
        verify(h.instanceRepo).save(h.inst);
    }

    @Test
    void deleteLeavesInstanceActiveOwnerWhenItBelongsToAnotherTask() {
        h.addTask(1, 5L, false);
        h.inst.setActiveAdHocTaskId(2L);

        h.service.delete(1L);

        assertEquals(Long.valueOf(2L), h.inst.getActiveAdHocTaskId(), "不得动其它任务/其它实例的归属");
        verify(h.instanceRepo, never()).save(any());
    }

    // ===== AC4：归档任务 / 实例归属其它任务时拒绝对话 =====

    @Test
    void archivedTaskCannotChat() throws Exception {
        AdHocTask t = h.addTask(1, 5L, true);

        String resp = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/chat"))
                        .contentType("application/json").content("{\"question\":\"继续\"}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertTrue(JsonParser.parseString(resp).getAsJsonObject().get("error").getAsString().contains("已归档"),
                resp);
        verify(h.claude, never()).chat(anyLong(), anyString(), anyString(), anyString(),
                nullable(String.class), any(TurnListener.class));
        assertTrue(t.isArchived());
    }

    @Test
    void askRejectedWhenInstanceSessionBelongsToAnotherTask() throws Exception {
        h.addTask(1, 5L, false);
        h.inst.setActiveAdHocTaskId(2L);

        String resp = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/chat"))
                        .contentType("application/json").content("{\"question\":\"你好\"}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        String error = JsonParser.parseString(resp).getAsJsonObject().get("error").getAsString();
        assertTrue(error.contains("另一个临时需求") && error.contains("#2"), error);
        verify(h.claude, never()).chat(anyLong(), anyString(), anyString(), anyString(),
                nullable(String.class), any(TurnListener.class));
        assertTrue(h.chats.getOrDefault(1L, List.of()).isEmpty(), "被拒对话不落对话行");
    }

    // ===== 会话 id 回写 + 归属切换竞态保护 =====

    @Test
    void askWritesBackLatestSessionIdToTask() throws Exception {
        AdHocTask t = h.addTask(1, 5L, false);
        TerminalSession ts = mock(TerminalSession.class);
        when(ts.getClaudeSessionId()).thenReturn("sid-A");
        when(h.claude.getSession(5L)).thenReturn(ts);

        postJson(asAdmin(post("/api/ad-hoc-tasks/1/chat")), "{\"question\":\"在吗\"}");

        assertEquals("sid-A", t.getSessionId(), "对话结束后回写当前终端 sessionId");
        assertEquals("DONE", h.chats.get(1L).get(1).getStatus());
    }

    @Test
    void askDoesNotOverwriteSessionIdWhenOwnerSwitchedDuringTurn() throws Exception {
        AdHocTask t = h.addTask(1, 5L, false);
        t.setSessionId("sid-old");
        h.inst.setActiveAdHocTaskId(1L);
        TerminalSession ts = mock(TerminalSession.class);
        when(ts.getClaudeSessionId()).thenReturn("sid-new-task2");
        when(h.claude.getSession(5L)).thenReturn(ts);
        when(h.claude.chat(anyLong(), anyString(), anyString(), anyString(), nullable(String.class), any(TurnListener.class)))
                .thenAnswer(inv -> {
                    // 对话进行中，同实例新任务/读取存档把主会话归属切到任务 2
                    h.inst.setActiveAdHocTaskId(2L);
                    return "好的";
                });

        postJson(asAdmin(post("/api/ad-hoc-tasks/1/chat")), "{\"question\":\"在吗\"}");

        assertEquals("sid-old", t.getSessionId(), "实例归属已切换 → 不得把别人新 session 记到旧任务上");
    }

    // ===== AC2：归档快照 + 列表分流 =====

    @Test
    void archiveRecordsSnapshotAndMovesTaskOutOfActiveList() throws Exception {
        AdHocTask t = h.addTask(1, 5L, false);
        h.inst.setActiveAdHocTaskId(1L);
        TerminalSession ts = mock(TerminalSession.class);
        when(ts.getClaudeSessionId()).thenReturn("sid-A");
        when(h.claude.getSession(5L)).thenReturn(ts);
        h.addChat(1L, "DONE");
        h.addChat(1L, "DONE");
        AdHocTask activeSameInstance = h.addTask(2, 5L, false);
        h.addTask(3, 6L, false);

        JsonObject resp = postJson(asAdmin(post("/api/ad-hoc-tasks/1/archive")), "{}");

        assertTrue(resp.get("archived").getAsBoolean(), resp.toString());
        assertEquals("sid-A", resp.get("sessionId").getAsString());
        assertEquals(5L, resp.get("archivedInstanceId").getAsLong());
        assertEquals("测试实例", resp.get("archivedInstanceName").getAsString());
        assertEquals("/work", resp.get("archivedSessionDir").getAsString());
        assertFalse(resp.get("archivedAt").getAsString().isBlank(), "详情带归档时间");
        assertTrue(t.isArchived());
        assertNotNull(t.getArchivedAt());

        // 主列表不含归档任务；instanceId 过滤只剩同实例未归档任务
        JsonArray active = JsonParser.parseString(json(get("/api/ad-hoc-tasks"))).getAsJsonArray();
        assertEquals(2, active.size(), active.toString());
        for (var el : active) assertNotEquals(1L, el.getAsJsonObject().get("id").getAsLong());

        JsonArray filtered = JsonParser.parseString(json(get("/api/ad-hoc-tasks?instanceId=5"))).getAsJsonArray();
        assertEquals(1, filtered.size(), filtered.toString());
        assertEquals(2L, filtered.get(0).getAsJsonObject().get("id").getAsLong());
        assertEquals(2L, activeSameInstance.getId());

        // 存档列表含它且 chatCount 正确
        JsonArray archived = JsonParser.parseString(json(get("/api/ad-hoc-tasks/archived"))).getAsJsonArray();
        assertEquals(1, archived.size(), archived.toString());
        JsonObject row = archived.get(0).getAsJsonObject();
        assertEquals(1L, row.get("id").getAsLong());
        assertEquals(1L, row.get("taskId").getAsLong());
        assertEquals("任务-1", row.get("name").getAsString());
        assertEquals(5L, row.get("instanceId").getAsLong());
        assertEquals("测试实例", row.get("instanceName").getAsString());
        assertEquals("sid-A", row.get("sessionId").getAsString());
        assertEquals("/work", row.get("workingDir").getAsString());
        assertEquals("READY", row.get("status").getAsString());
        assertFalse(row.get("archivedAt").getAsString().isBlank());
        assertEquals(2, row.get("chatCount").getAsInt());
        assertTrue(row.has("createdAt"));
        assertTrue(row.has("updatedAt"));
    }

    @Test
    void archiveRejectedWhileChatPending() throws Exception {
        AdHocTask t = h.addTask(1, 5L, false);
        h.addChat(1L, "PENDING");

        String resp = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/archive"))
                        .contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertTrue(JsonParser.parseString(resp).getAsJsonObject().get("error").getAsString().contains("对话正在进行中"), resp);
        assertFalse(t.isArchived(), "被拒归档不修改任务");
    }

    // ===== AC5/AC6：读取存档 =====

    @Test
    void restoreSucceedsAndMakesTaskActiveAgain() throws Exception {
        AdHocTask t = h.archivedTask(1, "sid-A");
        when(h.claude.sessionFileExists("/work", "sid-A")).thenReturn(true);

        JsonObject resp = postJson(asAdmin(post("/api/ad-hoc-tasks/1/restore")), "{\"instanceId\":5}");

        assertEquals(false, resp.get("archived").getAsBoolean(), resp.toString());
        assertEquals("sid-A", resp.get("sessionId").getAsString());
        assertEquals(5L, resp.get("instanceId").getAsLong());
        verify(h.claude).restoreSession(5L, "/work", "sonnet", "sid-A");

        assertFalse(t.isArchived());
        assertNull(t.getArchivedAt());
        assertNull(t.getArchivedInstanceId());
        assertEquals("", t.getArchivedInstanceName());
        assertEquals("", t.getArchivedSessionDir());
        assertEquals(Long.valueOf(5L), t.getInstanceId());
        assertEquals("sid-A", t.getSessionId());
        assertEquals(Long.valueOf(1L), h.inst.getActiveAdHocTaskId(), "恢复后实例主会话归属该任务");

        JsonArray active = JsonParser.parseString(json(get("/api/ad-hoc-tasks"))).getAsJsonArray();
        assertEquals(1, active.size(), active.toString());
        assertEquals(1L, active.get(0).getAsJsonObject().get("id").getAsLong());
        JsonArray archived = JsonParser.parseString(json(get("/api/ad-hoc-tasks/archived"))).getAsJsonArray();
        assertEquals(0, archived.size(), "恢复后从存档列表消失");
    }

    @Test
    void restoreReturnsSessionMissingWhenFileAbsent() throws Exception {
        AdHocTask t = h.archivedTask(1, "sid-A");
        when(h.claude.sessionFileExists("/work", "sid-A")).thenReturn(false);

        String resp = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/restore"))
                        .contentType("application/json").content("{\"instanceId\":5}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonObject o = JsonParser.parseString(resp).getAsJsonObject();
        assertEquals("SESSION_MISSING", o.get("code").getAsString(), resp);
        String error = o.get("error").getAsString();
        assertTrue(error.contains("读取不了存档") && error.contains("磁盘"), error);
        verify(h.claude, never()).restoreSession(anyLong(), anyString(), anyString(), anyString());
        assertTrue(t.isArchived(), "失败不改任务状态");
    }

    @Test
    void restoreReturnsSessionEmptyWhenNoSessionRecorded() throws Exception {
        AdHocTask t = h.archivedTask(1, "");

        String resp = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/restore"))
                        .contentType("application/json").content("{\"instanceId\":5}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonObject o = JsonParser.parseString(resp).getAsJsonObject();
        assertEquals("SESSION_EMPTY", o.get("code").getAsString(), resp);
        assertTrue(o.get("error").getAsString().contains("读取不了存档"), resp);
        verify(h.claude, never()).sessionFileExists(anyString(), anyString());
        verify(h.claude, never()).restoreSession(anyLong(), anyString(), anyString(), anyString());
        assertTrue(t.isArchived());
    }

    @Test
    void restoreReturnsResumeFailedWhenStrictResumeThrows() throws Exception {
        AdHocTask t = h.archivedTask(1, "sid-A");
        when(h.claude.sessionFileExists("/work", "sid-A")).thenReturn(true);
        doThrow(new IOException("resume boom")).when(h.claude).restoreSession(5L, "/work", "sonnet", "sid-A");

        String resp = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/restore"))
                        .contentType("application/json").content("{\"instanceId\":5}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonObject o = JsonParser.parseString(resp).getAsJsonObject();
        assertEquals("SESSION_RESUME_FAILED", o.get("code").getAsString(), resp);
        String error = o.get("error").getAsString();
        assertTrue(error.contains("读取不了存档") && error.contains("无法恢复"), error);
        assertTrue(t.isArchived(), "恢复失败不改任务状态");
    }

    @Test
    void restoreToDifferentInstanceUsesTargetDirModelAndUpdatesInstance() throws Exception {
        AdHocTask t = h.archivedTask(1, "sid-A");
        h.inst.setActiveAdHocTaskId(1L);   // 原实例当前归属本任务 → 迁移后应清理
        BotInstance target = h.addInstance(6L, "目标实例", "/target", "opus");
        when(h.claude.sessionFileExists("/target", "sid-A")).thenReturn(true);

        JsonObject resp = postJson(asAdmin(post("/api/ad-hoc-tasks/1/restore")), "{\"instanceId\":6}");

        assertEquals(false, resp.get("archived").getAsBoolean(), resp.toString());
        verify(h.claude).restoreSession(6L, "/target", "opus", "sid-A");
        assertFalse(t.isArchived());
        assertEquals(Long.valueOf(6L), t.getInstanceId());
        assertEquals("sid-A", t.getSessionId());
        assertEquals(Long.valueOf(1L), target.getActiveAdHocTaskId());
        assertNull(h.inst.getActiveAdHocTaskId(), "任务迁到目标实例后应清理原实例指向本任务的归属");
    }

    @Test
    void restoreToDifferentInstanceKeepsOldInstanceOwnerForOtherTask() throws Exception {
        h.archivedTask(1, "sid-A");
        h.inst.setActiveAdHocTaskId(2L);   // 原实例归属另一个任务 → 不得清空
        BotInstance target = h.addInstance(6L, "目标实例", "/target", "opus");
        when(h.claude.sessionFileExists("/target", "sid-A")).thenReturn(true);

        postJson(asAdmin(post("/api/ad-hoc-tasks/1/restore")), "{\"instanceId\":6}");

        assertEquals(Long.valueOf(2L), h.inst.getActiveAdHocTaskId(), "原实例归属其它任务时不得清空");
        assertEquals(Long.valueOf(1L), target.getActiveAdHocTaskId());
        verify(h.instanceRepo, never()).save(h.inst);
    }
}
