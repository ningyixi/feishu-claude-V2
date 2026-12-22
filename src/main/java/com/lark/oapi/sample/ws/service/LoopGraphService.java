package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.AdHocTask;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SkillHook;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import com.lark.oapi.sample.ws.repository.AdHocTaskRepository;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SkillHookRepository;
import com.lark.oapi.sample.ws.repository.SupplierJobRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Loop 白板数据（12-22-loop-topology）：只读派生「实例 · 知识库 · Skill」关系图。
 * <p>
 * 不建新表、不落库——节点与边全部实时来自既有表（流向：知识库 → 实例 → Skill）：
 * <ul>
 *   <li>知识库 → 实例：{@code bot_instance.wiki_codes} 绑定、供应商工作台任务（supplier_job）、
 *       临时需求任务（ad_hoc_task）、Wiki 最新版本编译者（builderInstanceId）；同一对节点合并成一条边。</li>
 *   <li>实例 → Skill：{@code skill_hook.maintainerInstanceId}（维护）与 {@code instanceIds}（监控），
 *       按规范化 skillDir 聚合成一个 Skill 节点。</li>
 * </ul>
 * 纯派生逻辑放在静态 {@link #build} 中，零 Spring 可单测。不输出任何密钥 / openId。
 */
@Service
public class LoopGraphService {

    /** 实例→知识库 关系优先级（合并同一对节点时按此顺序拼 label） */
    private static final Map<String, String> KB_RELATIONS = new LinkedHashMap<>();
    static {
        KB_RELATIONS.put("bind", "绑定知识库");
        KB_RELATIONS.put("job", "供应商任务");
        KB_RELATIONS.put("adhoc", "临时需求");
        KB_RELATIONS.put("build", "编译 Wiki");
    }

    private final BotInstanceRepository instances;
    private final KbCatalogService catalogs;
    private final SupplierJobRepository jobs;
    private final AdHocTaskRepository adHocTasks;
    private final SkillHookRepository hooks;

    public LoopGraphService(BotInstanceRepository instances, KbCatalogService catalogs,
                            SupplierJobRepository jobs, AdHocTaskRepository adHocTasks,
                            SkillHookRepository hooks) {
        this.instances = instances;
        this.catalogs = catalogs;
        this.jobs = jobs;
        this.adHocTasks = adHocTasks;
        this.hooks = hooks;
    }

    public Map<String, Object> graph() {
        return build(instances.findAll(), catalogs.list(), jobs.findAll(), adHocTasks.findAll(), hooks.findAll());
    }

    // ===== 纯派生（离线可测） =====

    public static Map<String, Object> build(List<BotInstance> instanceRows, List<Map<String, Object>> catalogRows,
                                            List<SupplierJob> jobRows, List<AdHocTask> taskRows,
                                            List<SkillHook> hookRows) {
        List<BotInstance> instanceList = new ArrayList<>(instanceRows == null ? List.of() : instanceRows);
        instanceList.sort(Comparator.comparing(BotInstance::getId, Comparator.nullsLast(Long::compareTo)));
        List<Map<String, Object>> cats = catalogRows == null ? List.of() : catalogRows;
        List<SupplierJob> jobList = new ArrayList<>(jobRows == null ? List.of() : jobRows);
        jobList.sort(Comparator.comparing(SupplierJob::getId, Comparator.nullsLast(Long::compareTo)));
        List<AdHocTask> taskList = new ArrayList<>(taskRows == null ? List.of() : taskRows);
        taskList.sort(Comparator.comparing(AdHocTask::getId, Comparator.nullsLast(Long::compareTo)));
        List<SkillHook> hookList = new ArrayList<>(hookRows == null ? List.of() : hookRows);
        hookList.sort(Comparator.comparing(SkillHook::getId, Comparator.nullsLast(Long::compareTo)));

        // ---- 节点 ----
        List<Map<String, Object>> nodes = new ArrayList<>();
        Map<Long, Map<String, Object>> instanceById = new LinkedHashMap<>();
        for (BotInstance bi : instanceList) {
            String nid = "instance:" + bi.getId();
            String name = blank(bi.getName()) ? "#" + bi.getId() : bi.getName().trim();
            String model = blank(bi.getClaudeModel()) ? "默认模型" : bi.getClaudeModel().trim();
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("instanceId", bi.getId());
            meta.put("enabled", bi.isEnabled());
            meta.put("claudeModel", bi.getClaudeModel() == null ? "" : bi.getClaudeModel());
            meta.put("workingDir", !blank(bi.getClaudeWorkingDir()) ? bi.getClaudeWorkingDir() : bi.getShellWorkingDir());
            Map<String, Object> node = node(nid, "instance", name,
                    (bi.isEnabled() ? "启用" : "已停用") + " · " + model, meta);
            nodes.add(node);
            instanceById.put(bi.getId(), node);
        }

        Map<String, Map<String, Object>> kbByCode = new LinkedHashMap<>();
        List<Map<String, Object>> sortedCats = new ArrayList<>(cats);
        sortedCats.sort(Comparator.comparing(m -> String.valueOf(m.getOrDefault("title", m.get("kbCode")))));
        for (Map<String, Object> cat : sortedCats) {
            String code = String.valueOf(cat.get("kbCode"));
            String title = !blank(String.valueOf(cat.get("title"))) ? String.valueOf(cat.get("title")) : code;
            String kind = String.valueOf(cat.getOrDefault("kind", "OTHER"));
            String status = String.valueOf(cat.getOrDefault("status", ""));
            Object pageCount = cat.get("pageCount");
            String sub = kindLabel(kind) + " · " + statusLabel(status)
                    + (pageCount instanceof Number n ? " · " + n.intValue() + " 页" : "");
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("kbCode", code);
            meta.put("title", title);
            meta.put("kind", kind);
            meta.put("status", status);
            meta.put("revisionId", cat.get("revisionId"));
            meta.put("pageCount", pageCount);
            meta.put("sourceCount", cat.get("sourceCount"));
            meta.put("builderInstanceId", cat.get("builderInstanceId"));
            meta.put("updatedAt", cat.get("updatedAt"));
            Map<String, Object> node = node("kb:" + code, "kb", title, sub, meta);
            nodes.add(node);
            kbByCode.put(code, node);
        }

        // Skill 节点：按规范化 skillDir 聚合（Windows 路径大小写/斜杠不敏感）
        Map<String, List<SkillHook>> hooksBySkill = new LinkedHashMap<>();
        Map<String, String> skillDirDisplay = new LinkedHashMap<>();
        for (SkillHook h : hookList) {
            String dir = h.getSkillDir() == null ? "" : h.getSkillDir().trim();
            if (dir.isEmpty()) continue;
            String key = normalizeSkillDir(dir);
            hooksBySkill.computeIfAbsent(key, k -> new ArrayList<>()).add(h);
            skillDirDisplay.putIfAbsent(key, dir.replace('\\', '/').replaceAll("/+$", ""));
        }
        Map<String, String> skillIdByKey = new LinkedHashMap<>();
        List<String> skillKeys = new ArrayList<>(hooksBySkill.keySet());
        skillKeys.sort(Comparator.comparing(k -> skillLabel(k, hooksBySkill.get(k))));
        Map<String, Integer> baseCounts = new LinkedHashMap<>();
        for (String key : skillKeys) baseCounts.merge(skillLabel(key, hooksBySkill.get(key)), 1, Integer::sum);
        for (String key : skillKeys) {
            List<SkillHook> skillHooks = hooksBySkill.get(key);
            String displayDir = skillDirDisplay.get(key);
            String sid = "skill:" + displayDir;
            skillIdByKey.put(key, sid);
            Set<Long> maintainers = new LinkedHashSet<>();
            Set<Long> monitored = new LinkedHashSet<>();
            List<Map<String, Object>> hookMeta = new ArrayList<>();
            boolean anyEnabled = false;
            for (SkillHook h : skillHooks) {
                if (h.getMaintainerInstanceId() != null) maintainers.add(h.getMaintainerInstanceId());
                monitored.addAll(parseIds(h.getInstanceIds()));
                anyEnabled |= h.isEnabled();
                Map<String, Object> hm = new LinkedHashMap<>();
                hm.put("id", h.getId());
                hm.put("name", h.getName());
                hm.put("triggerType", h.getTriggerType());
                hm.put("enabled", h.isEnabled());
                hm.put("instanceIds", new ArrayList<>(parseIds(h.getInstanceIds())));
                hm.put("maintainerInstanceId", h.getMaintainerInstanceId());
                hookMeta.add(hm);
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("skillDir", displayDir);
            meta.put("hooks", hookMeta);
            meta.put("maintainers", new ArrayList<>(maintainers));
            meta.put("monitored", new ArrayList<>(monitored));
            meta.put("enabled", anyEnabled);
            String sub = maintainers.size() + " 个实例维护 · " + skillHooks.size() + " 个 Hook";
            String baseLabel = skillLabel(key, skillHooks);
            String label = baseLabel;
            if (baseCounts.getOrDefault(baseLabel, 0) > 1) {
                // 同名不同目录的 Skill（如测试目录 vs 正式目录）用父目录名消歧，避免白板上两张同名卡
                String parent = parentSegment(displayDir);
                if (!parent.isEmpty()) label = baseLabel + " · " + parent;
            }
            nodes.add(node(sid, "skill", label, sub, meta));
        }

        // ---- 边 ----
        Map<String, EdgeBuilder> kbEdges = new LinkedHashMap<>();
        Map<String, EdgeBuilder> skillEdges = new LinkedHashMap<>();

        // 知识库 → 实例：绑定
        for (BotInstance bi : instanceList) {
            for (String code : KbCatalogService.splitCodes(bi.getWikiCodes())) {
                addKbRelation(kbEdges, instanceById, kbByCode, bi.getId(), code, "bind");
            }
        }
        // 知识库 → 实例：供应商工作台任务
        for (SupplierJob j : jobList) {
            if (j.getInstanceId() == null) continue;
            String code = blank(j.getSupplierCode()) ? "job-" + j.getId() : j.getSupplierCode().trim();
            addKbRelation(kbEdges, instanceById, kbByCode, j.getInstanceId(), code, "job");
        }
        // 知识库 → 实例：临时需求任务
        for (AdHocTask t : taskList) {
            if (t.getInstanceId() == null) continue;
            String code = blank(t.getKbCode()) ? "adhoc-" + t.getId() : t.getKbCode().trim();
            addKbRelation(kbEdges, instanceById, kbByCode, t.getInstanceId(), code, "adhoc");
        }
        // 知识库 → 实例：编译 Wiki（最新版本 builderInstanceId）
        for (Map<String, Object> cat : sortedCats) {
            Long builder = asLong(cat.get("builderInstanceId"));
            if (builder == null) continue;
            addKbRelation(kbEdges, instanceById, kbByCode, builder, String.valueOf(cat.get("kbCode")), "build");
        }

        // 实例 → Skill：维护（maintainer）+ 监控（instanceIds）
        for (Map.Entry<String, List<SkillHook>> en : hooksBySkill.entrySet()) {
            String sid = skillIdByKey.get(en.getKey());
            for (SkillHook h : en.getValue()) {
                if (h.getMaintainerInstanceId() != null) {
                    addSkillRole(skillEdges, instanceById, sid, h.getMaintainerInstanceId(), "维护", h);
                }
                for (Long id : parseIds(h.getInstanceIds())) {
                    addSkillRole(skillEdges, instanceById, sid, id, "监控", h);
                }
            }
        }

        List<Map<String, Object>> edges = new ArrayList<>();
        for (EdgeBuilder eb : kbEdges.values()) edges.add(eb.toMap(KB_RELATIONS));
        for (EdgeBuilder eb : skillEdges.values()) edges.add(eb.toMap(Map.of()));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("nodes", nodes);
        out.put("edges", edges);
        return out;
    }

    // ===== 装配辅助 =====

    private static Map<String, Object> node(String id, String type, String label, String sub, Map<String, Object> meta) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("label", label);
        n.put("sub", sub);
        n.put("meta", meta);
        return n;
    }

    private static void addKbRelation(Map<String, EdgeBuilder> edges, Map<Long, Map<String, Object>> instanceById,
                                      Map<String, Map<String, Object>> kbByCode, Long instanceId, String kbCode,
                                      String relation) {
        if (instanceId == null || kbCode == null || !instanceById.containsKey(instanceId) || !kbByCode.containsKey(kbCode)) return;
        String key = "ik:" + instanceId + ":" + kbCode;
        edges.computeIfAbsent(key, k -> new EdgeBuilder(key, "kb", "kb:" + kbCode, "instance:" + instanceId))
                .addRelation(relation);
    }

    private static void addSkillRole(Map<String, EdgeBuilder> edges, Map<Long, Map<String, Object>> instanceById,
                                     String skillNodeId, Long instanceId, String role, SkillHook hook) {
        if (instanceId == null || !instanceById.containsKey(instanceId) || skillNodeId == null) return;
        String key = "is:" + instanceId + ":" + skillNodeId;
        EdgeBuilder eb = edges.computeIfAbsent(key, k -> new EdgeBuilder(k, "skill", "instance:" + instanceId, skillNodeId));
        eb.addRelation(role);
        eb.addHook(hook.getName(), hook.isEnabled());
    }

    /** 关系合并（同一对节点一条边）：roles 按「维护, 监控」固定顺序，enabled=任一 hook 启用 */
    private static final class EdgeBuilder {
        final String id, kind, source, target;
        final Set<String> relations = new LinkedHashSet<>();
        final Set<String> hookNames = new LinkedHashSet<>();
        boolean enabled = false;

        EdgeBuilder(String id, String kind, String source, String target) {
            this.id = id;
            this.kind = kind;
            this.source = source;
            this.target = target;
        }

        void addRelation(String relation) { relations.add(relation); }

        void addHook(String name, boolean on) {
            if (!blank(name)) hookNames.add(name);
            enabled |= on;
        }

        Map<String, Object> toMap(Map<String, String> labelOf) {
            List<String> labels = new ArrayList<>();
            if (!labelOf.isEmpty()) {
                for (Map.Entry<String, String> en : labelOf.entrySet())
                    if (relations.contains(en.getKey())) labels.add(en.getValue());
            } else {
                for (String role : List.of("维护", "监控")) if (relations.contains(role)) labels.add(role);
                for (String r : relations) if (!labels.contains(r)) labels.add(r);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("source", source);
            m.put("target", target);
            m.put("kind", kind);
            m.put("label", String.join(" · ", labels));
            m.put("relations", labels);
            if ("skill".equals(kind)) {
                m.put("hooks", new ArrayList<>(hookNames));
                m.put("enabled", enabled);
            }
            return m;
        }
    }

    private static String normalizeSkillDir(String dir) {
        return dir.replace('\\', '/').replaceAll("/+$", "").toLowerCase(Locale.ROOT);
    }

    private static String skillLabel(String key, List<SkillHook> skillHooks) {
        String norm = key.replaceAll("/+$", "");
        int idx = norm.lastIndexOf('/');
        String base = idx >= 0 ? norm.substring(idx + 1) : norm;
        if (!blank(base)) return base;
        for (SkillHook h : skillHooks) if (!blank(h.getName())) return h.getName().trim();
        return norm;
    }

    private static String parentSegment(String displayDir) {
        int last = displayDir.lastIndexOf('/');
        if (last <= 0) return "";
        String parent = displayDir.substring(0, last);
        int prev = parent.lastIndexOf('/');
        return prev >= 0 ? parent.substring(prev + 1) : parent;
    }

    private static List<Long> parseIds(String csv) {
        List<Long> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        for (String s : csv.split(",")) {
            try {
                long id = Long.parseLong(s.trim());
                if (id > 0 && !out.contains(id)) out.add(id);
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static Long asLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String kindLabel(String kind) {
        return switch (kind == null ? "" : kind) {
            case "SUPPLIER" -> "供应商";
            case "ADHOC" -> "临时需求";
            default -> "其他";
        };
    }

    private static String statusLabel(String status) {
        return switch (status == null ? "" : status) {
            case "READY" -> "就绪";
            case "BUILDING" -> "编译中";
            case "FAILED" -> "失败";
            case "DISK_ONLY" -> "仅磁盘";
            case "EMPTY" -> "未编译";
            default -> status == null || status.isBlank() ? "—" : status;
        };
    }
}