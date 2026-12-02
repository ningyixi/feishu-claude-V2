package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.config.RequestIdentity;
import com.lark.oapi.sample.ws.controller.AdHocController;
import com.lark.oapi.sample.ws.model.entity.AdHocTask;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import com.lark.oapi.sample.ws.model.entity.SupplierKbEntry;
import com.lark.oapi.sample.ws.model.entity.SupplierWikiRevision;
import com.lark.oapi.sample.ws.repository.AdHocChatRepository;
import com.lark.oapi.sample.ws.repository.AdHocTaskRepository;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SupplierWikiRevisionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 临时需求·手动阶段推进的<b>控制器出口</b>回归（11-24-adhoc-manual-stages AC1/AC2/AC3/AC4/AC10/AC11）。
 * <p>
 * 本项目已经三次栽在"只测 service 层"（下拉没出来、×没渲染、按钮不可见），所以这里走
 * MockMvc → {@link AdHocController} 真实方法 → 真实 {@link AdHocService}（只 mock 仓储与 KB/Wiki 底座）
 * → 真实请求体绑定 → 真实响应字符串：
 * <pre>
 * AC1  POST /api/ad-hoc-tasks {name, instanceId}（不带 docSources）→ 200，status=DRAFT，零登记/零解析/零编译
 * AC2  POST append-sources 3 个 URL → 条目全 STAGED，reparse/setSiteMode/build 调用次数均为 0
 * AC3  POST parse-materials {entryIds,site} → BFS 选择发生在执行时，只动被选条目
 * AC4  有未解析材料 POST build-wiki → 400 点名（code=NOT_PARSED）；全部 DONE 后 → 真的 build 一次
 * AC10 4 类失败（HTTP 404 / 超时 / SPA 空壳 / 200 页超限）原始错误文本逐字透出；
 *      单条重试只碰这一条（其他条目 reparse/crawl 与 build 调用次数断言为 0）；重试仍失败 → 原因更新而非清空
 * AC11 站点部分失败（42/40/2 三个数）透出；存在 FAILED 时编译默认被拦（code=HAS_FAILED）并点名；
 *      显式 skipFailed=true 才编译，且 wikiMissing 永久记录"本版缺 N 项"并挂到新版本行
 * </pre>
 * 无 Spring 上下文、无网络、无真实睡眠（同步 starter + 快进 sleeper，脚手架同 AdHocServiceTest）。
 */
class AdHocManualStageControllerTest {

    // ===== 真实管线写进条目 error 的原始文本（逐字，不许压缩） =====
    /** DocParser.httpGet 非 200 响应 */
    private static final String ERR_404 = "HTTP 404: https://docs.acme.com/gone";
    /** java.net.http 读超时（HttpTimeoutException 原始 message；parseNow 原样落条目 error） */
    private static final String ERR_TIMEOUT = "request timed out";
    /** DocParser.fetchUrlToMarkdown 空正文守卫（SPA 壳站） */
    private static final String ERR_SPA = "页面正文提取为空（疑似 JS 动态渲染站点，需浏览器渲染——不在当前支持范围；"
            + "建议改用导出 PDF 入库，或把文档内容粘贴为「笔记」条目）";
    /** SiteCrawler 容量熔断（发现第 201 页） */
    private static final String ERR_CAPACITY = "发现第 201 个页面，超出同站点 200 页上限——本次导入不完整，请缩小范围或分批导入";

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

        final List<SupplierKbEntry> kbEntries = new ArrayList<>();
        /** reparse 的行为（默认置 DONE；AC10 重试仍失败场景换成自定义 consumer） */
        Consumer<SupplierKbEntry> onReparse = e -> { e.setStatus("DONE"); e.setError(""); };
        SupplierWikiRevision wikiRow;
        long nextRevisionId = 78L;
        final AtomicInteger builds = new AtomicInteger();
        AdHocTask task;

