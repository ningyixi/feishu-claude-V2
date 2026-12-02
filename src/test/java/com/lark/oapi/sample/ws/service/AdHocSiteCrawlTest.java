package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.AdHocChat;
import com.lark.oapi.sample.ws.model.entity.AdHocTask;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import com.lark.oapi.sample.ws.model.entity.SupplierKbEntry;
import com.lark.oapi.sample.ws.model.entity.SupplierWikiRevision;
import com.lark.oapi.sample.ws.repository.AdHocChatRepository;
import com.lark.oapi.sample.ws.repository.AdHocTaskRepository;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SupplierWikiRevisionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;

/**
 * 临时需求·同站点 BFS 递归抓取在<b>手动阶段模型</b>下的口径（11-24-adhoc-site-crawl SC1–SC5 →
 * 11-24-adhoc-manual-stages MS3/MS4/MS8 改判）mockito 纯单测：
 * MS3 「BFS 整站递归的选择从"添加时"挪到"执行时"」：创建/追加只登记 STAGED（不写 meta.site、不触发爬虫），
 * 点「解析 / 抓取所选材料」时才由 site 参数决定单页/同站点递归（≤200 页，{@link SiteCrawler} 一行未改）/
 * MS4+MS8.4 站点条目 STAGED/PARSING/超限 FAILED 时点编译 → 拦住并点名（默认路径必须走"拦"），
 * 200 页超限的 SiteCrawler 原始错误逐字铺出；显式勾选跳过 → 缺项永久记录（wikiMissing）/
 * AC6 同一 URL 重复追加命中 type+source 去重 / SC5 一条站点来源按一条计脏 /
 * SC2 detail() 把 meta 的 found/loaded/failed/pending/partial（+attempts/lastFailedAt）透传给页面。
 * <p>
 * 真实 HTTP 层的 BFS 行为（多层页/md+html 混合链接/201 页超限站/慢页失败页/取消）见
 * {@link SiteCrawlHttpFixtureTest}（本地 HttpServer 夹具，不访问外网）；深层页面正文进编译输入见
 * {@link SiteCrawlWikiInputTest}。脚手架与 {@link AdHocAppendSourcesTest} 同款：同步 starter + 快进 sleeper。
 */
class AdHocSiteCrawlTest {

    // ===== 测试脚手架 =====

