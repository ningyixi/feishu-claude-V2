package com.lark.oapi.sample.ws.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.service.FeishuBotService;
import com.lark.oapi.sample.ws.service.LarkUserSend;
import com.lark.oapi.sample.ws.service.RouterDispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Router 配置（12-09-router）：单一「公共 AI 入口」机器人档案的读写。
 * 物理上是 BotInstance 中 router_mode=true 的行——WS 连接、Claude 执行、状态徽章全部
 * 复用既有实例链路；实例管理列表已过滤该行，本页是唯一编辑入口（upsert，恒一行）。
 */
@RestController
@RequestMapping("/api/router")
public class RouterController {

    private static final Logger log = LoggerFactory.getLogger(RouterController.class);

    private final BotInstanceRepository instances;
    private final FeishuBotService feishuBotService;
    private final com.lark.oapi.sample.ws.service.RouterDmPoller dmPoller;

    private final RouterDispatchService dispatch;

    private final com.lark.oapi.sample.ws.repository.RouterQaLogRepository qaLogs;

    public RouterController(BotInstanceRepository instances, FeishuBotService feishuBotService,
                            com.lark.oapi.sample.ws.service.RouterDmPoller dmPoller, RouterDispatchService dispatch,
                            com.lark.oapi.sample.ws.repository.RouterQaLogRepository qaLogs) {
        this.instances = instances;
        this.feishuBotService = feishuBotService;
        this.dmPoller = dmPoller;
        this.dispatch = dispatch;
        this.qaLogs = qaLogs;
    }

    private BotInstance current() {
        return instances.findAll().stream().filter(BotInstance::isRouterMode)
                .max(Comparator.comparing(BotInstance::getId)).orElse(null);
    }

    @GetMapping
    public Map<String, Object> get() {
        Map<String, Object> out = new LinkedHashMap<>();
        BotInstance r = current();
        out.put("exists", r != null);
        out.put("targetOptions", dispatch.options());
        out.put("routerTargets", r == null ? "" : r.getRouterTargets());
        if (r == null) {
            out.put("feishuAppId", "");
            out.put("feishuAppSecret", "");
            out.put("routerOwnerOpenId", "");
            out.put("routerAllChatIds", "");
            out.put("workingDir", "");
            out.put("claudeModel", "");
            out.put("sandboxLevel", 0);
            out.put("enabled", false);
            out.put("dmPoll", dmPoller.status());
            return out;
        }
        out.put("id", r.getId());
        out.put("feishuAppId", r.getFeishuAppId());
        String sec = r.getFeishuAppSecret();
        out.put("feishuAppSecret", sec != null && sec.length() > 4 ? sec.substring(0, 4) + "****" : "");
        out.put("routerOwnerOpenId", r.getRouterOwnerOpenId());
        out.put("routerAllChatIds", r.getRouterAllChatIds());
        out.put("workingDir", r.getClaudeWorkingDir() == null || r.getClaudeWorkingDir().isBlank() ? r.getShellWorkingDir() : r.getClaudeWorkingDir());
        out.put("claudeModel", r.getClaudeModel());
        out.put("sandboxLevel", r.getSandboxLevel());
        out.put("enabled", r.isEnabled());
        out.put("dmPoll", dmPoller.status());   // 12-09 私聊轮询运行态（lastError 即卡点可见性）
        return out;
    }

