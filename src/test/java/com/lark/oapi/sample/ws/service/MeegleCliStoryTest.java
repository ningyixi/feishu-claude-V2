package com.lark.oapi.sample.ws.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 飞书项目 story 进度评论桥（12-02-story）纯函数单测：类型判定、URL 解析、
 * 评论块提取、comment 结果分类。夹具全部取自 2026-12-03 对 project.feishu.cn
 * story 7189149069 的实测输出形态，零网络。
 */
class MeegleCliStoryTest {

    private static final String USER_RAW_URL =
            "https://project.feishu.cn/dida/story/detail/7189149069?parentUrl=%2Fdida%2FmultiProjectView%2F27JEE4zvR&openScene=4&tabKey=detail";

    // ===== AC1 类型判定：story 详情 → meego_story，且不再误入 feishu_doc =====

    @Test
    void storyDetailUrlIsMeegoStory() {
        assertEquals("meego_story", DocParser.detectSourceType(USER_RAW_URL),
                "用户给的多参数原始链接必须正确归型");
        assertEquals("meego_story", DocParser.detectSourceType("https://project.feishu.cn/dida/story/detail/123"));
        assertEquals("meego_story", DocParser.detectSourceType("https://project.feishu.cn/other-space/story/detail/42/"));
    }

    @Test
    void nonStoryPathsStayNormal() {
        assertEquals("url", DocParser.detectSourceType("https://project.feishu.cn/dida/overview"));
        assertEquals("url", DocParser.detectSourceType("https://project.feishu.cn/dida/story/list"));
        assertEquals("url", DocParser.detectSourceType("https://project.feishu.cn/dida/story/detail/notanumber"));
        assertEquals("url", DocParser.detectSourceType("http://project.feishu.cn/dida/story/detail/42"));   // 仅 https
        assertEquals("url", DocParser.detectSourceType("https://project.feishu.cn.evil.com/dida/story/detail/42"));
        assertEquals("feishu_doc", DocParser.detectSourceType("https://x.feishu.cn/docx/abc"));           // 普通文档不受影响
    }

    @Test
    void meegoStoryIsParsable() {
        assertTrue(DocParser.PARSABLE_TYPES.contains("meego_story"));
    }

    // ===== URL → work_item_id + simple_name（禁止手截 query，必须 URI.path 分段） =====

    @Test
    void parseStoryRefFromRawUrl() {
        MeegleCli.StoryRef r = MeegleCli.parseStoryRef(USER_RAW_URL);
        assertNotNull(r);
        assertEquals("dida", r.simpleName());
        assertEquals("7189149069", r.workItemId());
    }

    @Test
    void parseStoryRefRejectsMalformed() {
        // query 里藏另一个 story 也必须无视——只信 URI path
        MeegleCli.StoryRef q = MeegleCli.parseStoryRef("https://project.feishu.cn/dida/story/detail/42?x=/evil/story/detail/99");
        assertNotNull(q);
        assertEquals("42", q.workItemId());
        assertNull(MeegleCli.parseStoryRef("https://project.feishu.cn//story/detail/42"));
        assertNull(MeegleCli.parseStoryRef("https://docs.mews.com/dida/story/detail/42"));
        assertNull(MeegleCli.parseStoryRef("not a url"));
    }

    // ===== AC2 评论块提取 =====

    @Test
    void extractsTrailingBlock() {
        String reply = "先改了验价逻辑。\n\n【需求进展评论】\n- 背景：一句话。\n- 证据：一句话。\n";
        MeegleCli.BlockExtract x = MeegleCli.extractStoryComment(reply);
        assertNotNull(x.block());
        assertTrue(x.block().contains("- 证据：一句话"));
        assertFalse(x.cleaned().contains("需求进展评论"), "剥离后正文不得残留块头");
        assertTrue(x.cleaned().contains("先改了验价逻辑"));
    }

    @Test
    void noLiteralDashMeansNoneAndNoSend() {
        String reply = "本轮只是答疑。\n【需求进展评论】\n无\n";
        MeegleCli.BlockExtract x = MeegleCli.extractStoryComment(reply);
        assertTrue(x.none(), "块内容只有「无」= 显式不动作，不发送");
        assertFalse(x.cleaned().contains("需求进展评论"));
        assertEquals("本轮只是答疑。", x.cleaned(), "「无」行必须随标记一起剥掉，不能在用户可见正文末尾挂孤行");
    }

    @Test
    void inlineNoneAfterMarkIsFullyStripped() {
        // 实例可能不按契约换行而写「【需求进展评论】：无」——同样剥干净且不发送
        MeegleCli.BlockExtract x = MeegleCli.extractStoryComment("答疑。\n【需求进展评论】：无\n");
        assertTrue(x.none());
        assertNull(x.block());
        assertEquals("答疑。", x.cleaned());
    }

    @Test
    void listFormNoneIsNotSent() {
        // 「- 无」也是显式不动作——绝不能把一行「无」刷进协作方可见的 story 评论区
        MeegleCli.BlockExtract x = MeegleCli.extractStoryComment("答疑。\n【需求进展评论】\n- 无\n");
        assertTrue(x.none());
        assertNull(x.block());
        assertEquals("答疑。", x.cleaned());
    }

    @Test
    void absentBlockIsNoneButCleanedUnchanged() {
        String reply = "普通回复没有任何块。";
        MeegleCli.BlockExtract x = MeegleCli.extractStoryComment(reply);
        assertNull(x.block());
        assertEquals(reply, x.cleaned());
        assertTrue(x.none());   // 没块=不发（注入头未遵循/纯问答，都归不发）
    }