    private static SupplierWikiRevision revision(Long id, String status, LocalDateTime createdAt) {
        SupplierWikiRevision row = new SupplierWikiRevision();
        inject(row, "id", id);
        inject(row, "createdAt", createdAt);
        row.setKbCode("adhoc-1");
        row.setStatus(status);
        row.setSourceCount(1);
        row.setDirectory("D:/kb/.wiki/xyz/revisions/" + id);
        row.setManifestJson("{\"pages\":[{\"id\":\"api-overview\",\"title\":\"接口总览\",\"summary\":\"历史接口清单\"}]}");
        return row;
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

    private static class Harness {
        AdHocTaskRepository taskRepo = mock(AdHocTaskRepository.class);
        AdHocChatRepository chatRepo = mock(AdHocChatRepository.class);
        BotInstanceRepository instanceRepo = mock(BotInstanceRepository.class);
        SupplierKbService kb = mock(SupplierKbService.class);
        SupplierWikiService wiki = mock(SupplierWikiService.class);
        SupplierWikiRevisionRepository wikiRevisions = mock(SupplierWikiRevisionRepository.class);
        ClaudeCodeService claude = mock(ClaudeCodeService.class);
        FeishuBotService feishu = mock(FeishuBotService.class);
        AdHocService service;

        final List<SupplierKbEntry> kbEntries = new ArrayList<>();
        /** reparse 后条目转到的状态；"SITE_PARSING" = 站点抓取进行中（模拟 crawlNow 置 PARSING） */
        String reparseResult = "DONE";
        /** reparse 置 SITE_PARSING 时写进条目的进度 meta（页面「共/成功/失败」数据源） */
        String siteProgressMeta = "{\"site\":true,\"found\":5,\"loaded\":2,\"failed\":0,\"pending\":3}";
        /** FAILED 时的错误文本（超限场景 = SiteCrawler 原始容量错误，逐字） */
        String reparseError = "抓取超时";
        SupplierWikiRevision wikiRow;
        String buildResult = "READY";
        long nextRevisionId = 78L;
        final AtomicInteger builds = new AtomicInteger();
        /** build 调用瞬间的 KB 条目状态快照（断言"全部 DONE 之后才编译"） */
        final List<String> statusAtBuild = new ArrayList<>();
        final List<AdHocChat> chats = new ArrayList<>();

        AdHocTask task;

        Harness() {
            service = new AdHocService(taskRepo, chatRepo, instanceRepo, kb, wiki, wikiRevisions, claude, feishu);
            service.pollIntervalMs = 2;
            service.stepTimeoutMs = 10_000;
            service.sleeper = ms -> { };
            service.starter = (name, r) -> r.run();   // 同步执行流水线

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
            // MS2：创建/追加只登记 STAGED（不写 meta.site——BFS 选择挪到执行时）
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
            // 旧 add 通道只服务 legacy retryStage（INGEST 重跑）——新流程绝不允许走到
            when(kb.add(anyString(), anyString(), anyString(), nullable(String.class))).thenAnswer(inv ->
                    newEntry(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), false));
            when(kb.add(anyString(), anyString(), anyString(), nullable(String.class), anyBoolean())).thenAnswer(inv ->
                    newEntry(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(4, Boolean.class)));
            when(kb.appendText(anyString(), anyString(), nullable(String.class), nullable(String.class),
                    nullable(String.class), nullable(String.class))).thenAnswer(inv -> {
                String type = inv.getArgument(1);
                SupplierKbEntry e = new SupplierKbEntry();
                e.setId((long) (kbEntries.size() + 1));
                e.setKbCode(inv.getArgument(0));
                e.setType(type);
                e.setSource(type + "-fp:mockmockmockmock");
                e.setTitle(("note".equals(type) ? "笔记-" : "聊天-") + e.getId());
                e.setStatus("DONE");
                e.setCreatedAt(LocalDateTime.now());
                kbEntries.add(e);
                return new SupplierKbService.Appended(e, true);
            });
            doAnswer(inv -> {
                SupplierKbEntry e = entry(inv.getArgument(0, Long.class));
                if (e != null) {
                    e.setStatus(reparseResult);
                    if ("SITE_PARSING".equals(reparseResult)) {
                        e.setStatus("PARSING");
                        e.setMetaJson(siteProgressMeta);
                    } else if ("FAILED".equals(reparseResult)) {
                        e.setError(reparseError);
                    }
                }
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
                kbEntries.forEach(e -> statusAtBuild.add(e.getStatus()));
                wikiRow = revision(nextRevisionId++, buildResult, LocalDateTime.now().plusSeconds(1));
                return wikiRow;
            });

            when(chatRepo.save(any(AdHocChat.class))).thenAnswer(inv -> {
                AdHocChat c = inv.getArgument(0);
                if (c.getId() == null) {
                    c.setId((long) (chats.size() + 1));
                    chats.add(c);
                }
                return c;
            });
            when(chatRepo.findByTaskIdOrderByIdAsc(1L)).thenAnswer(inv -> List.copyOf(chats));
            when(claude.chat(anyLong(), anyString(), anyString(), anyString(), nullable(String.class), any(TurnListener.class)))
                    .thenAnswer(inv -> "好的，已处理。");
            when(feishu.notifyUserChecked(nullable(Long.class), nullable(String.class), nullable(String.class)))
                    .thenAnswer(inv -> FeishuBotService.NotifyResult.OK);
        }

        SupplierKbEntry entry(Long id) {
            return kbEntries.stream().filter(x -> x.getId().equals(id)).findFirst().orElse(null);
        }

        private SupplierKbEntry newEntry(String kbCode, String type, String source, boolean site) {
            SupplierKbEntry e = new SupplierKbEntry();
            e.setId((long) (kbEntries.size() + 1));
            e.setKbCode(kbCode);
            e.setType(type);
            e.setSource(source);
            e.setTitle("条目-" + source);
            e.setStatus("md".equals(type) ? "DONE" : "RAW");
            if (site) e.setMetaJson("{\"site\":true}");
            e.setCreatedAt(LocalDateTime.now());
            kbEntries.add(e);
            return e;
        }

        /** 预置 READY 任务 + 一条已 DONE 的旧材料 + 一版旧 READY Wiki（追加场景标准起点） */
        AdHocTask givenReadyTaskWithWiki() {
            task = new AdHocTask();
            task.setId(1L);
            task.setName("改历史接口字段");
            task.setDocSources("https://docs.acme.com/api");
            task.setKbCode("adhoc-1");
            task.setInstanceId(5L);
            task.setStatus("READY");
            task.setWikiStatus("READY");
            task.setError("");

            SupplierKbEntry old = new SupplierKbEntry();
            old.setId(1L); old.setKbCode("adhoc-1"); old.setType("url");
            old.setSource("https://docs.acme.com/api"); old.setStatus("DONE"); old.setTitle("旧接口文档");
            old.setCreatedAt(LocalDateTime.now().minusDays(1));
            old.setUpdatedAt(LocalDateTime.now().minusDays(1));
            old.setMetaJson("{}");
            kbEntries.add(old);

            wikiRow = revision(77L, "READY", LocalDateTime.now().minusHours(2));
            return task;
        }
    }

