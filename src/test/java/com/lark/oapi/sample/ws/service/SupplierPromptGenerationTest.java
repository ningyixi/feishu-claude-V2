package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SupplierJobRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SupplierPromptGenerationTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path root;
    @Test void generatedPromptCannotDropOriginalContextAndIsArchived() throws Exception {
        var jobs = mock(SupplierJobRepository.class);
        var instances = mock(BotInstanceRepository.class);
        var agent = mock(ClaudeCodeService.class);
        var kb = mock(SupplierKbService.class);
        var job = new SupplierJob(); job.setId(1L); job.setInstanceId(2L);
        java.nio.file.Files.createDirectories(root.resolve(".trellis"));
        java.nio.file.Files.writeString(root.resolve(".trellis/workflow.md"), "workflow");
        job.setLibraryPath(root.toString());
        var instance = new BotInstance(); instance.setId(2L);
        when(jobs.findById(1L)).thenReturn(Optional.of(job));
        when(instances.findById(2L)).thenReturn(Optional.of(instance));
        var service = spy(new SupplierJobService(jobs, null, null, instances, agent, kb, null, null));
        doReturn("mandatory original supplier context").when(service).codegenPrompt(1L);
        // 11-05：生成任务并入实例主会话（chat），openId=supplierLane 前缀；不再走一次性 prompt lane
        when(agent.chat(eq(2L), startsWith("supplier-job-"), contains("mandatory original supplier context"),
                anyString(), nullable(String.class), any(TurnListener.class))).thenReturn("generated development instructions");
        String prompt = service.generateCodegenPrompt(1L);
        assertTrue(prompt.contains("generated development instructions"));
        assertTrue(prompt.contains("mandatory original supplier context"));
        assertEquals(SupplierReferenceContext.digest("mandatory original supplier context"), job.getGeneratedPromptDigest());
        verify(kb).archiveArtifact(job, "generated-prompt", "公司 Skill 生成的对接提示词", prompt);
        verify(agent, never()).chatInLane(anyString(), anyLong(), anyString(), anyString(), nullable(String.class), any(TurnListener.class));
        verify(agent, never()).destroyLane(anyString());   // 主会话共享，旧 prompt lane 清理已移除
    }

    /** 12-24：生成结果整体包在 ```text 围栏里时，模板复制的「   【卡点】/待拍板项…」说明行不是真卡点 */
    @Test void fencedStandblockExampleLineDoesNotFailGeneration() throws Exception {
        String fenced = "按以下提示词开发：\n```text\n"
                + "   【卡点】/待拍板项的措辞要用户能直接读懂：先写结论再写原因。\n"
                + "其它说明\n```\n";
        var setup = stubForGenerate(fenced);
        String prompt = setup.service().generateCodegenPrompt(1L);
        assertTrue(prompt.contains("【卡点】/待拍板项"));
        assertEquals(SupplierReferenceContext.digest("mandatory original supplier context"), setup.job().getGeneratedPromptDigest());
        verify(setup.kb()).archiveArtifact(setup.job(), "generated-prompt", "公司 Skill 生成的对接提示词", prompt);
        verify(setup.jobs()).save(setup.job());
    }

    /** 12-24：围栏关闭后真出现【卡点】提问行仍判卡点失败，不归档、不写 digest */
    @Test void standblockAfterClosedFenceStillFails() throws Exception {
        String withRealStandblock = "```text\n   【卡点】示例说明\n```\n【卡点】请提供供应商测试账号与下单接口凭证";
        var setup = stubForGenerate(withRealStandblock);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> setup.service().generateCodegenPrompt(1L));
        assertTrue(ex.getMessage().startsWith("提示词 Skill 执行未完成："));
        verify(setup.kb(), never()).archiveArtifact(any(), anyString(), anyString(), anyString());
        verify(setup.jobs(), never()).save(any());
        assertEquals("", setup.job().getGeneratedPromptDigest());
    }

    /** 12-24：纯文本（无围栏）里的【卡点】提问行仍判卡点失败 */
    @Test void plainStandblockStillFails() throws Exception {
        var setup = stubForGenerate("请先确认环境：\n   【卡点】测试环境地址是哪个？");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> setup.service().generateCodegenPrompt(1L));
        assertTrue(ex.getMessage().startsWith("提示词 Skill 执行未完成："));
        verify(setup.kb(), never()).archiveArtifact(any(), anyString(), anyString(), anyString());
        assertEquals("", setup.job().getGeneratedPromptDigest());
    }

    /** 12-24：❌ 开头仍判失败 */
    @Test void failureMarkerStillFails() throws Exception {
        var setup = stubForGenerate("❌ 实例执行失败");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> setup.service().generateCodegenPrompt(1L));
        assertTrue(ex.getMessage().startsWith("提示词 Skill 执行未完成："));
        verify(setup.kb(), never()).archiveArtifact(any(), anyString(), anyString(), anyString());
    }

    /** 12-24：围栏感知判定纯函数——含更长围栏、波浪号围栏、未闭合围栏（到文末都算围栏内） */
    @Test void standblockDetectionIsFenceAware() {
        assertFalse(SupplierJobService.hasStandblockOutsideFences("普通提示词，无卡点"));
        assertFalse(SupplierJobService.hasStandblockOutsideFences("```text\n   【卡点】/待拍板项示例\n```"));
        assertFalse(SupplierJobService.hasStandblockOutsideFences("````text\n```\n   【卡点】内层示例\n````\n"));
        assertFalse(SupplierJobService.hasStandblockOutsideFences("~~~text\n【卡点】示例\n~~~"));
        assertTrue(SupplierJobService.hasStandblockOutsideFences("【卡点】请提供凭证"));
        assertTrue(SupplierJobService.hasStandblockOutsideFences("   【卡点】请提供凭证"));
        assertTrue(SupplierJobService.hasStandblockOutsideFences("```text\n示例\n```\n【卡点】请提供凭证"));
        assertFalse(SupplierJobService.hasStandblockOutsideFences("````text\n   【卡点】示例\n```\n【卡点】短围栏不闭合，仍在四反引号围栏内"));
        assertTrue(SupplierJobService.hasStandblockOutsideFences("````text\n   【卡点】示例\n````\n【卡点】围栏关闭后的真卡点"));
    }

    /** 12-24：CommonMark 围栏边界——行内反引号/4 列缩进不吞真卡点，围栏内缩进示例不误关外层围栏 */
    @Test void standblockDetectionHandlesFenceEdgeCases() {
        assertFalse(SupplierJobService.hasStandblockOutsideFences(null));
        assertFalse(SupplierJobService.hasStandblockOutsideFences(""));
        assertFalse(SupplierJobService.hasStandblockOutsideFences("```text\n   【卡点】示例"));   // 未闭合围栏到文末都算围栏内
        // 行内代码 ```code```（反引号 info 串）不是围栏开始，后面的真卡点仍要拦截
        assertTrue(SupplierJobService.hasStandblockOutsideFences("```code``` 是行内代码示例\n【卡点】请提供凭证"));
        // 0–3 列缩进的围栏照常识别
        assertFalse(SupplierJobService.hasStandblockOutsideFences("  ```text\n【卡点】示例\n  ```"));
        // 4 列缩进是代码块而非围栏：不能把后面的真卡点吞掉
        assertTrue(SupplierJobService.hasStandblockOutsideFences("    ```text\n【卡点】请提供凭证"));
        // 围栏内 4 列缩进的 ``` 示例不关闭外层围栏（避免外层模板示例行被误判）
        assertFalse(SupplierJobService.hasStandblockOutsideFences("```text\n    ```\n   【卡点】/待拍板项示例\n```"));
        // 外层围栏真正关闭后出现的真卡点仍拒绝
        assertTrue(SupplierJobService.hasStandblockOutsideFences("```text\n    ```\n   【卡点】说明\n```\n【卡点】请提供凭证"));
        // CRLF 行尾同样按行处理
        assertTrue(SupplierJobService.hasStandblockOutsideFences("```text\r\n   【卡点】示例\r\n```\r\n【卡点】请提供凭证"));
    }

    /** 12-24 AC6：首次输出超预算时同一会话自动压缩一次；压缩结果有效则采用并满足 20000 字符上限 */
    @Test void oversizedGenerationTriggersSingleCompressionRoundAndUsesCompressed() throws Exception {
        var setup = stubForGenerateReplies("A".repeat(30_000), "压缩后的最终提示词：保留关键约束与交付要求。");
        String prompt = setup.service().generateCodegenPrompt(1L);
        assertTrue(prompt.length() <= SupplierJobService.CODEGEN_PROMPT_MAX_CHARS, "最终提示词必须 ≤ 20000 字符");
        assertTrue(prompt.contains("压缩后的最终提示词"));
        assertFalse(prompt.contains("A".repeat(100)), "应采用压缩后的正文而非超限原文");
        String suffix = prompt.substring(prompt.indexOf("\n\n## 工作台强制附带的原始上下文与任务\n"));
        int budget = SupplierJobService.CODEGEN_PROMPT_MAX_CHARS - suffix.length();
        assertTrue(budget > 0 && budget < SupplierJobService.CODEGEN_PROMPT_MAX_CHARS);
        assertEquals(SupplierReferenceContext.digest("mandatory original supplier context"), setup.job().getGeneratedPromptDigest());
        verify(setup.kb()).archiveArtifact(setup.job(), "generated-prompt", "公司 Skill 生成的对接提示词", prompt);
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(setup.agent(), times(2)).chat(eq(2L), startsWith("supplier-job-"), prompts.capture(), anyString(), nullable(String.class), any(TurnListener.class));
        String initialMeta = prompts.getAllValues().get(0);
        assertTrue(initialMeta.contains("20000"), "初始元指令必须声明 20000 字符硬上限");
        assertTrue(initialMeta.contains("不得超过 " + budget + " 个字符"), "初始元指令必须给出剩余字符预算 budget=" + budget);
        String compressMeta = prompts.getAllValues().get(1);
        assertTrue(compressMeta.contains("20000"), "压缩指令必须声明 20000 字符硬上限");
        assertTrue(compressMeta.contains("超过正文预算 " + budget + " 个字符"), "压缩指令必须给出 budget=" + budget);
        assertTrue(compressMeta.contains("30000"), "压缩指令应说明超限原文字符数");
    }

    /** 12-24 AC6：压缩后仍超预算时硬截断并带截断标记，finalPrompt 恰好 ≤ 20000 且尾部强制上下文完整 */
    @Test void oversizedAfterCompressionIsHardTruncatedWithMarker() throws Exception {
        var setup = stubForGenerateReplies("A".repeat(30_000), "B".repeat(25_000));
        String prompt = setup.service().generateCodegenPrompt(1L);
        assertTrue(prompt.length() <= SupplierJobService.CODEGEN_PROMPT_MAX_CHARS, "硬截断后仍必须 ≤ 20000 字符");
        assertEquals(SupplierJobService.CODEGEN_PROMPT_MAX_CHARS, prompt.length(), "超限兜底应正好用满正文预算");
        assertTrue(prompt.startsWith("B"), "应基于压缩后的正文再截断");
        assertTrue(prompt.contains(SupplierJobService.CODEGEN_TRUNCATION_MARKER), "必须带明确截断标记");
        assertTrue(prompt.contains("\n\n## 工作台强制附带的原始上下文与任务\nmandatory original supplier context"), "强制附加上下文不得被截断");
        assertEquals(SupplierReferenceContext.digest("mandatory original supplier context"), setup.job().getGeneratedPromptDigest());
        verify(setup.kb()).archiveArtifact(setup.job(), "generated-prompt", "公司 Skill 生成的对接提示词", prompt);
        verify(setup.agent(), times(2)).chat(eq(2L), startsWith("supplier-job-"), anyString(), anyString(), nullable(String.class), any(TurnListener.class));
    }

    /** 12-24 AC6：强制附带的原始上下文本身就 ≥ 20000 字符时明确拒绝，不静默截断必需上下文 */
    @Test void mandatoryContextAloneExceedingMaxIsRejectedClearly() throws Exception {
        var setup = stubForGenerateWithOriginal("X".repeat(SupplierJobService.CODEGEN_PROMPT_MAX_CHARS));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> setup.service().generateCodegenPrompt(1L));
        assertTrue(ex.getMessage().contains("20000"), "错误信息应说明 20000 字符上限");
        assertTrue(ex.getMessage().contains("原始上下文"), "错误信息应点名强制附带的原始上下文");
        verify(setup.agent(), never()).chat(anyLong(), anyString(), anyString(), anyString(), nullable(String.class), any(TurnListener.class));
        verify(setup.kb(), never()).archiveArtifact(any(), anyString(), anyString(), anyString());
        verify(setup.jobs(), never()).save(any());
        assertEquals("", setup.job().getGeneratedPromptDigest());
    }

    /** 12-24 AC6：截断纯函数遵守预算、包含标记且不拆 UTF-16 代理对 */
    @Test void truncationHonorsBudgetAndSurrogatePairs() {
        String marker = SupplierJobService.CODEGEN_TRUNCATION_MARKER;
        assertEquals("short", SupplierJobService.truncateCodegenResult("short", 100));
        String cut = SupplierJobService.truncateCodegenResult("A".repeat(100), 40);
        assertEquals(40, cut.length());
        assertTrue(cut.endsWith(marker));
        // 预算 23 → keep=3，但第 3 个 UTF-16 单元是 emoji 的高代理，必须只保留 "ab"
        String emojiCut = SupplierJobService.truncateCodegenResult("ab😀cd" + "X".repeat(50), marker.length() + 3);
        assertEquals("ab" + marker, emojiCut);
        assertTrue(emojiCut.length() <= marker.length() + 3);
        assertFalse(Character.isHighSurrogate(emojiCut.charAt(emojiCut.length() - marker.length() - 1)));
        assertTrue(SupplierJobService.truncateCodegenResult("A".repeat(100), 10).length() <= 10);
    }

    private record GenerateSetup(SupplierJobService service, SupplierJob job, SupplierJobRepository jobs, SupplierKbService kb, ClaudeCodeService agent) {}

    private GenerateSetup stubForGenerate(String agentReply) throws Exception {
        return stubForGenerateReplies(agentReply);
    }

    private GenerateSetup stubForGenerateReplies(String... agentReplies) throws Exception {
        return stubForGenerateWithOriginal("mandatory original supplier context", agentReplies);
    }

    private GenerateSetup stubForGenerateWithOriginal(String original, String... agentReplies) throws Exception {
        var jobs = mock(SupplierJobRepository.class);
        var instances = mock(BotInstanceRepository.class);
        var agent = mock(ClaudeCodeService.class);
        var kb = mock(SupplierKbService.class);
        var job = new SupplierJob(); job.setId(1L); job.setInstanceId(2L);
        java.nio.file.Files.createDirectories(root.resolve(".trellis"));
        java.nio.file.Files.writeString(root.resolve(".trellis/workflow.md"), "workflow");
        job.setLibraryPath(root.toString());
        var instance = new BotInstance(); instance.setId(2L);
        when(jobs.findById(1L)).thenReturn(Optional.of(job));
        when(instances.findById(2L)).thenReturn(Optional.of(instance));
        var service = spy(new SupplierJobService(jobs, null, null, instances, agent, kb, null, null));
        doReturn(original).when(service).codegenPrompt(1L);
        if (agentReplies.length > 0) {
            var stub = when(agent.chat(eq(2L), startsWith("supplier-job-"), anyString(), anyString(), nullable(String.class), any(TurnListener.class)));
            stub.thenReturn(agentReplies[0], java.util.Arrays.copyOfRange(agentReplies, 1, agentReplies.length));
        }
        return new GenerateSetup(service, job, jobs, kb, agent);
    }
}