    @Test
    void midTextBlockStillExtractsFirstOnly() {
        String reply = "前话\n【需求进展评论】\n- 第一条\n\n后话\n【需求进展评论】\n- 第二条\n";
        MeegleCli.BlockExtract x = MeegleCli.extractStoryComment(reply);
        assertTrue(x.block().contains("第一条"));
        assertFalse(x.block().contains("第二条"), "多块只取首个（防重复刷评论）");
        assertTrue(x.cleaned().contains("后话"));
    }

    // ===== AC3 comment/auth 结果分类 =====

    @Test
    void commentSuccessShape() {
        MeegleCli.Outcome o = MeegleCli.classifyResult("{\"action\":\"create\",\"success\":true}", 0);
        assertEquals("OK", o.kind());
    }

    @Test
    void authFailureIsLoginGate() {
        MeegleCli.Outcome o = MeegleCli.classifyResult(
                "{\"error\":{\"code\":\"NEED_LOGIN\",\"message\":\"user login required\"}}", 1);
        assertEquals("NEED_LOGIN", o.kind(), "登录类错误必须进卡点队列而非普通失败（R7）");
        assertTrue(o.brief().contains("meegle auth login"));
    }

    @Test
    void otherFailureIsFailed() {
        assertEquals("FAILED", MeegleCli.classifyResult(
                "{\"error\":{\"code\":\"SERVER_CALL_FAILED\",\"message\":\"project_key is empty\"}}", 1).kind());
        assertEquals("FAILED", MeegleCli.classifyResult("boom not json", 2).kind());
        assertEquals("FAILED", MeegleCli.classifyResult("", 1).kind());
    }

    @Test
    void explicitSuccessFalseIsFailed() {
        // success:false 且无 error 对象不得判 OK——外发不可逆，误报「📌 已发」比报失败更糟
        assertEquals("FAILED", MeegleCli.classifyResult("{\"action\":\"create\",\"success\":false}", 0).kind());
        assertEquals("OK", MeegleCli.classifyResult("{\"action\":\"create\",\"success\":true}", 0).kind());
    }

    @Test
    void fetchFeishuDocRejectsStoryLinkWithSpecificHint() {
        // story 专用提示必须先于泛化域名拒绝（isFeishuDocUrl 已排除 project 域，顺序错了该提示是死代码）；零网络
        IOException e = assertThrows(IOException.class,
                () -> DocParser.fetchFeishuDocToMarkdown("https://project.feishu.cn/dida/story/detail/42"));
        assertTrue(e.getMessage().contains("meego_story"), "实际: " + e.getMessage());
    }

    @Test
    void authStatusParsed() {
        assertTrue(MeegleCli.isAuthed("{\"authenticated\":true,\"expires_in_minutes\":87,\"host\":\"project.feishu.cn\"}"));
        assertFalse(MeegleCli.isAuthed("{\"authenticated\":false,\"host\":\"project.feishu.cn\"}"));
        assertFalse(MeegleCli.isAuthed("garbage"));
    }

    // ===== story 入库素材：work_item_attribute + fields[_all] 取标题与描述 =====

    @Test
    void storyMarkdownFromRealGetShape() {
        String json = """
                {"work_item_attribute":{"work_item_id":"7189149069","work_item_name":"[417-VeturisV2] 需要解析description信息",
                 "work_item_status":{"key":"ono5z51e6","name":"确认中"},
                 "work_item_type":{"key":"story","name":"产研需求"}},
                 "work_item_fields":[
                   {"field_key":"priority","field_value":"P1"},
                   {"field_key":"description","field_name":"需求描述","field_value":"问题描述：\\n供应商将餐食信息返回在description中\\n\\n需求：\\n需要解析description中的餐食信息"},
                   {"field_key":"owner","field_value":null}
                 ]}""";
        MeegleCli.StoryDoc d = MeegleCli.parseStoryWorkitem(json);
        assertEquals("[417-VeturisV2] 需要解析description信息", d.title());
        assertTrue(d.markdown().contains("需要解析description中的餐食信息"));
        assertTrue(d.markdown().contains("确认中"));
        assertEquals("OK", d.kind());
    }

    @Test
    void storyParseRejectsErrorShapes() {
        assertEquals("NEED_LOGIN", MeegleCli.parseStoryWorkitem(
                "{\"error\":{\"code\":\"NEED_LOGIN\",\"message\":\"login required\"}}").kind());
        assertEquals("FAILED", MeegleCli.parseStoryWorkitem("{\"error\":{\"message\":\"404\"}}").kind());
        assertEquals("FAILED", MeegleCli.parseStoryWorkitem("not json").kind());
    }

    @Test
    void storyMarkdownHandlesRealKeyNaming() {
        // 12-03 Java 现网实测：workitem get --fields _all 返回的字段项键名是 key/name/value
        // （曾按 field_key/field_value 解析导致描述恒空——本用例钉住真实形态防再犯）
        String json = """
                {"work_item_attribute":{"work_item_name":"[417-VeturisV2] 需要解析description信息",
                 "work_item_status":{"name":"确认中"}},
                 "work_item_fields":[
                   {"key":"auto_number","name":"自增数字","value":"14480"},
                   {"key":"description","name":"需求描述","value":"问题描述：\\n供应商将餐食信息返回在description中"},
                   {"key":"owner","name":"负责人","value":null}
                 ]}""";
        MeegleCli.StoryDoc d = MeegleCli.parseStoryWorkitem(json);
        assertEquals("OK", d.kind());
        assertTrue(d.markdown().contains("供应商将餐食信息返回在description中"), "key/value 形态的 description 必须取到");
    }
}
