package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Router 私聊代答轮询（12-09-router 追加需求）：别人私聊 yixi 时不会经过任何机器人——
 * 唯一可行通道是后端以 <b>yixi 的 user 身份</b>（lark-cli token）轮询他的 p2p 会话，
 * 发现以 "/ai" 开头的新提问 → Claude 代答 → 仍以 yixi 账号引用回复，尾缀"（ai自动回复）"。
 *
 * <p>关键取舍（写死在语义里）：
 * <ul>
 *   <li><b>至多一次</b>：处理前先记 seen（LRU 2000），发送失败不重试——DM 会话机器人进不去，
 *       没有兜底通道，宁可缺答绝不双发骚扰；</li>
 *   <li><b>首扫种子化</b>：会话第一次被看见时只登记存量消息不处理——重启/新会话不会考古回话；</li>
 *   <li>线程=BlockingIoThreads 平台守护线程（12-01 载体钉死教训）；</li>
 *   <li>lark-cli 登录失效→lastError 快照展示在 Router 页（卡点），每轮自动重试，恢复即续。</li>
 * </ul>
 */
@Service
public class RouterDmPoller {

    private static final Logger log = LoggerFactory.getLogger(RouterDmPoller.class);
    static final int CHATS_PER_ROUND = 8;
    static final long FRESH_MINUTES = 10;
    static final long POLL_INTERVAL_MS = 10_000;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final BotInstanceRepository instances;
    private final ClaudeCodeService claude;

    /** CLI 接缝：单测替换；生产=node 直调 lark-cli（argv 纯函数见 chatListArgs/messagesArgs） */
    java.util.function.BiFunction<List<String>, Integer, String> cli = (args, timeoutSec) -> {
        try {
            LarkUserSend.CliResult r = LarkUserSend.run(args, timeoutSec);
            return r.stdout().isBlank() ? r.stderr() : r.stdout();
        } catch (Exception e) { return ""; }
    };

    /** 回复接缝：单测绝不能真发消息 */
    java.util.function.BiFunction<String, String, LarkUserSend.Result> replyFn = LarkUserSend::replyMarkdown;

