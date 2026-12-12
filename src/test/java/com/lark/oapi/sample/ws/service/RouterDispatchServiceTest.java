package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RouterDispatchServiceTest {
    private final BotInstanceRepository instances = mock(BotInstanceRepository.class);
    private final ClaudeCodeService claude = mock(ClaudeCodeService.class);
    private final InstanceKnowledgePointers pointers = mock(InstanceKnowledgePointers.class);
    private final com.lark.oapi.sample.ws.repository.RouterQaLogRepository qaLogs = mock(com.lark.oapi.sample.ws.repository.RouterQaLogRepository.class);
    private final RouterDispatchService dispatch = new RouterDispatchService(instances, claude, pointers, qaLogs);

    @org.junit.jupiter.api.AfterEach
    void closeTransport() {
        dispatch.closeTransport();
    }

    @Test
    void localProbeAcceptsPausedTargetsWithoutModelOrLedgerAndRejectsInvalidIds() throws Exception {
        BotInstance paused = instance(7L, false);
        paused.setEnabled(false);
        when(instances.findById(7L)).thenReturn(Optional.of(paused));
        when(instances.findById(1L)).thenReturn(Optional.of(instance(1L, true)));
        var api = new com.lark.oapi.sample.ws.controller.RouterController(instances, null, null, dispatch, qaLogs);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String id : List.of("-1", "0", "1.1", "null", "\"7\"", "9223372036854775808")) {
            assertEquals(400, api.checkA2a(json.readTree("{\"targetId\":" + id + "}")).getStatusCode().value());
        }
        verifyNoInteractions(instances);
        assertEquals(true, api.checkA2a(json.readTree("{\"targetId\":7}")).getBody().get("ok"));
        assertFalse(paused.isEnabled());
        assertFalse(dispatch.checkA2a(1L));
        assertFalse(dispatch.checkA2a(99L));
        verifyNoInteractions(claude, pointers, qaLogs);
        verify(instances, never()).save(any());
    }

    @Test
    void revokedGrantFailsClosedBeforeClaudeAndRecordsOneFailedTurn() {
        BotInstance configured = instance(1L, true);
        configured.setRouterTargets("7: Buyer");
        when(instances.findById(1L)).thenReturn(Optional.of(configured)).thenReturn(Optional.of(instance(1L, true)));
        when(instances.findById(7L)).thenReturn(Optional.of(instance(7L, false)));
        assertEquals(RouterDispatchService.UNAVAILABLE, dispatch.answer(1L, "dm", "c", "s", "[Buyer] hello"));
        verifyNoInteractions(claude);
        verify(qaLogs).save(argThat(row -> !row.isAnswered()));
    }

    @Test
    void matchesExplicitAndNaturalRequestsAndKeepsUnaddressedQuestionsOnRouter() {
        Map<String, Set<Long>> targets = RouterDispatchService.withInstanceNames(
                RouterDispatchService.parseTargets("7: 采购助手, Buyer\n8: 客服助手\n9: 采购"), List.of());
        assertEquals(new RouterDispatchService.Route(7L, "查一下报价", null),
                RouterDispatchService.resolve(targets, "[ＢＵＹＥＲ] 查一下报价"));
        assertEquals(7L, RouterDispatchService.resolve(targets, "问一下采购助手上次的报价").targetId());
        assertEquals(7L, RouterDispatchService.resolve(targets, "/AI 采购助手：查报价").targetId());
        assertNull(RouterDispatchService.resolve(targets, "帮我比较报价，昨天采购助手也看过").targetId());
        assertNotNull(RouterDispatchService.resolve(targets, "问一下采购助手和客服助手").notice());
        assertNotNull(RouterDispatchService.resolve(targets, "[未知助手] 请查一下").notice());
        assertNotNull(RouterDispatchService.resolve(targets, "[Buyer]").notice());
    }

    @Test
    void derivesSupplierNamesFromOptedInInstancesAndAsksWhenShortNameIsShared() {
        BotInstance yoyo = instance(7L, false);
        yoyo.setName("Yoyo - 供应商开发");
        BotInstance other = instance(8L, false);
        other.setName("接入 - Ocean Travel");
        BotInstance unlisted = instance(9L, false);
        unlisted.setName("Private Partner");
        var config = RouterDispatchService.parseTargets("7\n8");
        var targets = RouterDispatchService.withInstanceNames(config, List.of(yoyo, other, unlisted));

        assertEquals(7L, RouterDispatchService.resolve(targets, "查一下 Yoyo 的进展").targetId());
        assertEquals(8L, RouterDispatchService.resolve(targets, "问一下 Ocean Travel 报价").targetId());
        assertNull(RouterDispatchService.resolve(targets, "问一下 Private Partner 进度").targetId());

        other.setName("Yoyo 直连");
        var shared = RouterDispatchService.withInstanceNames(config, List.of(yoyo, other));
        assertNotNull(RouterDispatchService.resolve(shared, "[Yoyo] 进度").notice());
        assertEquals(7L, RouterDispatchService.resolve(shared, "[Yoyo - 供应商开发] 进度").targetId());
    }

    @Test
    void validatesUniqueAliasesAndRejectsRouterOrMissingInstances() {
        assertThrows(IllegalArgumentException.class, () -> RouterDispatchService.parseTargets("7: 买手\n8: 买手"));
        assertThrows(IllegalArgumentException.class, () -> RouterDispatchService.parseTargets("7: ,"));
        BotInstance router = instance(1L, true);
        BotInstance target = instance(7L, false);
        when(instances.findAllById(any())).thenReturn(List.of(router, target));

        assertDoesNotThrow(() -> dispatch.validateTargets("7: 采购助手, Buyer"));
        assertThrows(IllegalArgumentException.class, () -> dispatch.validateTargets("1: Router"));
        assertThrows(IllegalArgumentException.class, () -> dispatch.validateTargets("99: 未知"));
    }

    @Test
    void usesSelectedInstanceAndIsolatesEachConversationAndSender() {
        BotInstance router = instance(1L, true);
        router.setRouterTargets("7: 采购助手");
        BotInstance target = instance(7L, false);
        target.setClaudeWorkingDir("/target-workspace");
        target.setClaudeModel("target-model");
        when(instances.findById(1L)).thenReturn(Optional.of(router));
        when(instances.findById(7L)).thenReturn(Optional.of(target));
        when(pointers.buildSupplierPointers(7L)).thenReturn(List.of("目标知识指针"));
        when(claude.chatInLane(anyString(), eq(7L), anyString(), eq("/target-workspace"),
                eq("target-model"), eq(TurnListener.NOOP))).thenReturn("报价已确认");

        assertEquals("报价已确认", dispatch.answer(1L, "dm", "oc_dm", "ou_alice", "[采购助手] 请查报价", List.of("/local/image.jpg")));
        assertEquals("报价已确认", dispatch.answer(1L, "group", "oc_group", "ou_alice", "问一下采购助手报价"));
        assertEquals("报价已确认", dispatch.answer(1L, "group", "oc_group", "ou_bob", "[采购助手] 报价"));

        verify(claude).chatInLane(eq("router:1:dm:oc_dm:ou_alice:7"), eq(7L),
                argThat(text -> text.contains("问题：请查报价") && text.contains("目标知识指针") && text.contains("/local/image.jpg")), eq("/target-workspace"),
                eq("target-model"), eq(TurnListener.NOOP));
        verify(claude).chatInLane(eq("router:1:group:oc_group:ou_alice:7"), eq(7L), anyString(),
                eq("/target-workspace"), eq("target-model"), eq(TurnListener.NOOP));
        verify(claude).chatInLane(eq("router:1:group:oc_group:ou_bob:7"), eq(7L), anyString(),
                eq("/target-workspace"), eq("target-model"), eq(TurnListener.NOOP));
    }

    @Test
    void disabledTargetAndUnknownExplicitAliasNeverHitAnyInstance() {
        BotInstance router = instance(1L, true);
        router.setRouterTargets("7: 采购助手");
        BotInstance target = instance(7L, false);
        target.setEnabled(false);
        when(instances.findById(1L)).thenReturn(Optional.of(router));
        when(instances.findById(7L)).thenReturn(Optional.of(target));

        assertTrue(dispatch.answer(1L, "dm", "oc_dm", "ou_alice", "[采购助手] 查报价").contains("不可用"));
        assertTrue(dispatch.answer(1L, "dm", "oc_dm", "ou_alice", "[另一个实例] 查报价").contains("没有找到"));
        verifyNoInteractions(claude);
    }

    private static BotInstance instance(long id, boolean router) {
        BotInstance instance = new BotInstance();
        instance.setId(id);
        instance.setRouterMode(router);
        return instance;
    }

    // ===== 12-10 问答账：answer 收口落账 =====

    @Test
    void answerRecordsQaLedgerWithSenderQuestionAnswerTarget() {
        BotInstance router = instance(99L, true);
        router.setName("Router");
        when(instances.findById(99L)).thenReturn(java.util.Optional.of(router));
        when(claude.chatInLane(anyString(), eq(99L), anyString(), anyString(), anyString(), any()))
                .thenReturn("你好，我是yixi。");

        String answer = dispatch.answer(99L, "dm", "oc_1", "ou_asker", "hello");
        assertEquals("你好，我是yixi。", answer);

        var captor = ArgumentCaptor.forClass(com.lark.oapi.sample.ws.model.entity.RouterQaLog.class);
        verify(qaLogs).save(captor.capture());
        var row = captor.getValue();
        assertEquals("dm", row.getChannel());
        assertEquals("ou_asker", row.getSender());
        assertEquals("hello", row.getQuestion());
        assertEquals("你好，我是yixi。", row.getAnswer());
        assertEquals("Router", row.getTargetName());
        assertTrue(row.isAnswered());
    }

    @Test
    void ledgerRecordsBlockedOutcomeAndNeverBreaksReply() {
        when(instances.findById(404L)).thenReturn(java.util.Optional.empty());
        assertEquals(RouterDispatchService.UNAVAILABLE, dispatch.answer(404L, "group", "oc_9", "ou_x", "在吗"));
        var captor = ArgumentCaptor.forClass(com.lark.oapi.sample.ws.model.entity.RouterQaLog.class);
        verify(qaLogs).save(captor.capture());
        assertFalse(captor.getValue().isAnswered());

        org.mockito.Mockito.reset(qaLogs);
        doThrow(new RuntimeException("db down")).when(qaLogs).save(any(com.lark.oapi.sample.ws.model.entity.RouterQaLog.class));
        BotInstance router = instance(98L, true);
        router.setName("R");
        when(instances.findById(98L)).thenReturn(java.util.Optional.of(router));
        when(claude.chatInLane(anyString(), eq(98L), anyString(), anyString(), anyString(), any())).thenReturn("照常答");
        assertEquals("照常答", dispatch.answer(98L, "dm", "c", "s", "q"), "落账异常绝不阻断代答");
    }

    // ===== 12-10 框架头剥离（孙炫荣案：模型漏出"飞书回复内容（可直接发出）：---"前缀） =====

    @Test
    void stripsLeakedReplyFrameButNeverTouchesBody() {
        assertEquals("正文开头。", RouterDispatchService.stripReplyPreamble("飞书回复内容（可直接发出）：\n\n---\n\n正文开头。"));
        assertEquals("正常回答无需剥离。", RouterDispatchService.stripReplyPreamble("正常回答无需剥离。"));
        String body = "反馈内容整理如下：\n\n---\n\n要点A";
        assertEquals(body, RouterDispatchService.stripReplyPreamble(body));
        String all = "飞书回复内容（可直接发出）：\n---";
        assertEquals(all, RouterDispatchService.stripReplyPreamble(all));
        assertEquals("答案体\n\n（ai自动回复）", RouterDispatchService.replyBody("回复内容：\n答案体"));
    }
}
