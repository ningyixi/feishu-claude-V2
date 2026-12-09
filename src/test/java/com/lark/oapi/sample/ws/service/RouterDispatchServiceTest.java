package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.junit.jupiter.api.Test;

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
    private final RouterDispatchService dispatch = new RouterDispatchService(instances, claude, pointers);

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

        assertEquals("报价已确认", dispatch.answer(1L, "dm", "oc_dm", "ou_alice", "[采购助手] 请查报价"));
        assertEquals("报价已确认", dispatch.answer(1L, "group", "oc_group", "ou_alice", "问一下采购助手报价"));
        assertEquals("报价已确认", dispatch.answer(1L, "group", "oc_group", "ou_bob", "[采购助手] 报价"));

        verify(claude).chatInLane(eq("router:1:dm:oc_dm:ou_alice:7"), eq(7L),
                argThat(text -> text.contains("问题：请查报价") && text.contains("目标知识指针")), eq("/target-workspace"),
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
}