    private static final String CAPACITY_ERROR =
            "发现第 201 个页面，超出同站点 200 页上限——本次导入不完整，请缩小范围或分批导入";

    // ===== MS3：创建只登记（siteCrawl 只是任务级默认值），BFS 的选择挪到点「解析」时 =====

    @Test
    void createWithSiteCrawlOnlyStagesAndPersistsDefaultWithoutCrawling(@TempDir java.nio.file.Path dir) throws Exception {
        var h = new Harness();
        java.nio.file.Path pdf = dir.resolve("supplier-api.pdf");
        java.nio.file.Files.writeString(pdf, "dummy");   // 登记预检只要求文件真实存在（内容校验在解析时）

        var t = h.service.create("整站抓取任务", 5L,
                "https://docs.acme.com/api\n" + pdf, true);

        assertEquals("DRAFT", t.getStatus(), "创建 = 空任务（MS1），不启动任何阶段");
        assertTrue(t.isSiteCrawl(), "siteCrawl 保留为解析动作的任务级默认值（执行时可覆盖，非幽灵开关）");
        // 只登记：URL 与 pdf 都走 stage → STAGED；meta.site 不写（BFS 决定属于执行时）
        verify(h.kb).stage("adhoc-1", "url", "https://docs.acme.com/api", null);
        verify(h.kb).stage("adhoc-1", "pdf", pdf.toString(), null);
        assertEquals("STAGED", h.kbEntries.get(0).getStatus());
        assertFalse(SupplierKbService.isSiteCrawl(h.kbEntries.get(0)), "添加时不得写 meta.site（加一个 URL ≠ 要爬全站）");
        // 零抓取 / 零解析 / 零编译
        verify(h.kb, never()).reparse(anyLong());
        verify(h.kb, never()).setSiteMode(anyLong(), anyBoolean());
        verify(h.kb, never()).add(anyString(), anyString(), anyString(), nullable(String.class), anyBoolean());
        assertEquals(0, h.builds.get());
        System.out.println("[MS3-创建] 条目状态=" + h.kbEntries.get(0).getStatus()
                + ", meta=" + h.kbEntries.get(0).getMetaJson() + ", siteCrawl默认=" + t.isSiteCrawl()
                + ", reparse=0, builds=" + h.builds.get() + ", 任务态=" + t.getStatus());
    }

    @Test
    void createWithoutSiteCrawlKeepsSinglePageDefault() {
        var h = new Harness();

        var t = h.service.create("单页任务", 5L, "https://docs.acme.com/api");

        assertEquals("DRAFT", t.getStatus());
        assertFalse(t.isSiteCrawl());
        verify(h.kb).stage("adhoc-1", "url", "https://docs.acme.com/api", null);
        verify(h.kb, never()).add(anyString(), anyString(), anyString(), nullable(String.class), anyBoolean());
        SupplierKbEntry e = h.kbEntries.get(0);
        assertFalse(SupplierKbService.isSiteCrawl(e), "不勾选不得写 meta.site（isSiteCrawl=解析分派爬虫的唯一判据）");
        assertEquals(0, h.builds.get());
    }

