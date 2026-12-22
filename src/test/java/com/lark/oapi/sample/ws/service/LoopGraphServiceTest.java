package com.lark.oapi.sample.ws.service;

import com.google.gson.Gson;
import com.lark.oapi.sample.ws.model.entity.AdHocTask;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SkillHook;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Loop 白板图派生纯函数单测（12-22-loop-topology）。零网络零 Spring：
 * 同一对节点合并成一条边、关系优先级、缺失节点过滤、Skill 按目录聚合与角色合并、不泄露密钥。
 */
class LoopGraphServiceTest {

    private static BotInstance instance(long id, String name, boolean enabled, String wikiCodes) {
        BotInstance b = new BotInstance();
        b.setId(id);
        b.setName(name);
        b.setEnabled(enabled);
        b.setClaudeModel("qwen3.8-flash-anthropic");
        b.setWikiCodes(wikiCodes);
        b.setFeishuAppSecret("TOP_SECRET_" + id);
        b.setAuthorizedOpenId("ou_secret_" + id);
        return b;
    }

    private static Map<String, Object> kb(String code, String title, String kind, String status, Long builder, int pages) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kbCode", code);
        m.put("title", title);
        m.put("kind", kind);
        m.put("status", status);
        m.put("revisionId", 1L);
        m.put("pageCount", pages);
        m.put("sourceCount", 2);
        m.put("builderInstanceId", builder);
        return m;
    }

    private static SupplierJob job(long id, String code, Long instanceId) {
        SupplierJob j = new SupplierJob();
        j.setId(id);
        j.setSupplierCode(code);
        j.setInstanceId(instanceId);
        return j;
    }

    private static AdHocTask task(long id, String kbCode, Long instanceId) {
        AdHocTask t = new AdHocTask();
        t.setId(id);
        t.setKbCode(kbCode);
        t.setInstanceId(instanceId);
        return t;
    }

    private static SkillHook hook(long id, String name, String dir, Long maintainer, String instanceIds, boolean enabled) {
        SkillHook h = new SkillHook();
        h.setId(id);
        h.setName(name);
        h.setSkillDir(dir);
        h.setMaintainerInstanceId(maintainer);
        h.setInstanceIds(instanceIds);
        h.setTriggerType("CRON");
        h.setEnabled(enabled);
        return h;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> nodes(Map<String, Object> graph) {
        return (List<Map<String, Object>>) graph.get("nodes");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> edges(Map<String, Object> graph) {
        return (List<Map<String, Object>>) graph.get("edges");
    }

    private static Map<String, Object> find(List<Map<String, Object>> rows, String key, String value) {
        return rows.stream().filter(r -> value.equals(String.valueOf(r.get(key)))).findFirst().orElse(null);
    }

    private static Map<String, Object> edge(List<Map<String, Object>> edges, String source, String target) {
        return edges.stream().filter(e -> source.equals(e.get("source")) && target.equals(e.get("target"))).findFirst().orElse(null);
    }

    @Test
    void buildsNodesAndMergesInstanceKbRelationsByPriority() {
        var instances = List.of(instance(1, "实例A", true, "K1"), instance(2, "实例B", false, ""));
        var catalogs = List.of(
                kb("K1", "供应商K", "SUPPLIER", "READY", 2L, 3),
                kb("K2", "临时需求X", "ADHOC", "READY", 1L, 4));
        var jobs = List.of(job(10, "K1", 1L), job(11, "", 1L));          // job-11 无对应知识库 → 丢弃
        var tasks = List.of(task(5, "K2", 2L), task(6, "adhoc-6", 1L));   // adhoc-6 无对应知识库 → 丢弃
        Map<String, Object> graph = LoopGraphService.build(instances, catalogs, jobs, tasks, List.of());

        var nodes = nodes(graph);
        var edges = edges(graph);
        assertEquals(4, nodes.size(), "2 实例 + 2 知识库 + 0 Skill");
        assertEquals("instance:1", nodes.get(0).get("id"));
        assertEquals("kb:K1", find(nodes, "id", "kb:K1").get("id"));
        assertEquals("供应商 · 就绪 · 3 页", find(nodes, "id", "kb:K1").get("sub"));

        var e1 = edge(edges, "kb:K1", "instance:1");
        assertNotNull(e1, "绑定 + 供应商任务应合并为一条边（知识库 → 实例）");
        assertEquals("kb", e1.get("kind"));
        assertEquals("kb:K1", e1.get("source"), "知识库边方向：知识库 → 实例");
        assertEquals("instance:1", e1.get("target"));
        assertEquals("绑定知识库 · 供应商任务", e1.get("label"), "关系按优先级拼装");
        assertEquals(List.of("绑定知识库", "供应商任务"), e1.get("relations"));

        assertEquals("编译 Wiki", edge(edges, "kb:K1", "instance:2").get("label"));
        assertEquals("编译 Wiki", edge(edges, "kb:K2", "instance:1").get("label"));
        assertEquals("临时需求", edge(edges, "kb:K2", "instance:2").get("label"));
        assertEquals(4, edges.size(), "缺失 KB（job-11 / adhoc-6）不得产生边");
        for (var e : edges) {
            assertNotNull(find(nodes, "id", String.valueOf(e.get("source"))), "边源必须是已存在节点");
            assertNotNull(find(nodes, "id", String.valueOf(e.get("target"))), "边目标必须是已存在节点");
        }
    }

    @Test
    void aggregatesSkillNodesByNormalizedDirAndMergesMaintainAndMonitorRoles() {
        var instances = List.of(instance(1, "实例A", true, ""), instance(2, "实例B", true, ""));
        var hooks = List.of(
                hook(100, "hookA", "D:\\skills\\create-supplier", 1L, "1,2", true),
                hook(101, "hookB", "d:/skills/create-supplier/", 2L, "2", true),   // 同目录不同写法 → 同一 Skill 节点
                hook(102, "hookC", "D:\\skills\\review-supplier", 1L, "2", false));
        Map<String, Object> graph = LoopGraphService.build(instances, List.of(), List.of(), List.of(), hooks);
        var nodes = nodes(graph);
        var edges = edges(graph);

        var skills = nodes.stream().filter(n -> "skill".equals(n.get("type"))).toList();
        assertEquals(2, skills.size(), "同目录 Hook 聚合成一个 Skill 节点");
        var create = find(nodes, "id", "skill:D:/skills/create-supplier");
        assertNotNull(create, "Skill id 使用规范化目录（首个展示写法）");
        assertEquals("create-supplier", create.get("label"));
        assertEquals("2 个实例维护 · 2 个 Hook", create.get("sub"));
        @SuppressWarnings("unchecked") var meta = (Map<String, Object>) create.get("meta");
        assertEquals(List.of(1L, 2L), meta.get("maintainers"));
        assertEquals(List.of(1L, 2L), meta.get("monitored"));
        assertEquals("review-supplier", find(nodes, "id", "skill:D:/skills/review-supplier").get("label"));

        var a2create = edge(edges, "instance:1", "skill:D:/skills/create-supplier");
        assertEquals("维护 · 监控", a2create.get("label"), "维护者同时是监控实例 → 角色合并");
        assertEquals(List.of("维护", "监控"), a2create.get("relations"));
        assertEquals(Boolean.TRUE, a2create.get("enabled"));
        assertEquals(List.of("hookA"), a2create.get("hooks"));

        var b2create = edge(edges, "instance:2", "skill:D:/skills/create-supplier");
        assertEquals("维护 · 监控", b2create.get("label"));
        assertEquals(List.of("hookA", "hookB"), b2create.get("hooks"), "同边 Hook 名去重聚合");

        var a2review = edge(edges, "instance:1", "skill:D:/skills/review-supplier");
        assertEquals("维护", a2review.get("label"));
        assertEquals(Boolean.FALSE, a2review.get("enabled"), "全部 Hook 停用时边标记 enabled=false");

        var b2review = edge(edges, "instance:2", "skill:D:/skills/review-supplier");
        assertEquals("监控", b2review.get("label"), "非维护者但有监控关系 → 监控角色");

        // Skill 边不产生实例→不存在的边：instanceIds 含不存在的 99
        var hooksWithGhost = List.of(hook(103, "hookD", "D:\\skills\\x", 99L, "1,99", true));
        var g2 = LoopGraphService.build(instances, List.of(), List.of(), List.of(), hooksWithGhost);
        assertEquals(1, edges(g2).size());
        assertEquals("instance:1", edges(g2).get(0).get("source"));
        assertEquals("监控", edges(g2).get(0).get("label"));
    }

    @Test
    void disambiguatesDuplicateSkillBasenamesByParentDir() {
        var instances = List.of(instance(1, "实例A", true, ""), instance(2, "实例B", true, ""));
        var hooks = List.of(
                hook(1, "正式", "D:\\dida\\SupplierV2\\.claude\\skills\\create-supplier", 1L, "1", true),
                hook(2, "测试", "D:\\feishu-claude-data\\create-supplier", 2L, "2", true));
        Map<String, Object> graph = LoopGraphService.build(instances, List.of(), List.of(), List.of(), hooks);
        var nodes = nodes(graph);
        assertEquals("create-supplier · skills", find(nodes, "id", "skill:D:/dida/SupplierV2/.claude/skills/create-supplier").get("label"));
        assertEquals("create-supplier · feishu-claude-data", find(nodes, "id", "skill:D:/feishu-claude-data/create-supplier").get("label"));
    }

    @Test
    void emptyInputsYieldEmptyGraphAndSecretsAreNeverExposed() {
        Map<String, Object> empty = LoopGraphService.build(List.of(), List.of(), List.of(), List.of(), List.of());
        assertTrue(nodes(empty).isEmpty());
        assertTrue(edges(empty).isEmpty());

        Map<String, Object> graph = LoopGraphService.build(
                List.of(instance(1, "实例A", true, "K1")),
                List.of(kb("K1", "供应商K", "SUPPLIER", "READY", 1L, 1)),
                List.of(), List.of(), List.of());
        String json = new Gson().toJson(graph);
        assertFalse(json.contains("TOP_SECRET"), "不得输出 app secret");
        assertFalse(json.contains("ou_secret"), "不得输出 openId");
        assertTrue(json.contains("instance:1"));
        assertTrue(json.contains("kb:K1"));
    }
}