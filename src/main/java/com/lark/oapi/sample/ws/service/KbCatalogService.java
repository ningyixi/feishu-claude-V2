package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.AdHocTask;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import com.lark.oapi.sample.ws.model.entity.SupplierWikiRevision;
import com.lark.oapi.sample.ws.repository.AdHocTaskRepository;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SupplierJobRepository;
import com.lark.oapi.sample.ws.repository.SupplierWikiRevisionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识库列表（12-08-kb-catalog）：本项目生成的全部 LLM Wiki 的只读目录。
 * <p>
 * 刻意<b>不建独立档案表</b>——列表实时派生自 supplier_wiki_revision（每 kbCode 取最新版）
 * 加磁盘兜底：既有 Wiki 打开页面即"自动建档"（用户要的一次性初始化天然完成），
 * 重编译/新版本零同步成本，永不过期。纯派生逻辑拆成静态函数可离线单测。
 */
@Service
public class KbCatalogService {

    private final SupplierWikiRevisionRepository revisions;
    private final SupplierJobRepository jobs;
    private final AdHocTaskRepository adHocTasks;
    private final BotInstanceRepository instances;
    private final Path kbRoot;

    public KbCatalogService(SupplierWikiRevisionRepository revisions, SupplierJobRepository jobs,
                            AdHocTaskRepository adHocTasks, BotInstanceRepository instances,
                            @Value("${feishu.kb-dir:D:/feishu-claude-data/supplier-kb}") String kbDir) {
        this.revisions = revisions;
        this.jobs = jobs;
        this.adHocTasks = adHocTasks;
        this.instances = instances;
        this.kbRoot = Paths.get(kbDir);
    }

    /** 列表卡片（每 kbCode 一条）。含磁盘独有目录的 DISK_ONLY 兜底档案。 */
    public List<Map<String, Object>> list() {
        return derive(revisions.findAll(), titleIndex(), boundCodes(), this::dirExists, diskDirNames());
    }

    /** supplier-kb 顶层子目录名（磁盘建档兜底：DB 无版本行但磁盘有目录的遗留档案） */
    List<String> diskDirNames() {
        List<String> out = new ArrayList<>();
        try (var s = Files.list(kbRoot)) {
            s.filter(Files::isDirectory).forEach(p -> {
                String n = p.getFileName().toString();
                if (!n.startsWith(".")) out.add(n);
            });
        } catch (Exception ignored) {}
        return out;
    }

    /** 单 kbCode 详情：档案字段 + manifest 页清单 + 绑定实例。无档案记录则 null。 */
    public Map<String, Object> detail(String kbCode) {
        for (Map<String, Object> row : list()) {
            if (kbCode.equals(row.get("kbCode"))) {
                SupplierWikiRevision latest = latestRow(kbCode);
                Map<String, Object> out = new LinkedHashMap<>(row);
                out.put("pages", latest == null ? List.of() : pageRows(latest.getManifestJson()));
                out.put("warnings", latest == null ? List.of() : warningRows(latest.getManifestJson()));
                out.put("boundInstances", boundInstanceNames(kbCode));
                return out;
            }
        }
        return null;
    }

    /** R4 绑定指针（任务2复用）：给实例对话注入的一条指针块；kbCode 不在目录则 null */
    public String bindingPointer(String kbCode) {
        SupplierWikiRevision latest = latestRow(kbCode);
        if (latest == null) return null;
        String title = titleIndex().getOrDefault(kbCode, kbCode);
        String dir = latest.getDirectory() == null || latest.getDirectory().isBlank()
                ? guessDir(kbCode) : latest.getDirectory();
        return pointerText(title, kbCode, latest.getId(), latest.getStatus(), dir);
    }

    /** 指针文案纯函数（可单测） */
    static String pointerText(String title, String kbCode, Long revisionId, String status, String dir) {
        return "📚 知识库《" + title + "》kbCode=" + kbCode + " 版本 #" + revisionId
                + "（" + status + "）目录 " + dir
                + " —— 需要该供应商知识时，先 Read 其中 wiki/index.md 再按需读页面/原文，引用注明出处路径。";
    }