    /** MS3 执行时选择①：点「解析（同站点递归）」→ 这时才写 meta.site=true 并触发爬虫（reparse → crawlNow 分派） */
    @Test
    void parseMaterialsWithSiteTrueChoosesBfsAtExecutionTime() {
        var h = new Harness();
        h.service.create("整站抓取任务", 5L, "https://docs.acme.com/api");
        h.reparseResult = "SITE_PARSING";   // 模拟 crawlNow：置 PARSING + 进度 meta

        JsonObject out = h.service.parseMaterials(1L, List.of(), true);

        assertEquals(1, out.getAsJsonArray("started").size(), out.toString());
        // 执行时才决定 BFS：先写模式，再触发解析（isSiteCrawl → crawlNow，SiteCrawler 语义一行未改）
        var order = inOrder(h.kb);
        order.verify(h.kb).setSiteMode(1L, true);
        order.verify(h.kb).reparse(1L);
        assertTrue(SupplierKbService.isSiteCrawl(h.entry(1L)), "meta.site 在点解析时才落上");
        assertEquals("PARSING", h.entry(1L).getStatus(), "站点抓取进行中");
        assertEquals(0, h.builds.get(), "解析动作不含任何 Wiki 编译");
        System.out.println("[MS3-执行时BFS] started=" + out.getAsJsonArray("started")
                + ", meta=" + h.entry(1L).getMetaJson() + ", builds=" + h.builds.get());
    }

    /** MS3 执行时选择②：点「解析（单页）」→ 只有这一次动作产生抓取，页数=1（不写 meta.site） */
    @Test
    void parseMaterialsWithSiteFalseKeepsSinglePageSemantics() {
        var h = new Harness();
        h.service.create("单页任务", 5L, "https://docs.acme.com/api");
        h.reparseResult = "DONE";

        JsonObject out = h.service.parseMaterials(1L, List.of(), false);

        assertEquals(1, out.getAsJsonArray("started").size(), out.toString());
        verify(h.kb).setSiteMode(1L, false);
        verify(h.kb, times(1)).reparse(1L);
        assertFalse(SupplierKbService.isSiteCrawl(h.entry(1L)), "单页解析不得写 meta.site");
        assertEquals("DONE", h.entry(1L).getStatus());
        assertEquals(0, h.builds.get());
    }

    /** 追加面板不再有站点开关：URL 行只登记 STAGED，聊天记录走 appendText（内容即材料） */
    @Test
    void appendSourcesRegistersStagedWithoutAnySiteFlag() {
        var h = new Harness();
        h.givenReadyTaskWithWiki();

        JsonObject out = h.service.appendSources(1L, "https://docs.acme.com/api-v2", "群里确认字段改 v2", null,
                null, null, null);

        verify(h.kb).stage("adhoc-1", "url", "https://docs.acme.com/api-v2", null);
        verify(h.kb, never()).add(anyString(), anyString(), anyString(), nullable(String.class));
        verify(h.kb, never()).add(anyString(), anyString(), anyString(), nullable(String.class), anyBoolean());
        verify(h.kb).appendText("adhoc-1", "chat", null, "群里确认字段改 v2", null, null);
        assertEquals(2, out.getAsJsonArray("added").size(), out.toString());
        assertFalse(out.get("wikiRebuildQueued").getAsBoolean(), "追加永不自动重编译");
        assertEquals(0, h.builds.get());
        assertFalse(SupplierKbService.isSiteCrawl(h.entry(2L)), "追加时不得替用户决定爬全站");
        System.out.println("[MS2-追加] added=" + out.getAsJsonArray("added") + ", rebuild=" + out.get("wikiRebuildQueued"));
    }

    /** legacy 锚点：旧自动流水线创建、停在 INGEST 的存量任务，「重试本段」仍按任务行 siteCrawl 走 5 参 add（行为不变） */
    @Test
    void retryStageAfterRestartKeepsSiteFlagFromTaskRow() {
        var h = new Harness();
        h.task = new AdHocTask();
        h.task.setId(1L);
        h.task.setName("重启中断的整站任务");
        h.task.setDocSources("https://docs.acme.com/api");
        h.task.setKbCode("adhoc-1");
        h.task.setInstanceId(5L);
        h.task.setStatus("INGEST");
        h.task.setWikiStatus("EMPTY");
        h.task.setError("上次执行因服务重启中断，已停在原阶段（INGEST）——请手动继续");
        h.task.setSiteCrawl(true);
        // kbEntries 为空 = 上个进程在入库前就被杀

        h.service.retryStage(1L);

        verify(h.kb).add("adhoc-1", "url", "https://docs.acme.com/api", null, true);
        verify(h.kb, never()).add(anyString(), anyString(), anyString(), nullable(String.class));
        assertEquals("READY", h.task.getStatus());
        System.out.println("[SC1-legacy重试] 重启后手动重试仍按 site=true 入库, 终态=" + h.task.getStatus());
    }

    // ===== MS4：站点条目未就绪（STAGED/PARSING）→ 点编译被拦且点名，绝不触发 build =====

