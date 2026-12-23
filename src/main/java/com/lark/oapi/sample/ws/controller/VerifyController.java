package com.lark.oapi.sample.ws.controller;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.VerifyTask;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.service.VerifyTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

/**
 * verify 工作池 REST API（12-23-verify-verify-pool）。
 * 请求体收原始 String 用 Gson 解析、错误走 {"error": ...}——与 E2EController / AdHocController 同风格。
 */
@RestController
@RequestMapping("/api/verify")
public class VerifyController {

    private static final Logger log = LoggerFactory.getLogger(VerifyController.class);

    private final VerifyTaskService verifyTasks;
    private final BotInstanceRepository instanceRepo;

    public VerifyController(VerifyTaskService verifyTasks, BotInstanceRepository instanceRepo) {
        this.verifyTasks = verifyTasks;
        this.instanceRepo = instanceRepo;
    }

    /** 创建任务：body {kind:"GEN"|"TEST", title?, requirement, instanceId} → 创建并入队 */
    @PostMapping(value = "/tasks", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> create(@RequestBody(required = false) String rawBody) {
        try {
            if (rawBody == null || rawBody.isBlank()) return err("请求体不能为空");
            JsonObject body;
            try {
                JsonElement parsed = JsonParser.parseString(rawBody);
                if (!parsed.isJsonObject()) return err("请求体格式错误");
                body = parsed.getAsJsonObject();
            } catch (Exception e) {
                return err("请求体格式错误");
            }
            String kind = optString(body, "kind");
            String title = optString(body, "title");
            String requirement = optString(body, "requirement");
            Long instanceId = parseInstanceId(body);
            if (instanceId == null && body.has("instanceId") && !body.get("instanceId").isJsonNull()) {
                return err("绑定实例 id 格式错误");
            }
            VerifyTask task = verifyTasks.create(kind, title, requirement, instanceId);
            return ResponseEntity.ok(taskJson(task).toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.error("[Verify] 创建任务失败", e);
            return err("创建失败: " + e.getMessage());
        }
    }

    /** 任务列表（kind 可选：GEN | TEST），按 id 倒序即创建时间倒序 */
    @GetMapping(value = "/tasks", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> list(@RequestParam(value = "kind", required = false) String kind) {
        try {
            List<VerifyTask> tasks = verifyTasks.list(kind);
            JsonArray arr = new JsonArray();
            if (tasks != null) {
                for (VerifyTask t : tasks) {
                    arr.add(taskJson(t));
                }
            }
            return ResponseEntity.ok(arr.toString());
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.error("[Verify] 查询任务列表失败", e);
            return err("查询失败: " + e.getMessage());
        }
    }

    /** 任务详情；不存在 404 */
    @GetMapping(value = "/tasks/{id}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> detail(@PathVariable Long id) {
        try {
            VerifyTask t = verifyTasks.require(id);
            return ResponseEntity.ok(taskJson(t).toString());
        } catch (IllegalArgumentException e) {
            JsonObject o = new JsonObject();
            o.addProperty("error", "任务不存在");
            return ResponseEntity.status(404).body(o.toString());
        } catch (Exception e) {
            log.error("[Verify] 查询任务失败 id={}", id, e);
            return err("查询失败: " + e.getMessage());
        }
    }

    // ===== JSON 序列化 =====

    private JsonObject taskJson(VerifyTask t) {
        JsonObject o = new JsonObject();
        o.addProperty("id", t.getId());
        o.addProperty("kind", t.getKind());
        o.addProperty("title", t.getTitle());
        o.addProperty("requirement", t.getRequirement());
        o.addProperty("instanceId", t.getInstanceId());
        o.addProperty("instanceName", instanceName(t.getInstanceId()));
        o.addProperty("status", t.getStatus());
        o.addProperty("result", t.getResult());
        o.add("tools", parseTools(t.getToolsJson()));
        o.addProperty("elapsedMs", t.getElapsedMs());
        o.addProperty("createdAt", iso(t.getCreatedAt()));
        o.addProperty("startedAt", iso(t.getStartedAt()));
        o.addProperty("finishedAt", iso(t.getFinishedAt()));
        return o;
    }

    private String instanceName(Long instanceId) {
        if (instanceId == null) return "";
        try {
            return instanceRepo.findById(instanceId)
                    .map(BotInstance::getName)
                    .orElse("实例 #" + instanceId);
        } catch (Exception e) {
            return "";
        }
    }

    private static JsonArray parseTools(String toolsJson) {
        if (toolsJson == null || toolsJson.isBlank()) return new JsonArray();
        try {
            JsonElement el = JsonParser.parseString(toolsJson);
            return el != null && el.isJsonArray() ? el.getAsJsonArray() : new JsonArray();
        } catch (Exception e) {
            return new JsonArray();
        }
    }

    private static String iso(LocalDateTime t) {
        return t == null ? null : t.toString();
    }

    // ===== 解析辅助 =====

    private static String optString(JsonObject body, String key) {
        if (body == null || !body.has(key) || body.get(key).isJsonNull()) return null;
        try { return body.get(key).getAsString(); } catch (Exception e) { return null; }
    }

    private static Long parseInstanceId(JsonObject body) {
        if (body == null || !body.has("instanceId") || body.get("instanceId").isJsonNull()) return null;
        try {
            return body.get("instanceId").getAsLong();
        } catch (Exception e) {
            return null;
        }
    }

    private static ResponseEntity<String> err(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("error", msg == null ? "请求错误" : msg);
        return ResponseEntity.badRequest().body(o.toString());
    }
}