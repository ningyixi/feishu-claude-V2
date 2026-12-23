package com.lark.oapi.sample.ws.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * verify 固定 SOP 提示词纯函数测试（AC3）：GEN/TEST 关键内容、需求拼接、标题派生。
 */
class VerifyPromptBuilderTest {

    @Test
    void genPromptContainsAntcliReadonlyProdJsonAndLoginHint() {
        String prompt = VerifyPromptBuilder.build("GEN", "查订单", "查询订单 A123 的状态");
        assertTrue(prompt.startsWith("【verify · 生成池子任务】查订单\n"), prompt);
        assertTrue(prompt.contains("D:/dida/AiAssets/projects/ant-cli/bin/antcli.exe"));
        assertTrue(prompt.contains("只读查询生产接口"));
        assertTrue(prompt.contains("prod"));
        assertTrue(prompt.contains("--json"));
        assertTrue(prompt.contains("未登录/授权过期"));
        assertTrue(prompt.contains("立即中断"));
        assertTrue(prompt.contains("== 用户需求 =="));
        assertTrue(prompt.endsWith("查询订单 A123 的状态"));
    }

    @Test
    void testPromptContainsFourStepSopAndRequirement() {
        String prompt = VerifyPromptBuilder.build("TEST", "下单链路", "验证 SupplierV2 下单接口");
        assertTrue(prompt.startsWith("【verify · 测试池子任务】下单链路\n"), prompt);
        assertTrue(prompt.contains("①在本地启动 SupplierV2 服务"));
        assertTrue(prompt.contains("②构造请求参数"));
        assertTrue(prompt.contains("③调用本地启动的服务"));
        assertTrue(prompt.contains("④汇报启动的服务/地址、请求参数、响应结果和结论"));
        assertTrue(prompt.contains("清理你启动的本地服务进程"));
        assertTrue(prompt.endsWith("验证 SupplierV2 下单接口"));
    }

    @Test
    void titleBlankDerivesFromFirstLine() {
        String prompt = VerifyPromptBuilder.build("GEN", "   ", "\n\n  第一行需求  \n第二行");
        assertTrue(prompt.startsWith("【verify · 生成池子任务】第一行需求\n"));
    }

    @Test
    void titleDerivationTruncatesTo40Chars() {
        String longLine = "一二三四五六七八九十".repeat(5); // 50 chars
        String title = VerifyPromptBuilder.deriveTitle("\n" + longLine + "\n第二行");
        assertEquals(40, title.length());
        assertEquals(longLine.substring(0, 40), title);
        assertEquals("未命名任务", VerifyPromptBuilder.deriveTitle("   "));
    }

    @Test
    void invalidKindOrEmptyRequirementRejected() {
        assertThrows(IllegalArgumentException.class, () -> VerifyPromptBuilder.build("XXX", "t", "req"));
        assertThrows(IllegalArgumentException.class, () -> VerifyPromptBuilder.build("GEN", "t", "  "));
        assertThrows(IllegalArgumentException.class, () -> VerifyPromptBuilder.build(null, "t", "req"));
    }
}