        Harness() {
            service = new AdHocService(taskRepo, chatRepo, instanceRepo, kb, wiki, wikiRevisions, claude, feishu);
            service.pollIntervalMs = 2;
            service.stepTimeoutMs = 10_000;
            service.sleeper = ms -> { };
            service.starter = (name, r) -> r.run();   // 同步执行编译流水线

            when(taskRepo.save(any(AdHocTask.class))).thenAnswer(inv -> {
                AdHocTask t = inv.getArgument(0);
                if (t.getId() == null) t.setId(1L);
                task = t;
                return t;
            });
            when(taskRepo.findById(1L)).thenAnswer(inv -> Optional.ofNullable(task));
            when(taskRepo.findAll()).thenAnswer(inv -> task == null ? List.of() : List.of(task));
            when(taskRepo.findAllByOrderByIdDesc()).thenAnswer(inv -> task == null ? List.of() : List.of(task));

            BotInstance inst = new BotInstance();
            inst.setId(5L);
            inst.setEnabled(true);
            inst.setName("测试实例");
            inst.setClaudeWorkingDir("/work");
            inst.setClaudeModel("sonnet");
            when(instanceRepo.findById(5L)).thenReturn(Optional.of(inst));

            when(kb.list(anyString())).thenAnswer(inv -> List.copyOf(kbEntries));
            when(kb.exists(anyString(), anyString(), anyString())).thenAnswer(inv -> kbEntries.stream()
                    .anyMatch(e -> e.getType().equals(inv.getArgument(1, String.class))
                            && e.getSource().equals(inv.getArgument(2, String.class))));
            when(kb.stage(anyString(), anyString(), anyString(), nullable(String.class))).thenAnswer(inv -> {
                SupplierKbEntry e = new SupplierKbEntry();
                e.setId((long) (kbEntries.size() + 1));
                e.setKbCode(inv.getArgument(0));
                e.setType(inv.getArgument(1));
                e.setSource(inv.getArgument(2));
                e.setTitle("条目-" + inv.getArgument(2));
                e.setStatus("STAGED");
                e.setMetaJson("{}");
                e.setCreatedAt(LocalDateTime.now());
                kbEntries.add(e);
                return e;
            });
            doAnswer(inv -> {
                SupplierKbEntry e = entry(inv.getArgument(0, Long.class));
                if (e != null) onReparse.accept(e);
                return null;
            }).when(kb).reparse(anyLong());
            doAnswer(inv -> {
                SupplierKbEntry e = entry(inv.getArgument(0, Long.class));
                if (e != null) {
                    JsonObject m = JsonParser.parseString(
                            e.getMetaJson() == null || e.getMetaJson().isBlank() ? "{}" : e.getMetaJson()).getAsJsonObject();
                    if (inv.getArgument(1, Boolean.class)) m.addProperty("site", true); else m.remove("site");
                    e.setMetaJson(m.toString());
                }
                return null;
            }).when(kb).setSiteMode(anyLong(), anyBoolean());
            doAnswer(inv -> {
                SupplierKbEntry e = entry(inv.getArgument(0, Long.class));
                if (e != null) e.setContextStage(inv.getArgument(1, String.class));
                return null;
            }).when(kb).setContextStage(anyLong(), anyString());

            when(wikiRevisions.findFirstByKbCodeOrderByIdDesc(anyString()))
                    .thenAnswer(inv -> Optional.ofNullable(wikiRow));
            when(wikiRevisions.findFirstByKbCodeAndStatusOrderByIdDesc(anyString(), eq("READY")))
                    .thenAnswer(inv -> "READY".equals(wikiRow == null ? null : wikiRow.getStatus())
                            ? Optional.of(wikiRow) : Optional.empty());
            when(wiki.build(any(SupplierJob.class))).thenAnswer(inv -> {
                builds.incrementAndGet();
                wikiRow = new SupplierWikiRevision();
                inject(wikiRow, "id", nextRevisionId++);
                inject(wikiRow, "createdAt", LocalDateTime.now().plusSeconds(1));
                wikiRow.setKbCode("adhoc-1");
                wikiRow.setStatus("READY");
                wikiRow.setSourceCount(kbEntries.size());
                wikiRow.setDirectory("D:/kb/.wiki/xyz/revisions/77");
                wikiRow.setManifestJson("{\"pages\":[{\"id\":\"api-overview\",\"title\":\"接口总览\",\"summary\":\"历史接口清单\"}]}");
                return wikiRow;
            });
            when(feishu.notifyUserChecked(nullable(Long.class), nullable(String.class), nullable(String.class)))
                    .thenAnswer(inv -> FeishuBotService.NotifyResult.OK);
        }