    @PutMapping
    public ResponseEntity<?> upsert(@RequestBody String rawBody) {
        JsonObject b;
        try { b = JsonParser.parseString(rawBody).getAsJsonObject(); }
        catch (Exception e) { return err("请求体不是合法 JSON"); }
        String appId = str(b, "feishuAppId");
        String secret = str(b, "feishuAppSecret");
        String owner = str(b, "routerOwnerOpenId");
        if (appId.isEmpty() || appId.length() > 64) return err("feishuAppId 必填（cli_ 开头，≤64 字符）");
        if (!owner.matches("ou_[A-Za-z0-9]{8,64}")) return err("routerOwnerOpenId 需为 ou_ 开头的有效 open_id——这就是群里要 @ 的账号");
        BotInstance r = current();
        boolean isNew = r == null;
        if (isNew) {
            r = new BotInstance();
            r.setName("Router");
            r.setRouterMode(true);
        }
        if (b.has("routerTargets")) {
            JsonElement value = b.get("routerTargets");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                return badTarget("转发目标配置必须是文本");
            }
            String config = value.getAsString().strip();
            if (!config.equals(r.getRouterTargets())) {
                try { dispatch.validateTargets(config); }
                catch (IllegalArgumentException e) { return badTarget(e.getMessage()); }
                r.setRouterTargets(config);
            }
        }
        r.setFeishuAppId(appId);
        // 掩码回传=不改动（与实例编辑同款语义）；新建时 secret 必须给真值
        if (!secret.isEmpty() && !secret.contains("****")) r.setFeishuAppSecret(secret);
        if (isNew && (r.getFeishuAppSecret() == null || r.getFeishuAppSecret().isBlank()))
            return err("新建 Router 必须填写 feishuAppSecret");
        r.setRouterOwnerOpenId(owner);
        // 群轮询白名单（12-11/12-12 语义）：仅 oc_ 开头合法逗号拼接；名单内群里 @yixi 才代答，@所有人 一律不回
        java.util.List<String> allIds = new java.util.ArrayList<>();
        for (String c : str(b, "routerAllChatIds").split(",")) {
            String v = c.trim();
            if (v.matches("oc_[A-Za-z0-9]{4,64}") && !allIds.contains(v)) allIds.add(v);
        }
        r.setRouterAllChatIds(String.join(",", allIds));
        // Router 的 authorizedOpenId 就是yixi——p2p 调试时也只有yixi能指挥
        r.setAuthorizedOpenId(owner);
        String dir = str(b, "workingDir");
        r.setClaudeWorkingDir(dir);
        r.setShellWorkingDir(dir);
        r.setClaudeModel(str(b, "claudeModel"));
        int level = b.has("sandboxLevel") && b.get("sandboxLevel").isJsonPrimitive() ? b.get("sandboxLevel").getAsInt() : 0;
        if (level < 0 || level > 2) level = 0;
        r.setSandboxLevel(level);
        r.setEnabled(b.has("enabled") && b.get("enabled").isJsonPrimitive() ? b.get("enabled").getAsBoolean() : true);
        instances.save(r);
        // 连接热切换：启用→(重)连；停用→断开，群里的 @ 即刻不再代答
        try {
            if (r.isEnabled()) feishuBotService.connectInstance(r);
            else feishuBotService.disconnectInstance(r.getId());
        } catch (Exception e) {
            log.warn("[Router] 连接切换失败（配置已存）: {}", e.getMessage());
        }
        log.info("[Router] 配置已{}: id={}, appId={}, owner={}", isNew ? "创建" : "更新", r.getId(), appId, owner);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", r.getId());
        return ResponseEntity.ok(out);
    }

    @PostMapping("/a2a-check")
    public ResponseEntity<Map<String, Object>> checkA2a(@RequestBody(required = false) JsonNode body) {
        JsonNode id = body == null ? null : body.get("targetId");
        if (id == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "brief", "请选择有效的实例 ID"));
        }
        boolean ok = dispatch.checkA2a(id.longValue());
        return ResponseEntity.ok(Map.of("ok", ok, "brief", ok
                ? "本地 A2A 协议往返成功。未调用模型、发送飞书消息或修改启用状态。"
                : "本地 A2A 检测失败，请确认目标实例仍存在且不是 Router。"));
    }

    /** 连通性自检：以yixi账号给自己发一条测试消息（验证 lark-cli 用户身份链路，不经 Claude） */
    @PostMapping("/test-message")
    public ResponseEntity<?> testMessage() {
        BotInstance r = current();
        if (r == null) return err("尚未配置 Router");
        // open_id 按应用隔离：配置的 owner 是「机器人应用域」的 id，拿它经 lark-cli 应用发必被
        // cross app 拒（12-09 现网）。自测目标=auth status 自动发现的 cli 域 open_id（发给自己）。
        String self = com.lark.oapi.sample.ws.service.LarkUserSend.authUserOpenId();
        if (self == null) return ResponseEntity.ok(Map.of("ok", false, "brief",
                "⏸ lark-cli 用户身份未登录或已过期：在服务器执行 `lark-cli auth login` 后重试"));
        LarkUserSend.Result res = LarkUserSend.sendText(self, "✅ Router 私聊链路正常——本条以你的账号发送（ai自动回复）");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", res.ok());
        out.put("brief", res.brief());
        out.put("authOpenId", self);
        return ResponseEntity.ok(out);
    }

    /**
     * 模拟"别人发我 /ai"（12-09）：没有第二个真人账号时验证完整代答链——
     * 问题直接进 Claude，答案以你的账号发到你自己私聊（带🧪模拟标注）。同步执行，复杂问题可能转一两分钟。
     */
    @PostMapping("/simulate")
    public ResponseEntity<?> simulate(@RequestBody String rawBody) {
        String q;
        try { q = JsonParser.parseString(rawBody).getAsJsonObject().get("text").getAsString(); }
        catch (Exception e) { return err("body 需为 {\"text\":\"模拟提问\"}"); }
        try {
            String answer = dmPoller.simulate(q);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("answer", answer);
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            return ResponseEntity.ok(Map.of("ok", false, "brief", String.valueOf(e.getMessage())));
        }
    }

    private ResponseEntity<Map<String, String>> badTarget(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", message));
    }

    /** 12-10 问答账：最近 200 条，新→旧 */
    @GetMapping("/qa")
    public java.util.List<Map<String, Object>> qa() {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (var r : qaLogs.findTop200ByOrderByIdDesc()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("createdAt", String.valueOf(r.getCreatedAt()));
            m.put("channel", r.getChannel());
            m.put("sender", r.getSender());
            m.put("question", r.getQuestion());
            m.put("answer", r.getAnswer());
            m.put("targetName", r.getTargetName());
            m.put("answered", r.isAnswered());
            m.put("sendError", r.getSendError());
            out.add(m);
        }
        return out;
    }

    @DeleteMapping("/qa")
    public Map<String, Object> clearQa() {
        qaLogs.deleteAll();
        return Map.of("ok", true);
    }

    private ResponseEntity<String> err(String msg) {
        return ResponseEntity.status(400).body("{\"error\":\"" + msg.replace("\"", "'") + "\"}");
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString().trim() : "";
    }
}
