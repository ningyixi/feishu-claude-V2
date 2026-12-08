package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.SupplierWikiRevision;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 知识库目录派生纯函数单测（12-08-kb-catalog / 12-08-llm-wiki）。
 * 零网络零 Spring：列表=revision 行集合的确定性派生，绑定指针=文案纯函数。
 */
class KbCatalogServiceTest {

    private static SupplierWikiRevision rev(long id, String kbCode, String status, String manifest) {
        SupplierWikiRevision r = new SupplierWikiRevision();
        try {
            var f = SupplierWikiRevision.class.getDeclaredField("id");
            f.setAccessible(true);
            f.set(r, id);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        r.setKbCode(kbCode);
        r.setStatus(status);
        r.setDirectory("D:/kb/.wiki/abc/revisions/" + id);
        r.setSourceCount(7);
        r.setModel("qwen3.8-flash-anthropic");
        r.setInstanceId(3L);
        r.setManifestJson(manifest);
        return r;
    }

    private static final String MANIFEST = """
            {"pages":[{"id":"api-overview","title":"接口总览","kind":"api","summary":"鉴权与主链路"},
                      {"id":"cancel","title":"取消约定","kind":"constraints","summary":"必须传外部单号"}],
             "critical":["cancel"],"entrypoints":{"all":["api-overview"]},"warnings":["缺价格字段"]}""";

    @Test
    void latestRevisionPerKbCodeWins() {
        var rows = KbCatalogService.derive(
                List.of(rev(1, "Mews", "FAILED", "{}"), rev(9, "Mews", "READY", MANIFEST), rev(4, "Engine", "READY", MANIFEST)),
                Map.of(), Map.of(), c -> true, List.of());
        assertEquals(2, rows.size());
        var mews = rows.stream().filter(m -> m.get("kbCode").equals("Mews")).findFirst().orElseThrow();
        assertEquals(9L, mews.get("revisionId"), "同 kbCode 必须取 id 最大的最新版");
        assertEquals("READY", mews.get("status"));
        assertEquals(2, mews.get("pageCount"), "页数取自 manifest.pages");
    }

    @Test
    void kindAndTitleResolution() {
        var rows = KbCatalogService.derive(
                List.of(rev(1, "adhoc-9", "READY", "{}"), rev(2, "Mews", "READY", "{}"), rev(3, "ghost", "READY", "{}")),
                Map.of("Mews", "Mews Hotel", "adhoc-9", "临时需求任务X"), Map.of(), c -> true, List.of());
        assertEquals("ADHOC", rows.stream().filter(m -> m.get("kbCode").equals("adhoc-9")).findFirst().orElseThrow().get("kind"));
        assertEquals("SUPPLIER", rows.stream().filter(m -> m.get("kbCode").equals("Mews")).findFirst().orElseThrow().get("kind"));
        assertEquals("OTHER", rows.stream().filter(m -> m.get("kbCode").equals("ghost")).findFirst().orElseThrow().get("kind"));
        assertEquals("临时需求任务X", rows.stream().filter(m -> m.get("kbCode").equals("adhoc-9")).findFirst().orElseThrow().get("title"));
        assertEquals("ghost", rows.stream().filter(m -> m.get("kbCode").equals("ghost")).findFirst().orElseThrow().get("title"), "无名兜底 kbCode");
    }

    @Test
    void diskOnlyDirsBecomeFallbackArchives() {
        // 一次性"初始化"的兜底面：DB 没有行、磁盘有目录 → DISK_ONLY 卡片而不是消失
        var rows = KbCatalogService.derive(
                List.of(rev(1, "Mews", "READY", "{}")), Map.of(), Map.of(), c -> true,
                List.of("Mews", "LegacyVendor", "RAW-TEST"));
        assertEquals(3, rows.size(), "Mews(DB) + LegacyVendor + RAW-TEST(磁盘兜底)");
        var legacy = rows.stream().filter(m -> m.get("kbCode").equals("LegacyVendor")).findFirst().orElseThrow();
        assertEquals("DISK_ONLY", legacy.get("status"));
        assertNull(legacy.get("revisionId"));
        String dir = String.valueOf(legacy.get("directory"));
        assertTrue(dir.contains(".wiki") && dir.contains("revisions"), "DISK_ONLY 也要给出磁盘目录猜测: " + dir);
        // 已在 DB 出现的目录名不得重复建档
        assertEquals(1, rows.stream().filter(m -> m.get("kbCode").equals("Mews")).count());
    }

    @Test
    void boundInstancesAnnotatedFromInstanceCsv() {
        var rows = KbCatalogService.derive(
                List.of(rev(1, "Mews", "READY", "{}")), Map.of(),
                Map.of("Mews", List.of("实例A", "渠道1")), c -> true, List.of());
        assertEquals(List.of("实例A", "渠道1"), rows.get(0).get("boundInstances"));
    }

    // ===== 12-08-llm-wiki：splitCodes 清洗与指针文案 =====

    @Test
    void splitCodesCleansAndDedups() {
        assertEquals(List.of("Mews", "adhoc-9"), KbCatalogService.splitCodes(" Mews ,, adhoc-9,Mews "));
        assertEquals(List.of(), KbCatalogService.splitCodes(null));
        assertEquals(List.of(), KbCatalogService.splitCodes("   "));
    }

    @Test
    void pointerTextCarriesAllLeadFacts() {
        String p = KbCatalogService.pointerText("Mews Hotel", "Mews", 48L, "READY", "D:/kb/.wiki/x/revisions/48");
        assertTrue(p.contains("《Mews Hotel》") && p.contains("kbCode=Mews") && p.contains("#48") && p.contains("READY"));
        assertTrue(p.contains("D:/kb/.wiki/x/revisions/48"), "目录必须在场——agent 靠路径 Read");
        assertTrue(p.contains("wiki/index.md"), "必须给出入口读法");
    }

    @Test
    void brokenManifestDegradesToEmptyPages() {
        assertEquals(List.of(), KbCatalogService.pageRows("not json"));
        assertEquals(List.of(), KbCatalogService.pageRows("{}"));
        assertEquals(List.of(), KbCatalogService.warningRows(null));
    }
}
