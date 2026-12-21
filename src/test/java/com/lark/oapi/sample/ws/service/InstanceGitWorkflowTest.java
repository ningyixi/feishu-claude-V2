package com.lark.oapi.sample.ws.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 12-21 飞书实例对话注入 Git worktree 工作流指令 — 纯函数单测（无 Spring、无网络、不起进程）。
 * 覆盖：仓库识别（eBooking→master / SupplierV2→Dev / 其它→不自动合并）、
 * 路径大小写与斜杠方向、子目录、相似目录名（myebooking）不误命中、
 * 与知识库指针串接时原文/指针完整保留、空值容错。
 */
class InstanceGitWorkflowTest {

    @Test
    void eBookingGetsWorktreeAndLocalMasterMerge() {
        String out = InstanceKnowledgePointers.composeGitWorkflow("D:\\dida\\eBooking", "帮我加个接口");
        assertTrue(out.startsWith("帮我加个接口"));
        assertTrue(out.contains(InstanceKnowledgePointers.SYSTEM_INJECT_MARKER));
        assertTrue(out.contains("worktree"));
        assertTrue(out.contains("eBooking"));
        assertTrue(out.contains("`master`"));
        assertTrue(out.contains("git worktree add"));
        assertTrue(out.contains("git checkout master && git merge --no-edit <新分支名>"));
        assertTrue(out.contains("git worktree remove"));
        assertFalse(out.contains("SupplierV2"));
    }

    @Test
    void supplierV2GetsWorktreeAndLocalDevMerge() {
        String out = InstanceKnowledgePointers.composeGitWorkflow("D:/dida/SupplierV2/", "改个 bug");
        assertTrue(out.startsWith("改个 bug"));
        assertTrue(out.contains("SupplierV2"));
        assertTrue(out.contains("`Dev`"));
        assertTrue(out.contains("git checkout Dev && git merge --no-edit <新分支名>"));
        assertFalse(out.contains("`master`"));
        assertFalse(out.contains("eBooking"));
    }

    @Test
    void matchingIsCaseInsensitiveSlashAgnosticAndWorksForSubdirectories() {
        assertEquals("Dev", InstanceKnowledgePointers.gitMergeTarget("d:\\DIDA\\supplierv2\\src\\Engine"));
        assertEquals("master", InstanceKnowledgePointers.gitMergeTarget("D:/dida/eBooking/src/EBooking.ThirdParty/"));
        assertEquals("master", InstanceKnowledgePointers.gitMergeTarget("D:\\dida\\eBooking\\"));
    }

    @Test
    void similarDirectoryNameDoesNotMatch() {
        assertNull(InstanceKnowledgePointers.gitMergeTarget("D:/dida/myebooking"));
        assertNull(InstanceKnowledgePointers.gitMergeTarget("D:/dida/SupplierV2-old"));
        String out = InstanceKnowledgePointers.composeGitWorkflow("D:\\dida\\myebooking", "q");
        assertFalse(out.contains("`master`"));
        assertFalse(out.contains("`Dev`"));
    }

    @Test
    void otherRepoGetsWorktreeRuleWithoutAutoMergeTarget() {
        String out = InstanceKnowledgePointers.composeGitWorkflow("Z:\\YIXI\\work\\antCli", "整理一下代码");
        assertTrue(out.startsWith("整理一下代码"));
        assertTrue(out.contains("worktree"));
        assertTrue(out.contains("新分支"));
        assertTrue(out.contains("git commit"));
        assertTrue(out.contains("没有配置自动合并目标"));
        assertFalse(out.contains("`master`"));
        assertFalse(out.contains("`Dev`"));
        assertFalse(out.contains("eBooking"));
        assertFalse(out.contains("SupplierV2"));
    }

    @Test
    void composesAfterKnowledgePointersWithoutLosingEither() {
        String withPointers = InstanceKnowledgePointers.composePointers(List.of("📚 知识库《CMOpenAPI》kbCode=adhoc-13"), "帮我看看");
        String out = InstanceKnowledgePointers.composeGitWorkflow("D:\\dida\\eBooking", withPointers);
        assertTrue(out.startsWith("帮我看看"));
        assertTrue(out.contains("知识库《CMOpenAPI》"));
        assertTrue(out.contains("【Git 工作流"));
        assertEquals(2, out.split(InstanceKnowledgePointers.SYSTEM_INJECT_MARKER, -1).length - 1);
    }

    @Test
    void nullAndBlankInputsAreSafe() {
        assertNull(InstanceKnowledgePointers.gitMergeTarget(null));
        assertNull(InstanceKnowledgePointers.gitMergeTarget(""));
        assertNull(InstanceKnowledgePointers.gitMergeTarget("   "));
        String outNullDir = assertDoesNotThrow(() -> InstanceKnowledgePointers.composeGitWorkflow(null, "hello"));
        assertTrue(outNullDir.startsWith("hello"));
        assertTrue(outNullDir.contains("worktree"));
        String outNullText = assertDoesNotThrow(() -> InstanceKnowledgePointers.composeGitWorkflow("D:/dida/eBooking", null));
        assertNotNull(outNullText);
        assertTrue(outNullText.contains("【Git 工作流"));
    }
}