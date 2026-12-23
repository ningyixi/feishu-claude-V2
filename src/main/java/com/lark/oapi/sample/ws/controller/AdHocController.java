package com.lark.oapi.sample.ws.controller;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.config.RequestIdentity;
import com.lark.oapi.sample.ws.model.entity.AdHocChat;
import com.lark.oapi.sample.ws.service.AdHocService;
import com.lark.oapi.sample.ws.service.EmployeeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 临时需求模块 REST API（11-17-adhoc-requirement-module）。
 * 请求体统一收原始 String 用 Gson 解析、错误走 err()——与 {@link QuickProbeController} 同风格。
 * 任务是独立实体 ad_hoc_task（{@link AdHocService}），与工作台/接口建档零共用行。
 */
@RestController
public class AdHocController {

    private static final Logger log = LoggerFactory.getLogger(AdHocController.class);

    private final AdHocService adHocTasks;
    private final EmployeeService employeeService;

    public AdHocController(AdHocService adHocTasks, EmployeeService employeeService) {
        this.adHocTasks = adHocTasks;
        this.employeeService = employeeService;
    }

    /** 任务列表（默认仅未归档；instanceId 可选过滤该实例未归档需求） */
    @GetMapping(value = "/api/ad-hoc-tasks", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> list(@RequestParam(value = "instanceId", required = false) Long instanceId) {
        return ResponseEntity.ok(adHocTasks.listJson(instanceId).toString());
    }

    /** 存档列表（12-23-adhoc-archive）：已归档记录，供「读取存档」弹窗展示 */
    @GetMapping(value = "/api/ad-hoc-tasks/archived", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> archived() {
        return ResponseEntity.ok(adHocTasks.listArchivedJson().toString());
    }

    /**
     * 创建任务（11-24-adhoc-manual-stages MS1：<b>创建 = 空任务</b>，不启动任何阶段）。
     * body: {name?, instanceId, docSources?: "多行来源原文", siteCrawl?: bool}
     * docSources 兼容保留：给了就逐条登记为 STAGED（只登记，零抓取/零解析/零编译），不给就是空任务——
     * 创建后 status=DRAFT，材料解析走 /parse-materials，Wiki 编译走 /build-wiki，全部由用户显式触发。
     * siteCrawl = 「URL 按同站点递归抓取」的任务级默认值（执行时可在解析动作里覆盖），缺省 false。
     */
    @PostMapping(value = "/api/ad-hoc-tasks", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> create(@RequestBody String rawBody, jakarta.servlet.http.HttpServletRequest req) {
        try {
            JsonObject body = JsonParser.parseString(rawBody).getAsJsonObject();
            if (!body.has("instanceId") || body.get("instanceId").isJsonNull()) {
                return err("请绑定执行实例");
            }
            Long instanceId = body.get("instanceId").getAsLong();
            // 创建者与实例独占闸门：与接口建档/工作台创建同规则（admin 不能占用员工独占实例）
            Long creator = RequestIdentity.creator(req, null);
            Long creatorId = null;
            if (creator != null) {
                var emp = employeeService.requirePermission(creator, "supplier");
                creatorId = emp.getId();
            }
            employeeService.assertInstancesUsable(List.of(instanceId), creatorId);

            var task = adHocTasks.create(opt(body, "name"), instanceId, opt(body, "docSources"), bool(body, "siteCrawl"));
            return ResponseEntity.ok(adHocTasks.detail(task.getId()).toString());
        } catch (SecurityException e) {
            JsonObject fo = new JsonObject();
            fo.addProperty("error", e.getMessage());
            return ResponseEntity.status(403).body(fo.toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.error("[AdHoc] 创建失败", e);
            return err("创建失败: " + e.getMessage());
        }
    }

    /** 详情：两段状态 + Wiki 状态卡 + 知识库条目（页面 3s 轮询） */
    @GetMapping(value = "/api/ad-hoc-tasks/{id}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> detail(@PathVariable Long id) {
        try {
            return ResponseEntity.ok(adHocTasks.detail(id).toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        }
    }

    /** 归档（12-23-adhoc-archive）：记录 session/实例快照，任务从主列表移入存档列表 */
    @PostMapping(value = "/api/ad-hoc-tasks/{id}/archive", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> archive(@PathVariable Long id) {
        try {
            adHocTasks.archive(id);
            return ResponseEntity.ok(adHocTasks.detail(id).toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        }
    }

    /**
     * 读取存档（12-23-adhoc-archive）：body {instanceId}
     * 权限口径与创建一致（RequestIdentity.creator + 员工 supplier 权限 + 实例独占校验）；
     * 磁盘找不到 session / --resume 失败返回 400 + code（SESSION_EMPTY/SESSION_MISSING/SESSION_RESUME_FAILED），
     * 不修改任务。
     */
    @PostMapping(value = "/api/ad-hoc-tasks/{id}/restore", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restore(@PathVariable Long id, @RequestBody(required = false) String rawBody,
                                          jakarta.servlet.http.HttpServletRequest req) {
        try {
            JsonObject body = rawBody == null || rawBody.isBlank()
                    ? new JsonObject() : JsonParser.parseString(rawBody).getAsJsonObject();
            Long targetInstanceId = body.has("instanceId") && !body.get("instanceId").isJsonNull()
                    ? body.get("instanceId").getAsLong() : null;
            if (targetInstanceId == null) {
                return err("请选择要读取存档的实例");
            }
            // 与创建同口径：创建者权限 + 实例独占闸门
            Long creator = RequestIdentity.creator(req, null);
            Long creatorId = null;
            if (creator != null) {
                var emp = employeeService.requirePermission(creator, "supplier");
                creatorId = emp.getId();
            }
            employeeService.assertInstancesUsable(List.of(targetInstanceId), creatorId);
            adHocTasks.restore(id, targetInstanceId);
            return ResponseEntity.ok(adHocTasks.detail(id).toString());
        } catch (SecurityException e) {
            JsonObject fo = new JsonObject();
            fo.addProperty("error", e.getMessage());
            return ResponseEntity.status(403).body(fo.toString());
        } catch (AdHocService.SessionUnavailableException e) {
            JsonObject o = new JsonObject();
            o.addProperty("error", e.getMessage());
            o.addProperty("code", e.code);
            return ResponseEntity.badRequest().body(o.toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.error("[AdHoc] 读取存档失败 task={}", id, e);
            return err("读取存档失败: " + e.getMessage());
        }
    }

    /** 重试本段（仅失败/中断状态可用；入库去重 + Wiki READY 跳过 → 幂等续跑） */
    @PostMapping(value = "/api/ad-hoc-tasks/{id}/retry-stage", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> retryStage(@PathVariable Long id) {
        try {
            adHocTasks.retryStage(id);
            return ResponseEntity.ok(adHocTasks.detail(id).toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        }
    }

    /** 删除任务（清掉本模块记录：任务行 + 对话流水 + 专属 kbCode 的 KB 条目/产物文件） */
    @DeleteMapping(value = "/api/ad-hoc-tasks/{id}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> delete(@PathVariable Long id) {
        try {
            adHocTasks.delete(id);
            return ResponseEntity.ok("{\"ok\":true}");
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        }
    }

    /** 对话框：向绑定实例主会话吩咐一句（异步，回复随会话轮次落库；与飞书私聊同 session） */
    @PostMapping(value = "/api/ad-hoc-tasks/{id}/chat", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> chat(@PathVariable Long id, @RequestBody String rawBody) {
        try {
            JsonObject body = JsonParser.parseString(rawBody).getAsJsonObject();
            adHocTasks.ask(id, opt(body, "question"));
            return ResponseEntity.ok("{\"ok\":true}");
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        }
    }

    /**
     * 追加材料（11-23-adhoc-append-sources S1/S2 → 11-24-adhoc-manual-stages MS2 改为"只登记"）：
     * 文档来源（多行）/ 聊天记录 / 笔记双框任意组合。
     * body: {docSources?, chat?, chatTitle?, noteTitle?, noteSummary?, noteRaw?}
     * 文档来源只登记为 STAGED（零抓取/零解析/零编译）；<b>不再自动排队重编译</b>（wikiRebuildQueued 恒 false），
     * 解析与编译分别走 /parse-materials 与 /build-wiki。去重语义不变（AC6：连点不产生重复条目）。
     * S4 闸门：与创建同口径——创建者权限 + 绑定实例独占校验（admin 不能占用员工独占实例）。
     */
    @PostMapping(value = "/api/ad-hoc-tasks/{id}/append-sources", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> appendSources(@PathVariable Long id, @RequestBody String rawBody,
                                                jakarta.servlet.http.HttpServletRequest req) {
        try {
            JsonObject body = JsonParser.parseString(rawBody).getAsJsonObject();
            var task = adHocTasks.require(id);
            Long creator = RequestIdentity.creator(req, null);
            Long creatorId = null;
            if (creator != null) {
                var emp = employeeService.requirePermission(creator, "supplier");
                creatorId = emp.getId();
            }
            if (task.getInstanceId() != null) {
                employeeService.assertInstancesUsable(List.of(task.getInstanceId()), creatorId);
            }
            JsonObject out = adHocTasks.appendSources(id,
                    strOrNull(body, "docSources"), strOrNull(body, "chat"), strOrNull(body, "chatTitle"),
                    strOrNull(body, "noteTitle"), strOrNull(body, "noteSummary"), strOrNull(body, "noteRaw"));
            return ResponseEntity.ok(out.toString());
        } catch (SecurityException e) {
            JsonObject fo = new JsonObject();
            fo.addProperty("error", e.getMessage());
            return ResponseEntity.status(403).body(fo.toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.error("[AdHoc] 追加材料失败 task={}", id, e);
            return err("追加失败: " + e.getMessage());
        }
    }

    /**
     * 手动动作①（MS3）：解析 / 抓取所选材料。body: {entryIds?: [long…], site?: bool}
     * entryIds 缺省/为空 = 全部「未执行 + 失败」条目；site 非 null 时对 URL 材料<b>执行时</b>决定
     * 单页（false）/ 同站点 BFS 递归（true，≤200 页）——BFS 的选择从"添加时"挪到这里。
     * 单条「重试」也走本接口（entryIds 只含该条；断言面上其他条目 reparse/crawl 与 build 调用次数为 0）。
     * 本接口不含任何 Wiki 编译；闸门与追加材料同口径（创建者权限 + 实例独占校验）。
     */
    @PostMapping(value = "/api/ad-hoc-tasks/{id}/parse-materials", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> parseMaterials(@PathVariable Long id, @RequestBody(required = false) String rawBody,
                                                 jakarta.servlet.http.HttpServletRequest req) {
        try {
            JsonObject body = rawBody == null || rawBody.isBlank()
                    ? new JsonObject() : JsonParser.parseString(rawBody).getAsJsonObject();
            var task = adHocTasks.require(id);
            Long creator = RequestIdentity.creator(req, null);
            Long creatorId = null;
            if (creator != null) {
                var emp = employeeService.requirePermission(creator, "supplier");
                creatorId = emp.getId();
            }
            if (task.getInstanceId() != null) {
                employeeService.assertInstancesUsable(List.of(task.getInstanceId()), creatorId);
            }
            List<Long> entryIds = new java.util.ArrayList<>();
            if (body.has("entryIds") && body.get("entryIds").isJsonArray()) {
                for (var el : body.getAsJsonArray("entryIds")) entryIds.add(el.getAsLong());
            }
            Boolean site = body.has("site") && body.get("site").isJsonPrimitive() ? body.get("site").getAsBoolean() : null;
            JsonObject out = adHocTasks.parseMaterials(id, entryIds, site);
            return ResponseEntity.ok(out.toString());
        } catch (SecurityException e) {
            JsonObject fo = new JsonObject();
            fo.addProperty("error", e.getMessage());
            return ResponseEntity.status(403).body(fo.toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.error("[AdHoc] 解析材料失败 task={}", id, e);
            return err("解析失败: " + e.getMessage());
        }
    }

    /**
     * 手动动作②（MS4/MS8.4）：编译 LLM Wiki。body: {skipFailed?: bool}
     * 存在未解析（STAGED/进行中）材料 → 400 拒绝并<b>点名</b>（code=NOT_PARSED，无跳过选项）；
     * 存在 FAILED 材料 → 默认 400 拦住并点名+铺原始失败原因（code=HAS_FAILED）；
     * 仅当用户显式勾选 skipFailed=true 才跳过失败项编译，且"本版缺 N 项材料"永久记录（wikiMissing）。
     * 全部就绪 → 真的 build 一次（复用既有 WIKI 段机制，含卡点判定），编译期间 status=WIKI，成功后 READY。
     */
    @PostMapping(value = "/api/ad-hoc-tasks/{id}/build-wiki", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> buildWiki(@PathVariable Long id, @RequestBody(required = false) String rawBody,
                                            jakarta.servlet.http.HttpServletRequest req) {
        try {
            JsonObject body = rawBody == null || rawBody.isBlank()
                    ? new JsonObject() : JsonParser.parseString(rawBody).getAsJsonObject();
            var task = adHocTasks.require(id);
            Long creator = RequestIdentity.creator(req, null);
            Long creatorId = null;
            if (creator != null) {
                var emp = employeeService.requirePermission(creator, "supplier");
                creatorId = emp.getId();
            }
            if (task.getInstanceId() != null) {
                employeeService.assertInstancesUsable(List.of(task.getInstanceId()), creatorId);
            }
            boolean skipFailed = body.has("skipFailed") && body.get("skipFailed").isJsonPrimitive()
                    && body.get("skipFailed").getAsBoolean();
            adHocTasks.buildWiki(id, skipFailed);
            return ResponseEntity.ok(adHocTasks.detail(id).toString());
        } catch (SecurityException e) {
            JsonObject fo = new JsonObject();
            fo.addProperty("error", e.getMessage());
            return ResponseEntity.status(403).body(fo.toString());
        } catch (AdHocService.BuildBlockedException e) {
            // 拦截必须结构化点名（MS4/MS8.4）：前端把 blocked 清单铺在拦截卡上，按 code 决定是否给"显式跳过"勾选
            JsonObject o = new JsonObject();
            o.addProperty("error", e.getMessage());
            o.addProperty("code", e.kind);
            o.add("blocked", e.blocked);
            return ResponseEntity.badRequest().body(o.toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.error("[AdHoc] 编译 Wiki 失败 task={}", id, e);
            return err("编译失败: " + e.getMessage());
        }
    }

    /** 对话历史（Jackson 直出实体列表，前端 2.5s 轮询） */
    @GetMapping("/api/ad-hoc-tasks/{id}/chat")
    public List<AdHocChat> chatHistory(@PathVariable Long id) {
        return adHocTasks.chatHistory(id);
    }

    private static String opt(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    /** 追加材料用：缺 key / null → 返回 null（区别于空串——服务层据此判定"用户没填这一项"） */
    private static String strOrNull(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }

    /** 布尔开关（siteCrawl）：缺 key / null / 非布尔 → false（与勾选框未勾等价，保守走单页语义） */
    private static boolean bool(JsonObject o, String key) {
        try {
            return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private ResponseEntity<String> err(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("error", msg != null ? msg : "请求无效");
        return ResponseEntity.badRequest().body(o.toString());
    }
}