    private final LinkedHashMap<String, Boolean> seen = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 2000; }
    };
    private volatile String lastError = "";
    private volatile String lastPollAt = "";
    private volatile String lastSelf = "";   // lark-cli 域自动发现的 open_id（页面展示消歧义）
    private volatile int processedTotal = 0;
    private volatile boolean running = false;

    public RouterDmPoller(BotInstanceRepository instances, ClaudeCodeService claude) {
        this.instances = instances;
        this.claude = claude;
    }

    // ===== 纯函数（单测钉死） =====

    public record DmAsk(String chatId, String msgId, String senderOpenId, String query) {}

    static List<String> chatListArgs() {
        return List.of("im", "+chat-list", "--types=p2p", "--as", "user", "--format", "json");
    }

    static List<String> messagesArgs(String chatId) {
        return List.of("im", "+chat-messages-list", "--chat-id", chatId, "--order", "desc", "--as", "user", "--format", "json");
    }

    /** 只Watch人与人之间的 p2p（bot 私聊不代答） */
    static List<String> parseUserChatIds(String chatsJson) {
        List<String> out = new ArrayList<>();
        try {
            JsonArray chats = JsonParser.parseString(chatsJson).getAsJsonObject().getAsJsonObject("data").getAsJsonArray("chats");
            for (JsonElement el : chats) {
                JsonObject c = el.getAsJsonObject();
                if (!"user".equals(s(c, "p2p_target_type"))) continue;
                String id = s(c, "chat_id");
                if (id.startsWith("oc_")) out.add(id);
            }
        } catch (Exception ignored) {}
        return out;
    }

    /**
     * 从会话消息 JSON 里提取"该代答的新提问"：text 消息、未删除、发送方是他人(open_id 且非 yixi)、
     * 正文以 "/ai" 开头（剥前缀；query 可为空串=只打了口令，回用法提示）。
     * 不做 seen/新鲜度过滤（那是轮询器状态），本函数保持无状态可测。
     */
    static List<DmAsk> parseAiRequests(String chatId, String messagesJson, String ownerOpenId) {
        return parseAiRequests(chatId, messagesJson, ownerOpenId, new ArrayList<>());
    }

    /** selfAiHits 收集"主人自己发的/ai"消息 id（调用侧记日志用，防误测时无线索） */
    static List<DmAsk> parseAiRequests(String chatId, String messagesJson, String ownerOpenId, List<String> selfAiHits) {
        List<DmAsk> out = new ArrayList<>();
        try {
            JsonElement ms = JsonParser.parseString(messagesJson).getAsJsonObject().getAsJsonObject("data").get("messages");
            if (ms == null || !ms.isJsonArray()) return out;
            for (JsonElement el : ms.getAsJsonArray()) {
                JsonObject m = el.getAsJsonObject();
                if (m.has("deleted") && m.get("deleted").isJsonPrimitive() && m.get("deleted").getAsBoolean()) continue;
                if (!"text".equals(s(m, "msg_type"))) continue;
                JsonObject sender = m.has("sender") && m.get("sender").isJsonObject() ? m.getAsJsonObject("sender") : null;
                String sid = sender == null ? "" : s(sender, "id");
                if (!sid.startsWith("ou_") || sid.equals(ownerOpenId)) continue;
                if (!"open_id".equals(sender.has("id_type") && sender.get("id_type").isJsonPrimitive()
                        ? sender.get("id_type").getAsString() : "open_id")) continue;
                String msgId = s(m, "message_id");
                if (!msgId.startsWith("om_")) continue;
                String body = extractText(s(m, "content"));
                if (body == null) continue;
                String t = body.strip();
                if (!t.startsWith("/ai")) continue;
                if (sid.equals(ownerOpenId)) selfAiHits.add(msgId);   // 自己发来的/ai：排除是设计，但要留痕可查
                String q = t.substring(3).strip();
                out.add(new DmAsk(chatId, msgId, sid, q));
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** content 可能是 JSON {"text":"…"} 或已渲染字符串，两种都吃 */
    static String extractText(String content) {
        if (content == null || content.isBlank()) return null;
        try {
            JsonObject o = JsonParser.parseString(content).getAsJsonObject();
            if (o.has("text") && o.get("text").isJsonPrimitive()) return o.get("text").getAsString();
        } catch (Exception ignored) {}
        return content;
    }

    private static String s(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    /** 新鲜度：create_time(分钟精度,本机时区) 距今 ≤ FRESH_MINUTES；解析失败按陈旧处理（宁缺毋滥） */
    static boolean isFresh(String createTime) {
        try { return LocalDateTime.parse(createTime.strip(), TS).isAfter(LocalDateTime.now().minusMinutes(FRESH_MINUTES)); }
        catch (Exception e) { return false; }
    }

    // ===== 轮询主体 =====

    /** 轮询接缝：单测替换；生产=读 lark-cli auth status 的用户身份 open_id（cli 应用作用域） */
    java.util.function.Supplier<String> larkSelfId = LarkUserSend::authUserOpenId;

    /** 一轮扫描，返回本轮代答条数。任何异常吞掉记 lastError（下轮自然重试）。 */
    int pollOnce() {
        BotInstance router = currentRouter();
        if (router == null || !router.isEnabled()) return 0;
        // 私聊轮询全程走 lark-cli 用户身份 → 消息发送者 open_id 是 cli 应用作用域，
        // 排除"自己"必须用 authUserOpenId（cli 域），不能用配置里的 routerOwnerOpenId（bot 域）
        // ——两域 open_id 不同，12-09 现网 "open_id cross app" 教训。
        String self = larkSelfId.get();
        if (self == null || self.isBlank()) { lastError = "lark-cli 用户身份不可用（auth status 无 open_id）"; return 0; }
        lastSelf = self;
        int handled = 0;
        try {
            List<String> chatIds = parseUserChatIds(cli.apply(chatListArgs(), 30));
            int sent = 0;
            for (String chatId : chatIds) {
                if (sent >= CHATS_PER_ROUND) break;
                sent++;
                String json = cli.apply(messagesArgs(chatId), 30);
                List<String> selfAi = new ArrayList<>();
                List<DmAsk> asks = parseAiRequests(chatId, json, self, selfAi);
                for (String mid : selfAi)
                    log.info("[RouterDm] 跳过自测消息（发送者是你本人，防回声是设计；测\"别人\"请用🧪模拟或第二账号）: {}", mid);
                if (!seen.containsKey("chat-seeded:" + chatId)) {
                    seen.put("chat-seeded:" + chatId, true);
                    for (DmAsk a : asks) seen.put(a.msgId(), true);   // 首扫：只登记不回答（不考古、重启不双发）
                    continue;
                }
                for (DmAsk a : asks) {
                    if (seen.containsKey(a.msgId())) continue;
                    seen.put(a.msgId(), true);                        // 处理前登记=至多一次（失败也不重发）
                    if (!isFreshTime(json, a)) continue;              // 迟到旧消息不回话
                    handleAsk(router, a);
                    handled++;
                }
            }
            lastError = "";
            lastPollAt = LocalDateTime.now().toString();
        } catch (Exception e) {
            lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("[RouterDm] 轮询异常（下轮重试）: {}", lastError);
        }
        return handled;
    }

    /** DmAsk 本身不带时间戳；从原始 JSON 里按 msgId 找 create_time 判新鲜（找不到按新鲜放行——
     *  首扫种子化已挡住历史消息，这里的漏网窗口影响极小） */
    private boolean isFreshTime(String messagesJson, DmAsk a) {
        try {
            for (JsonElement el : JsonParser.parseString(messagesJson).getAsJsonObject()
                    .getAsJsonObject("data").getAsJsonArray("messages")) {
                JsonObject m = el.getAsJsonObject();
                if (a.msgId().equals(s(m, "message_id"))) return isFresh(s(m, "create_time"));
            }
        } catch (Exception ignored) {}
        return true;
    }

    private void handleAsk(BotInstance router, DmAsk a) {
        String dir = router.getClaudeWorkingDir().isBlank() ? router.getShellWorkingDir() : router.getClaudeWorkingDir();
        String model = router.getClaudeModel();
        if (a.query().isEmpty()) {
            LarkUserSend.Result r = replyFn.apply(a.msgId(), "在 /ai 后面带上你想问的内容就行～\n\n（ai自动回复）");
            if (!r.ok()) lastError = "用法提示发送失败: " + r.brief();
            return;
        }
        String prompt = "〔Router 私聊代答〕有人私聊 yixi 用 /ai 提问，请以 yixi 的身份与口吻代答，"
                + "内容自包含、口语化，直接可发送。\n问题：" + a.query();
        try {
            String reply = claude.chatInLane("router-dm-" + a.senderOpenId(), router.getId(), prompt,
                    dir, model, TurnListener.NOOP);
            String body = (reply == null || reply.isBlank() ? "这条我暂时答不上来，等 yixi 本人看下～" : reply.strip()) + "\n\n（ai自动回复）";
            LarkUserSend.Result r = replyFn.apply(a.msgId(), body);
            if (!r.ok()) {
                lastError = "代答发送失败(" + a.msgId() + "): " + r.brief();
                log.warn("[RouterDm] {}", lastError);
                return;
            }
            processedTotal++;
            log.info("[RouterDm] 已代答: 提问者={}, 问题60字={}, 答{}字", a.senderOpenId(),
                    a.query().substring(0, Math.min(60, a.query().length())), body.length());
        } catch (Exception e) {
            lastError = "代答异常(" + a.msgId() + "): " + e.getMessage();
            log.warn("[RouterDm] {}", lastError);
        }
    }

    /**
     * 模拟代答（12-09 "找不到别人"调试）：跳过消息发现环节，用给定问题走完整代答链
     * （Claude 执行 → 格式化后缀 → 以用户身份发到 yixi 自己的私聊，带【模拟】标注防混淆）。
     * 返回最终正文；失败抛 IllegalStateException。
     */
    public String simulate(String question) {
        BotInstance router = currentRouter();
        if (router == null) throw new IllegalStateException("尚未配置 Router");
        if (question == null || question.isBlank()) throw new IllegalStateException("问题不能为空");
        String dir = router.getClaudeWorkingDir().isBlank() ? router.getShellWorkingDir() : router.getClaudeWorkingDir();
        String prompt = "〔Router 代答模拟调试〕以下是模拟\"别人私聊 yixi 发来的 /ai 提问\"，"
                + "请以 yixi 的身份与口吻正常作答，内容自包含。\n问题：" + question.strip();
        String reply = claude.chatInLane("router-simulate", router.getId(), prompt,
                dir, router.getClaudeModel(), TurnListener.NOOP);
        String body = "🧪【模拟提问】" + question.strip() + "\n\n"
                + (reply == null || reply.isBlank() ? "（本轮无回复）" : reply.strip()) + "\n\n（ai自动回复）";
        String self = larkSelfId.get();
        if (self != null && !self.isBlank()) {
            LarkUserSend.Result r = LarkUserSend.sendText(self, body);
            if (!r.ok()) throw new IllegalStateException("模拟答案已生成但发送失败: " + r.brief());
        } else {
            throw new IllegalStateException("模拟答案已生成，但 lark-cli 用户身份不可用，无法送达私聊");
        }
        processedTotal++;
        log.info("[RouterDm] 模拟代答完成（{}字）", body.length());
        return body;
    }

    BotInstance currentRouter() {
        return instances.findAll().stream().filter(BotInstance::isRouterMode)
                .max(Comparator.comparing(BotInstance::getId)).orElse(null);
    }

    @jakarta.annotation.PostConstruct
    void start() {
        running = true;
        Thread t = BlockingIoThreads.start("router-dm-poller", () -> {
            while (running) {
                try { Thread.sleep(POLL_INTERVAL_MS); pollOnce(); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                catch (Exception e) { log.warn("[RouterDm] 循环异常续跑: {}", e.getMessage()); }
            }
        });
        log.info("[RouterDm] 私聊轮询线程已启动: {}", t.getName());
    }

    /** Router 页展示的运行态 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("lastPollAt", lastPollAt);
        m.put("lastError", lastError);
        m.put("processedTotal", processedTotal);
        m.put("seenCount", seen.size());
        m.put("authOpenId", lastSelf);
        return m;
    }

    // 测试可见
    void stopForTest() { running = false; }
}
