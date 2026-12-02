package com.lark.oapi.sample.ws.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 飞书需求文档来源单测（12-02-kb-lark-cli R1/R2）。
 * classifyLarkFetch 的样本形态取自 2026-12-02 对 didatravel.feishu.cn 真实链接的
 * lark-cli docs +fetch 实测输出（结构逐字，正文截断），零网络。
 */
class DocParserFeishuDocTest {

    // ===== R1 detectSourceType：feishu/lark 域名 → feishu_doc，伪装域名必须不中 =====

    @Test
    void feishuAndLarkUrlsBecomeFeishuDoc() {
        assertEquals("feishu_doc", DocParser.detectSourceType("https://didatravel.feishu.cn/docx/Facpd49Zwobb0Ex9wULcaFpSnrg"));
        assertEquals("feishu_doc", DocParser.detectSourceType("https://x.feishu.cn/wiki/B4CAwix84iJN0MkHiuGcuWFEnzc"));
        assertEquals("feishu_doc", DocParser.detectSourceType("https://feishu.cn/docx/abc"));
        assertEquals("feishu_doc", DocParser.detectSourceType("https://acme.larksuite.com/docx/xyz"));
        assertEquals("feishu_doc", DocParser.detectSourceType("https://dida.feishu.cn/docx/abc?from=group_message#h1"));
    }

    @Test
    void lookalikeHostsStayPlainUrl() {
        // 后缀伪装 / 前缀连写 / query 里塞链接 / userinfo 绕过 / 非 http —— 全都必须走普通 url
        assertEquals("url", DocParser.detectSourceType("https://feishu.cn.evil.com/docx/abc"));
        assertEquals("url", DocParser.detectSourceType("https://myfeishu.cn/docx/abc"));
        assertEquals("url", DocParser.detectSourceType("https://evil.com/?next=https://x.feishu.cn/docx/a"));
        assertEquals("url", DocParser.detectSourceType("https://x.feishu.cn@evil.com/docx/a"));
        assertEquals("url", DocParser.detectSourceType("http://insecure.feishu.cn/docx/a")); // 仅 https
        assertEquals("url", DocParser.detectSourceType("https://larksuite.com.evil.org/x"));
    }

    @Test
    void feishuDocIsParsableType() {
        assertTrue(DocParser.PARSABLE_TYPES.contains("feishu_doc"),
                "feishu_doc 必须进点解析白名单，否则条目永不出现「解析/重解析」按钮");
    }

    // ===== R2 classifyLarkFetch：三分支判定（OK / NEED_LOGIN / FAILED） =====

    @Test
    void okFetchExtractsContent() {
        String json = """
                {
                  "ok": true,
                  "identity": "user",
                  "data": {
                    "document": {
                      "content": "<title>YoyoOversea 三方文档</title>\\n\\n# 静态数据接口解析\\n\\n正文若干。",
                      "id": "doxcnXyz"
                    }
                  }
                }""";
        DocParser.LarkFetch r = DocParser.classifyLarkFetch(json);
        assertEquals("OK", r.kind());
        assertTrue(r.content().contains("静态数据接口解析"));
    }

    @Test
    void tokenMissingIsNeedLogin() {
        // 本会话实测的未登录返回形态（12-01 亲验）
        String json = """
                {
                  "ok": false,
                  "identity": "user",
                  "error": {
                    "type": "authentication",
                    "subtype": "token_missing",
                    "message": "need_user_authorization (user: ou_1dde4cf24d7864386c156c538d316097)",
                    "hint": "run `lark-cli auth login --scope \\"...\\" --no-wait --json` ..."
                  }
                }""";
        DocParser.LarkFetch r = DocParser.classifyLarkFetch(json);
        assertEquals("NEED_LOGIN", r.kind(), "鉴权失败必须与无权限/其它错误区分（R5）");
        assertTrue(r.errorBrief().contains("lark-cli auth login"), "卡点文案必须自带可复制的登录命令");
    }

    @Test
    void otherErrorsAreFailed() {
        DocParser.LarkFetch api = DocParser.classifyLarkFetch(
                "{\"ok\":false,\"error\":{\"type\":\"api\",\"message\":\"permission denied: node 403\"}}");
        assertEquals("FAILED", api.kind());
        assertTrue(api.errorBrief().contains("permission denied"));

        DocParser.LarkFetch garbage = DocParser.classifyLarkFetch("not a json at all\nnode warn ...");
        assertEquals("FAILED", garbage.kind());

        DocParser.LarkFetch emptyDoc = DocParser.classifyLarkFetch("{\"ok\":true,\"data\":{\"document\":{}}}");
        assertEquals("FAILED", emptyDoc.kind(), "ok=true 但无正文不得当成功");

        DocParser.LarkFetch blank = DocParser.classifyLarkFetch("   ");
        assertEquals("FAILED", blank.kind());
    }

    @Test
    void malformedJsonShapesStayFailedWithoutThrowing() {
        // ok 为 null/对象、顶层数组、顶层字符串——都必须是 FAILED 返回值，不许抛运行时异常
        // （getAsBoolean 对非 primitive 抛 UnsupportedOperationException，曾漏出 try 块）
        assertEquals("FAILED", DocParser.classifyLarkFetch("{\"ok\":null}").kind());
        assertEquals("FAILED", DocParser.classifyLarkFetch("{\"ok\":{},\"error\":{}}").kind());
        assertEquals("FAILED", DocParser.classifyLarkFetch("[1,2,3]").kind());
        assertEquals("FAILED", DocParser.classifyLarkFetch("\"just a string\"").kind());
    }

    // ===== AC3 fetchFeishuDocToMarkdown：入口拒绝（域名闸/字符白名单纯本地先行，零网络零进程） =====

    @Test
    void fetchRejectsNonFeishuAndCliInjectionChars() {
        // 非 URL / 空值 / 非飞书域名（即使强制 type=feishu_doc 也不喂给 lark-cli）
        assertThrows(IOException.class, () -> DocParser.fetchFeishuDocToMarkdown("D:\\docs\\会议纪要.docx"));
        assertThrows(IOException.class, () -> DocParser.fetchFeishuDocToMarkdown("   "));
        assertThrows(IOException.class, () -> DocParser.fetchFeishuDocToMarkdown("https://docs.example.com/api"));
        // cmd 元字符（&）、参数切分（空格经 URI 即非法）、%VAR% 环境变量展开面（%25 双重编码还原 %OS%）
        assertThrows(IOException.class, () -> DocParser.fetchFeishuDocToMarkdown("https://x.feishu.cn/a&b"));
        assertThrows(IOException.class, () -> DocParser.fetchFeishuDocToMarkdown("https://x.feishu.cn/docx/a b"));
        assertThrows(IOException.class, () -> DocParser.fetchFeishuDocToMarkdown("https://x.feishu.cn/%25OS%25"));
    }
}