        SupplierKbEntry entry(Long id) {
            return kbEntries.stream().filter(x -> x.getId().equals(id)).findFirst().orElse(null);
        }
    }

    private static void inject(Object target, String field, Object value) {
        try {
            java.lang.reflect.Field f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法注入 " + field + ": " + e, e);
        }
    }

    @BeforeEach
    void setUp() {
        h = new Harness();
        mvc = MockMvcBuilders.standaloneSetup(new AdHocController(h.service, h.employees)).build();
    }

    /** PanelAuthFilter 对本机/面板请求写入 ADMIN 身份（RequestIdentity 靠 request attribute 识别） */
    private static MockHttpServletRequestBuilder asAdmin(MockHttpServletRequestBuilder b) {
        return b.requestAttr(RequestIdentity.ATTR_KIND, RequestIdentity.Kind.ADMIN);
    }

    private String json(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private String createTask(String body) throws Exception {
        String resp = json(asAdmin(post("/api/ad-hoc-tasks"))
                .contentType("application/json").content(body));
        assertEquals("DRAFT", JsonParser.parseString(resp).getAsJsonObject().get("status").getAsString(), resp);
        return resp;
    }

    // ===== AC1：创建 = 空任务（不填文档、DRAFT、零抓取零解析零编译） =====

    @Test
    void createWithoutDocSourcesYieldsDraftAndStartsNothing() throws Exception {
        String req = "{\"name\":\"空手建的任务\",\"instanceId\":5}";
        String resp = json(asAdmin(post("/api/ad-hoc-tasks"))
                .contentType("application/json").content(req));

        JsonObject o = JsonParser.parseString(resp).getAsJsonObject();
        assertEquals("DRAFT", o.get("status").getAsString(), "AC1：创建后 status=DRAFT，响应=" + resp);
        assertEquals("EMPTY", o.get("wikiStatus").getAsString());
        assertEquals("", o.get("error").getAsString());
        assertEquals(0, o.getAsJsonArray("kbEntries").size(), "空任务没有任何材料");
        assertFalse(o.get("running").getAsBoolean(), "没有任何东西在跑");
        // 日志级证据（调用面）：零登记、零解析、零抓取、零编译
        verify(h.kb, never()).stage(anyString(), anyString(), anyString(), nullable(String.class));
        verify(h.kb, never()).add(anyString(), anyString(), anyString(), nullable(String.class));
        verify(h.kb, never()).reparse(anyLong());
        verify(h.kb, never()).setSiteMode(anyLong(), anyBoolean());
        verify(h.wiki, never()).build(any(SupplierJob.class));
        assertEquals(0, h.builds.get());
        System.out.println("[AC1] 请求 = POST /api/ad-hoc-tasks " + req);
        System.out.println("[AC1] 响应 = " + resp);
    }

    /** 兼容口径：老调用方带 docSources → 给了就登记为 STAGED，但不再自动跑（不静默丢数据、不自动启动） */
    @Test
    void createWithDocSourcesRegistersStagedWithoutAutoRun() throws Exception {
        String req = "{\"name\":\"带料任务\",\"instanceId\":5,"
                + "\"docSources\":\"https://docs.acme.com/a\\nhttps://docs.acme.com/b\"}";
        String resp = json(asAdmin(post("/api/ad-hoc-tasks"))
                .contentType("application/json").content(req));

        JsonObject o = JsonParser.parseString(resp).getAsJsonObject();
        assertEquals("DRAFT", o.get("status").getAsString(), resp);
        assertEquals(2, o.getAsJsonArray("kbEntries").size());
        assertEquals("STAGED", o.getAsJsonArray("kbEntries").get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("STAGED", o.getAsJsonArray("kbEntries").get(1).getAsJsonObject().get("status").getAsString());
        verify(h.kb, never()).reparse(anyLong());
        verify(h.wiki, never()).build(any(SupplierJob.class));
        assertEquals(0, h.builds.get());
        System.out.println("[兼容] docSources 给了就登记 STAGED，响应 kbEntries=" + o.getAsJsonArray("kbEntries"));
    }

    // ===== AC2：添加 3 个 URL 后条目全 STAGED，reparse/crawl/build 调用次数均为 0 =====

    @Test
    void appendThreeUrlsOnlyStagesThemWithZeroParseOrBuildCalls() throws Exception {
        createTask("{\"name\":\"t\",\"instanceId\":5}");

        String req = "{\"docSources\":\"https://docs.acme.com/a\\nhttps://docs.acme.com/b\\nhttps://docs.acme.com/c\"}";
        String resp = json(asAdmin(post("/api/ad-hoc-tasks/1/append-sources"))
                .contentType("application/json").content(req));

        JsonObject o = JsonParser.parseString(resp).getAsJsonObject();
        assertEquals(3, o.getAsJsonArray("added").size(), resp);
        assertFalse(o.get("wikiRebuildQueued").getAsBoolean(), "追加永不自动排队重编译");
        String detail = json(get("/api/ad-hoc-tasks/1"));
        JsonObject d = JsonParser.parseString(detail).getAsJsonObject();
        assertEquals(3, d.getAsJsonArray("kbEntries").size());
        for (var el : d.getAsJsonArray("kbEntries")) {
            assertEquals("STAGED", el.getAsJsonObject().get("status").getAsString(), "AC2：条目必须是 STAGED（未执行）");
        }
        // 三个动作彻底分离：添加只登记——reparse/crawl(site 模式)/build 调用次数均为 0
        verify(h.kb, never()).reparse(anyLong());
        verify(h.kb, never()).setSiteMode(anyLong(), anyBoolean());
        verify(h.kb, never()).add(anyString(), anyString(), anyString(), nullable(String.class), anyBoolean());
        verify(h.wiki, never()).build(any(SupplierJob.class));
        assertEquals(0, h.builds.get());
        System.out.println("[AC2] append 响应 = " + resp);
    }

    // ===== AC3：解析（单页）与解析（同站点递归）分别只有被点的那次动作才产生抓取 =====

    @Test
    void parseMaterialsChoosesSiteModeAtExecutionTimeAndOnlyTouchesSelected() throws Exception {
        createTask("{\"name\":\"t\",\"instanceId\":5}");
        json(asAdmin(post("/api/ad-hoc-tasks/1/append-sources")).contentType("application/json")
                .content("{\"docSources\":\"https://docs.acme.com/a\\nhttps://docs.acme.com/b\"}"));

        // ① 解析条目 1（同站点递归）：这时才写 site 模式并触发爬虫分派
        String r1 = json(asAdmin(post("/api/ad-hoc-tasks/1/parse-materials"))
                .contentType("application/json").content("{\"entryIds\":[1],\"site\":true}"));
        assertEquals(1, JsonParser.parseString(r1).getAsJsonObject().getAsJsonArray("started").size(), r1);
        verify(h.kb).setSiteMode(1L, true);
        verify(h.kb, times(1)).reparse(1L);
        verify(h.kb, never()).reparse(2L);
        assertTrue(SupplierKbService.isSiteCrawl(h.entry(1L)), "BFS 决定发生在执行时（meta.site 此刻才落上）");

        // ② 解析条目 2（单页）：不动条目 1，页数语义=单页（不写 meta.site）
        String r2 = json(asAdmin(post("/api/ad-hoc-tasks/1/parse-materials"))
                .contentType("application/json").content("{\"entryIds\":[2],\"site\":false}"));
        assertEquals(1, JsonParser.parseString(r2).getAsJsonObject().getAsJsonArray("started").size(), r2);
        verify(h.kb).setSiteMode(2L, false);
        verify(h.kb, times(1)).reparse(2L);
        verify(h.kb, times(1)).reparse(1L);   // 条目 1 没有被第二次动作碰到
        assertFalse(SupplierKbService.isSiteCrawl(h.entry(2L)));
        assertEquals(0, h.builds.get(), "解析动作永远不含 Wiki 编译");
        System.out.println("[AC3] 单页/整站两次动作分别只碰被选条目；builds=" + h.builds.get());
    }

    // ===== AC4：未解析材料拦住编译并点名；全部就绪后点击 → 真的 build 一次 =====

    @Test
    void buildWikiRefusesAndNamesUnparsedMaterialsThenBuildsOnceWhenAllDone() throws Exception {
        createTask("{\"name\":\"t\",\"instanceId\":5}");
        json(asAdmin(post("/api/ad-hoc-tasks/1/append-sources")).contentType("application/json")
                .content("{\"docSources\":\"https://docs.acme.com/a\\nhttps://docs.acme.com/b\"}"));

        // 未解析（STAGED）→ 400 拒绝并列出具体未就绪条目
        String blocked = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/build-wiki"))
                        .contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        JsonObject bo = JsonParser.parseString(blocked).getAsJsonObject();
        assertEquals("NOT_PARSED", bo.get("code").getAsString(), blocked);
        assertEquals(2, bo.getAsJsonArray("blocked").size(), "点名清单必须列全: " + blocked);
        assertTrue(bo.get("error").getAsString().contains("条目-https://docs.acme.com/a"), bo.get("error").getAsString());
        assertTrue(bo.get("error").getAsString().contains("未执行"), bo.get("error").getAsString());
        assertEquals(0, h.builds.get(), "被拦时零编译");

        // 全部解析完成（用户点过解析，条目 DONE）→ 点击编译 → 真的 build 一次且任务进 READY
        h.kbEntries.forEach(e -> { e.setStatus("DONE"); e.setUpdatedAt(LocalDateTime.now()); });
        String ok = json(asAdmin(post("/api/ad-hoc-tasks/1/build-wiki"))
                .contentType("application/json").content("{}"));
        assertEquals(1, h.builds.get(), "全部就绪后点击 → 真的 build 一次");
        JsonObject oo = JsonParser.parseString(ok).getAsJsonObject();
        assertEquals("READY", oo.get("status").getAsString(), ok);
        assertEquals("READY", oo.getAsJsonObject("wiki").get("status").getAsString());
        System.out.println("[AC4] 拦截响应 = " + blocked);
        System.out.println("[AC4] 编译后 status=" + oo.get("status").getAsString() + ", builds=" + h.builds.get());
    }

    // ===== AC10：4 类失败原始文本透出 + 单条重试只碰这一条 + 重试仍失败原因更新不清空 =====

    @Test
    void failedMaterialsCarryOriginalErrorTextsAndRetryTouchesOnlyThatRow() throws Exception {
        createTask("{\"name\":\"t\",\"instanceId\":5}");
        json(asAdmin(post("/api/ad-hoc-tasks/1/append-sources")).contentType("application/json")
                .content("{\"docSources\":\"https://docs.acme.com/gone\\nhttps://docs.acme.com/slow\\nhttps://spa.acme.com/app\\nhttps://big.acme.com/docs\"}"));
        // 夹具：4 类失败各一条（错误文本 = 真实管线写进条目的原文，逐字）
        fail(h.entry(1L), ERR_404, null);
        fail(h.entry(2L), ERR_TIMEOUT, null);
        fail(h.entry(3L), ERR_SPA, null);
        fail(h.entry(4L), ERR_CAPACITY, "{\"site\":true,\"found\":201,\"loaded\":120,\"failed\":81,\"pending\":0}");

        // ① 每条都显示原始错误文本（断言特征串，不许只断言 FAILED）
        String detail = json(get("/api/ad-hoc-tasks/1"));
        assertTrue(detail.contains("HTTP 404"), "404 特征串必须原样透出");
        assertTrue(detail.contains("request timed out"), "超时原始文本必须原样透出（java.net.http 原文）");
        assertTrue(detail.contains("疑似 JS 动态渲染站点"), "SPA 空壳特征串必须原样透出");
        assertTrue(detail.contains("超出同站点 200 页上限"), "200 页容量超限特征串必须原样透出");
        JsonObject d = JsonParser.parseString(detail).getAsJsonObject();
        for (var el : d.getAsJsonArray("kbEntries")) {
            JsonObject eo = el.getAsJsonObject();
            assertEquals("FAILED", eo.get("status").getAsString());
            assertEquals("抓取失败", eo.get("failKind").getAsString(), "URL 材料标注抓取失败（与解析失败区分，MS8.1）");
            assertFalse(eo.get("error").getAsString().isBlank(), "失败原因不许压成空/一句'失败了'");
        }

        // ② 点该行「重试」只重跑这一条：其他条目与 build 的调用次数必须为 0
        //    重试仍失败（404 → 超时）：原因被更新而非清空，尝试次数与最近失败时间留在条目上
        h.onReparse = e -> {
            e.setStatus("FAILED");
            e.setError(ERR_TIMEOUT);
            e.setMetaJson("{\"attempts\":2,\"lastFailedAt\":\"2026-11-24T12:00:00\"}");
        };
        String retry = json(asAdmin(post("/api/ad-hoc-tasks/1/parse-materials"))
                .contentType("application/json").content("{\"entryIds\":[1]}"));
        assertEquals(1, JsonParser.parseString(retry).getAsJsonObject().getAsJsonArray("started").size(), retry);
        verify(h.kb, times(1)).reparse(1L);
        verify(h.kb, never()).reparse(2L);
        verify(h.kb, never()).reparse(3L);
        verify(h.kb, never()).reparse(4L);
        verify(h.wiki, never()).build(any(SupplierJob.class));
        assertEquals(0, h.builds.get(), "重试绝不连带重编译 Wiki");

        String after = json(get("/api/ad-hoc-tasks/1"));
        JsonObject row1 = JsonParser.parseString(after).getAsJsonObject()
                .getAsJsonArray("kbEntries").get(0).getAsJsonObject();
        assertEquals("FAILED", row1.get("status").getAsString());
        assertEquals(ERR_TIMEOUT, row1.get("error").getAsString(), "重试仍失败 → 显示新的原始原因（404 变超时），不是清空");
        assertEquals(2, row1.get("attempts").getAsInt(), "MS8.5：尝试次数留在条目上");
        assertEquals("2026-11-24T12:00:00", row1.get("lastFailedAt").getAsString(), "MS8.5：最近失败时间留在条目上");
        System.out.println("[AC10] 重试响应 = " + retry);
        System.out.println("[AC10] 重试后行 = " + row1);
    }

    // ===== AC11：站点部分失败三个数 + FAILED 拦编译点名 + 显式跳过后永久记缺 =====

    @Test
    void sitePartialFailureShowsCountsAndSkipRequiresExplicitConsentWithPermanentRecord() throws Exception {
        createTask("{\"name\":\"t\",\"instanceId\":5}");
        json(asAdmin(post("/api/ad-hoc-tasks/1/append-sources")).contentType("application/json")
                .content("{\"docSources\":\"https://docs.acme.com/site\\nhttps://docs.acme.com/broken\"}"));
        // 站点条目：40 成功 / 2 失败的部分导入（DONE + partial，meta 三个数）
        SupplierKbEntry site = h.entry(1L);
        site.setStatus("DONE");
        site.setMetaJson("{\"site\":true,\"found\":42,\"loaded\":40,\"failed\":2,\"pending\":0,\"partial\":true}");
        site.setMdPath("D:\\kb\\adhoc-1\\site-1\\index.md");
        // 另一条 URL 材料抓取失败（原始文本）
        fail(h.entry(2L), ERR_404, null);

        // ① 部分失败分面呈现：共/成功/失败三个数透出
        String detail = json(get("/api/ad-hoc-tasks/1"));
        JsonObject siteRow = JsonParser.parseString(detail).getAsJsonObject()
                .getAsJsonArray("kbEntries").get(0).getAsJsonObject();
        assertEquals(42, siteRow.get("found").getAsInt(), "MS8.3 共");
        assertEquals(40, siteRow.get("loaded").getAsInt(), "MS8.3 成功");
        assertEquals(2, siteRow.get("failed").getAsInt(), "MS8.3 失败");
        assertTrue(siteRow.get("partial").getAsBoolean());

        // ② 存在 FAILED 材料时点编译：默认路径必须走"拦"并点名是哪几条
        String blocked = mvc.perform(asAdmin(post("/api/ad-hoc-tasks/1/build-wiki"))
                        .contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        JsonObject bo = JsonParser.parseString(blocked).getAsJsonObject();
        assertEquals("HAS_FAILED", bo.get("code").getAsString(), blocked);
        assertTrue(bo.get("error").getAsString().contains("条目-https://docs.acme.com/broken"), "点名是哪几条: " + blocked);
        assertTrue(bo.get("error").getAsString().contains(ERR_404), "失败原因原文铺出: " + blocked);
        assertTrue(bo.get("error").getAsString().contains("抓取失败"), bo.get("error").getAsString());
        assertEquals(0, h.builds.get(), "默认拦住：零编译");

        // ③ 用户显式勾选跳过 → 才编译；"本版缺 N 项材料"永久记录并挂到新版本行
        String ok = json(asAdmin(post("/api/ad-hoc-tasks/1/build-wiki"))
                .contentType("application/json").content("{\"skipFailed\":true}"));
        assertEquals(1, h.builds.get(), "显式跳过后真的 build 一次");
        verify(h.kb).setContextStage(2L, "archive");   // 被跳过的失败材料移出本版取材范围
        JsonObject oo = JsonParser.parseString(ok).getAsJsonObject();
        assertEquals("READY", oo.get("status").getAsString(), ok);
        JsonObject missing = oo.getAsJsonObject("wikiMissing");
        assertNotNull(missing, "wikiMissing 永久账本必须随详情透出: " + ok);
        assertEquals(1, missing.get("count").getAsInt(), missing.toString());
        assertEquals(78L, missing.get("revision").getAsLong(), "缺项账挂到刚编译的版本行: " + missing);
        assertTrue(missing.getAsJsonArray("titles").get(0).getAsString().contains("broken"));
        System.out.println("[AC11] 拦截响应 = " + blocked);
        System.out.println("[AC11] wikiMissing = " + missing);
    }

    private static void fail(SupplierKbEntry e, String error, String metaJson) {
        e.setStatus("FAILED");
        e.setError(error);
        if (metaJson != null) e.setMetaJson(metaJson);
    }
}