    @Test
    void buildWikiBlockedWhileSiteEntryParsing() {
        var h = new Harness();
        h.service.create("整站抓取任务", 5L, "https://docs.acme.com/api");
        h.reparseResult = "SITE_PARSING";
        h.service.parseMaterials(1L, List.of(), true);   // 抓取进行中（PARSING + 进度 meta）

        var ex = assertThrows(AdHocService.BuildBlockedException.class, () -> h.service.buildWiki(1L, false));
        assertEquals("NOT_PARSED", ex.kind, "进行中的材料不可跳过——没有 skip 选项");
        assertTrue(ex.getMessage().contains("条目-https://docs.acme.com/api"), "必须点名是哪几条: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("解析进行中"), ex.getMessage());
        assertEquals(0, h.builds.get(), "站点条目未完成 → Wiki 编译一次都不得触发");
        verify(h.wiki, never()).build(any(SupplierJob.class));
        // skipFailed=true 也拦（进行中的材料没有跳过语义）
        assertThrows(AdHocService.BuildBlockedException.class, () -> h.service.buildWiki(1L, true));
        assertEquals(0, h.builds.get());
        System.out.println("[MS4-拦截] " + ex.getMessage());
    }

    @Test
    void buildWikiBlockedWhenSiteEntryStillStaged() {
        var h = new Harness();
        h.service.create("整站抓取任务", 5L, "https://docs.acme.com/api");   // STAGED，从未解析

        var ex = assertThrows(AdHocService.BuildBlockedException.class, () -> h.service.buildWiki(1L, false));
        assertEquals("NOT_PARSED", ex.kind);
        assertTrue(ex.getMessage().contains("未执行"), ex.getMessage());
        assertEquals(0, h.builds.get(), "不许偷偷只用已解析的那部分编一个缺页 Wiki");
    }

    // ===== MS8.4 / AC10+AC11：200 页超限 → 原始错误逐字点名；默认拦，显式跳过才编译并永久记缺 =====

    @Test
    void capacityOverLimitBlocksBuildWithOriginalCrawlerErrorUntilExplicitSkip() {
        var h = new Harness();
        h.service.create("超限整站任务", 5L, "https://docs.acme.com/api");
        h.reparseResult = "FAILED";
        h.reparseError = CAPACITY_ERROR;   // crawlNow 落进条目 error 的原文（truncErr 400 内不截断）
        h.service.parseMaterials(1L, List.of(), true);

        SupplierKbEntry e = h.kbEntries.get(0);
        assertEquals("FAILED", e.getStatus(), "条目如实 FAILED，不计入已就绪材料");
        assertEquals(CAPACITY_ERROR, e.getError(), "条目上保留 SiteCrawler 原始容量错误逐字");

        // 默认路径必须走"拦"：点名 + 原始原因铺出，零编译
        var ex = assertThrows(AdHocService.BuildBlockedException.class, () -> h.service.buildWiki(1L, false));
        assertEquals("HAS_FAILED", ex.kind, "失败项才给显式跳过选项");
        assertTrue(ex.getMessage().contains(CAPACITY_ERROR), "拦截必须逐字带原始错误: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("抓取失败"), "URL 材料标注为抓取失败（与解析失败区分）");
        assertEquals(1, ex.blocked.size());
        assertEquals(CAPACITY_ERROR, ex.blocked.get(0).getAsJsonObject().get("error").getAsString());
        assertEquals(0, h.builds.get(), "默认不给跳过：缺页 Wiki 看着正常，比红着更危险");

        // 用户显式勾选跳过 → 才编译；"本版缺 N 项"永久记录并挂到新版本行
        h.reparseResult = "DONE";   // 之后的编译等待不再受影响（同步 starter 一次跑完）
        h.service.buildWiki(1L, true);
        assertEquals(1, h.builds.get(), "显式跳过后真的 build 一次");
        assertEquals("archive", e.getContextStage(), "被跳过的失败材料移出本版取材范围（重试时恢复）");
        assertEquals("READY", h.task.getStatus());
        JsonObject missing = JsonParser.parseString(h.task.getWikiMissing()).getAsJsonObject();
        assertEquals(1, missing.get("count").getAsInt(), h.task.getWikiMissing());
        assertEquals(78L, missing.get("revision").getAsLong(), "缺项账挂到刚编译的版本行（永久记录）");
        assertTrue(missing.getAsJsonArray("titles").get(0).getAsString().contains("docs.acme.com"));
        System.out.println("[MS8.4] 条目error原文=" + e.getError());
        System.out.println("[MS8.4] wikiMissing=" + h.task.getWikiMissing());
    }

    // ===== AC6：同一 URL 行重复追加命中 type+source 去重 =====

    @Test
    void duplicateSiteUrlAppendDedupsByTypeAndSource() {
        var h = new Harness();
        h.givenReadyTaskWithWiki();

        h.service.appendSources(1L, "https://docs.acme.com/api-v2", null, null, null, null, null);
        var second = h.service.appendSources(1L, "https://docs.acme.com/api-v2", null, null, null, null, null);

        assertEquals(0, second.getAsJsonArray("added").size(), second.toString());
        assertEquals(1, second.getAsJsonArray("duplicated").size(), second.toString());
        assertFalse(second.get("wikiRebuildQueued").getAsBoolean());
        assertEquals(0, h.builds.get(), "追加永不自动编译");
        assertEquals(2, h.kbEntries.size(), "站点条目只有一条（旧 1 + 新 1），不因站点目录重复入库");
        verify(h.kb, times(1)).stage(anyString(), anyString(), anyString(), nullable(String.class));
        System.out.println("[AC6] second=" + second);
    }

    // ===== SC5：一条站点来源按一条计脏（200 页不算 200 条） =====

    @Test
    void siteEntryCountsAsOnePendingMaterialNotPerPage() {
        var h = new Harness();
        h.givenReadyTaskWithWiki();

        h.service.appendSources(1L, "https://docs.acme.com/api-v2", null, null, null, null, null);
        // 模拟 crawlNow 完成后的 meta：200 页全部载入
        SupplierKbEntry siteEntry = h.kbEntries.get(1);
        siteEntry.setMetaJson("{\"site\":true,\"found\":200,\"loaded\":200,\"failed\":0,\"pending\":0}");

        var pending = h.service.pendingMaterials("adhoc-1");
        assertEquals(1, pending.count(), "站点来源按整条计 1，不得把 200 页算成 200 条待处理材料");
        assertEquals(List.of(siteEntry.getTitle()), pending.titles());

        JsonObject detail = h.service.detail(1L);
        assertEquals(1, detail.get("pendingMaterialCount").getAsInt(), detail.toString());
        assertEquals(0, h.builds.get(), "只提示不动手");
        System.out.println("[SC5] pendingMaterialCount=" + detail.get("pendingMaterialCount")
                + ", titles=" + detail.getAsJsonArray("pendingMaterialTitles"));
    }

    // ===== SC2 + MS8.3/8.5：detail() 透传站点进度三个数 + 重试历史 =====

    @Test
    void detailCarriesSiteProgressFieldsForEntryRows() {
        var h = new Harness();
        h.givenReadyTaskWithWiki();
        h.service.appendSources(1L, "https://docs.acme.com/api-v2", null, null, null, null, null);
        SupplierKbEntry siteEntry = h.kbEntries.get(1);
        siteEntry.setStatus("DONE");
        siteEntry.setMetaJson("{\"site\":true,\"found\":42,\"loaded\":40,\"failed\":2,\"pending\":0,\"partial\":true,\"attempts\":2,\"lastFailedAt\":\"2026-11-24T10:00:00\"}");
        siteEntry.setMdPath("D:\\kb\\adhoc-1\\site-2\\index.md");

        JsonObject detail = h.service.detail(1L);
        JsonObject eo = detail.getAsJsonArray("kbEntries").get(1).getAsJsonObject();
        assertTrue(eo.get("site").getAsBoolean());
        assertEquals(42, eo.get("found").getAsInt(), "MS8.3 三个数：共");
        assertEquals(40, eo.get("loaded").getAsInt(), "MS8.3 三个数：成功");
        assertEquals(2, eo.get("failed").getAsInt(), "MS8.3 三个数：失败");
        assertEquals(0, eo.get("pending").getAsInt());
        assertTrue(eo.get("partial").getAsBoolean());
        assertEquals(2, eo.get("attempts").getAsInt(), "MS8.5 重试次数留在条目上");
        assertEquals("2026-11-24T10:00:00", eo.get("lastFailedAt").getAsString(), "MS8.5 最近失败时间留在条目上");
        assertEquals("D:\\kb\\adhoc-1\\site-2\\index.md", eo.get("mdPath").getAsString(),
                "产物路径透传（页面据此显示产物目录）");
        System.out.println("[SC2] 站点条目 detail JSON=" + eo);
    }
}