    /** 当前目录里存在的 kbCode（实例绑定的存在性校验用） */
    public Set<String> knownCodes() {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> row : list()) out.add(String.valueOf(row.get("kbCode")));
        return out;
    }

    // ===== 纯派生（离线可测） =====

    /**
     * revisions → 每 kbCode 最新一条 + 磁盘兜底目录 → 卡片行。
     * diskOnlyRows：supplier-kb 顶层目录名（DB 无版本行的建档兜底，如 DB 重建后遗留磁盘档案）。
     */
    public static List<Map<String, Object>> derive(List<SupplierWikiRevision> all, Map<String, String> titles,
            Map<String, List<String>> boundByCode, java.util.function.Predicate<String> dirExists,
            List<String> diskDirNames) {
        Map<String, SupplierWikiRevision> latest = new LinkedHashMap<>();
        for (SupplierWikiRevision r : all)
            latest.merge(r.getKbCode(), r, (a, b) -> a.getId() >= b.getId() ? a : b);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, SupplierWikiRevision> en : latest.entrySet()) {
            String code = en.getKey();
            SupplierWikiRevision r = en.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kbCode", code);
            m.put("title", titles.getOrDefault(code, code));
            m.put("kind", kind(code, titles));
            m.put("revisionId", r.getId());
            m.put("status", r.getStatus());
            m.put("directory", r.getDirectory() == null || r.getDirectory().isBlank() ? guessDirStatic(code) : r.getDirectory());
            m.put("sourceCount", r.getSourceCount());
            m.put("completedSources", r.getCompletedSources());
            m.put("rawChars", r.getRawChars());
            m.put("pageCount", pageRows(r.getManifestJson()).size());
            m.put("model", r.getModel());
            m.put("builderInstanceId", r.getInstanceId());
            m.put("updatedAt", String.valueOf(r.getUpdatedAt()));
            m.put("finishedAt", String.valueOf(r.getFinishedAt()));
            m.put("diskExists", dirExists.test(code));
            m.put("boundInstances", boundByCode.getOrDefault(code, List.of()));
            out.add(m);
        }
        for (String code : diskDirNames) {                     // 磁盘独有 → DISK_ONLY 兜底档案
            if (latest.containsKey(code) || code.equals(".wiki")) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kbCode", code);
            m.put("title", titles.getOrDefault(code, code));
            m.put("kind", kind(code, titles));
            m.put("revisionId", null);
            m.put("status", "DISK_ONLY");
            m.put("directory", guessDirStatic(code));
            m.put("diskExists", true);
            m.put("boundInstances", boundByCode.getOrDefault(code, List.of()));
            out.add(m);
        }
        out.sort(Comparator.comparing(m -> String.valueOf(m.get("title"))));
        return out;
    }

    static String kind(String kbCode, Map<String, String> titles) {
        if (kbCode.matches("adhoc-\\d+")) return "ADHOC";
        return titles.containsKey(kbCode) ? "SUPPLIER" : "OTHER";
    }

    static String guessDirStatic(String kbCode) {
        return "(supplier-kb/.wiki/" + SupplierReferenceContext.digest(kbCode).substring(0, 24) + "/revisions/…)";
    }

    /** manifest → 页清单行（id/title/kind/summary；坏 JSON 返回空不炸列表） */
    static List<Map<String, Object>> pageRows(String manifestJson) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            JsonArray pages = JsonParser.parseString(manifestJson).getAsJsonObject().getAsJsonArray("pages");
            for (var el : pages) {
                JsonObject p = el.getAsJsonObject();
                Map<String, Object> m = new LinkedHashMap<>();
                for (String k : List.of("id", "title", "kind", "summary"))
                    m.put(k, p.has(k) ? p.get(k).getAsString() : "");
                out.add(m);
            }
        } catch (Exception ignored) {}
        return out;
    }

    static List<String> warningRows(String manifestJson) {
        List<String> out = new ArrayList<>();
        try {
            JsonArray w = JsonParser.parseString(manifestJson).getAsJsonObject().getAsJsonArray("warnings");
            for (var el : w) out.add(el.getAsString());
        } catch (Exception ignored) {}
        return out;
    }

    // ===== 装配辅助 =====

    private SupplierWikiRevision latestRow(String kbCode) {
        return revisions.findFirstByKbCodeOrderByIdDesc(kbCode).orElse(null);
    }

    private String guessDir(String kbCode) { return guessDirStatic(kbCode); }

    private Map<String, String> titleIndex() {
        Map<String, String> t = new LinkedHashMap<>();
        for (SupplierJob j : jobs.findAll()) {
            String code = j.getSupplierCode() == null || j.getSupplierCode().isBlank() ? "job-" + j.getId() : j.getSupplierCode().trim();
            if (j.getSupplierName() != null && !j.getSupplierName().isBlank()) t.putIfAbsent(code, j.getSupplierName());
        }
        for (AdHocTask task : adHocTasks.findAll())
            t.putIfAbsent("adhoc-" + task.getId(), task.getName());
        return t;
    }

    private Map<String, List<String>> boundCodes() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (BotInstance bi : instances.findAll())
            for (String code : splitCodes(bi.getWikiCodes()))
                m.computeIfAbsent(code, k -> new ArrayList<>()).add(bi.getName());
        return m;
    }

    public static List<String> splitCodes(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        for (String s : csv.split(",")) { String v = s.trim(); if (!v.isEmpty() && !out.contains(v)) out.add(v); }
        return out;
    }

    private List<String> boundInstanceNames(String kbCode) {
        return boundCodes().getOrDefault(kbCode, List.of());
    }

    private boolean dirExists(String kbCode) {
        // revision.directory 之外的粗验：顶层同名目录或 .wiki 哈希目录任一存在即真
        if (Files.isDirectory(kbRoot.resolve(kbCode.replaceAll("[^a-zA-Z0-9._-]", "_")))) return true;
        Path wiki = kbRoot.resolve(".wiki").resolve(SupplierReferenceContext.digest(kbCode).substring(0, 24));
        return Files.isDirectory(wiki);
    }
}
