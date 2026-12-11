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

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Router 私聊代答轮询（12-09-router 追加需求）：别人私聊 yixi 时不会经过任何机器人——
 * 唯一可行通道是后端以 <b>yixi 的 user 身份</b>（lark-cli token）轮询他的 p2p 会话，
 * 发现以 "/ai" 开头的新提问 → Claude 代答 → 仍以 yixi 账号引用回复，尾缀"（ai自动回复）"。
 *
 * 以启动时间和滚动窗口限制历史读取。消息 id 在排队时登记，发送失败后不自动重发。
 * 扫描与代答分线程，模型生成期间仍可发现新私聊。
 */
@Service
public class RouterDmPoller {

    private static final Logger log = LoggerFactory.getLogger(RouterDmPoller.class);
    static final int CHATS_PER_ROUND = 8;
    static final long FRESH_MINUTES = 10;
    static final long POLL_INTERVAL_MS = 10_000;
    private static final int ACTIVE_CHAT_SLOTS = CHATS_PER_ROUND / 2;

    private final BotInstanceRepository instances;
    private final RouterDispatchService dispatch;
    private final Clock clock;
    private Instant scanStart;
    private int chatOffset;
    private final ThreadPoolExecutor replyWorker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofPlatform().daemon(true).name("router-dm-reply").factory());
    Executor replies = replyWorker;

    /** CLI 接缝：单测替换；生产复用 lark-cli 进程执行器。 */
    @FunctionalInterface
    interface Cli {
        LarkUserSend.CliResult run(List<String> args, int timeoutSec) throws IOException;
    }

    Cli cli = LarkUserSend::run;

    /** 回复接缝：单测绝不能真发消息 */
    java.util.function.BiFunction<String, String, LarkUserSend.Result> replyFn = LarkUserSend::replyMarkdown;

    /** 占位秒回接缝（12-10）：best-effort 独立通道，不参与重试/送达判定 */
    java.util.function.BiFunction<String, String, LarkUserSend.Result> ackFn = LarkUserSend::replyMarkdown;

    /** 图片下载接缝（12-11 多模态）：msgId+img_key → 本地绝对路径；单测替换 */
    TriFunction imgDl = LarkUserSend::downloadMessageImage;

    @FunctionalInterface
    interface TriFunction {
        String apply(String messageId, String fileKey) throws java.io.IOException;
    }

    private final LinkedHashMap<String, Boolean> seen = new LinkedHashMap<>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 2000; }
    };
    private volatile String scanError = "";
    private volatile String replyError = "";
    private volatile String lastPollAt = "";
    private volatile String lastSelf = "";   // lark-cli 域自动发现的 open_id（页面展示消歧义）
    private final AtomicInteger processedTotal = new AtomicInteger();
    private Thread pollThread;
    private volatile boolean running = false;

    @org.springframework.beans.factory.annotation.Autowired
    public RouterDmPoller(BotInstanceRepository instances, RouterDispatchService dispatch) {
        this(instances, dispatch, Clock.systemUTC());
    }

    RouterDmPoller(BotInstanceRepository instances, RouterDispatchService dispatch, Clock clock) {
        this.instances = instances;
        this.dispatch = dispatch;
        this.clock = clock;
        this.scanStart = clock.instant();
    }

    // ===== 纯函数（单测钉死） =====

    public record DmAsk(String chatId, String msgId, String senderOpenId, String query, boolean group, List<String> imgKeys) {
        DmAsk(String chatId, String msgId, String senderOpenId, String query) { this(chatId, msgId, senderOpenId, query, false, List.of()); }
        DmAsk(String chatId, String msgId, String senderOpenId, String query, boolean group) { this(chatId, msgId, senderOpenId, query, group, List.of()); }
    }

    /** post(富文本)渲染串里的图片内联标记 */
    static final java.util.regex.Pattern POST_IMG = java.util.regex.Pattern.compile("!\\[[^\\]]*\\]\\((img_[A-Za-z0-9_.-]+)\\)");

    static List<String> chatListArgs() {
        return List.of("im", "+chat-list", "--types=p2p", "--sort", "active_time", "--page-size", "100",
                "--page-all", "--as", "user", "--format", "json");
    }

    static List<String> messagesArgs(String chatId, Instant since) {
        return List.of("im", "+chat-messages-list", "--chat-id", chatId, "--start", since.toString(),
                "--order", "asc", "--page-all", "--no-reactions", "--as", "user", "--format", "json");
    }

    static List<String> parseUserChatIds(JsonArray chats) {
        List<String> out = new ArrayList<>();
        for (JsonElement el : chats) {
            if (!el.isJsonObject()) continue;
            JsonObject chat = el.getAsJsonObject();
            String id = s(chat, "chat_id");
            if ("user".equals(s(chat, "p2p_target_type")) && id.startsWith("oc_")) out.add(id);
        }
        return out.stream().distinct().toList();
    }

    static List<DmAsk> parseAiRequests(String chatId, JsonArray messages, String self) {
        List<DmAsk> out = new ArrayList<>();
        for (JsonElement el : messages) {
            if (!el.isJsonObject()) continue;
            JsonObject message = el.getAsJsonObject();
            if ("true".equals(s(message, "deleted"))) continue;
            String mtype = s(message, "msg_type");
            if (!mtype.equals("text") && !mtype.equals("post")) continue;   // 12-11 post=富文本(文字+图)
            if (!(message.get("sender") instanceof JsonObject sender)) continue;
            String senderId = s(sender, "id");
            if (!senderId.startsWith("ou_") || senderId.equals(self) || !"open_id".equals(s(sender, "id_type"))
                    || "app".equals(s(sender, "sender_type")) || "true".equals(s(sender, "is_agent"))) continue;
            String messageId = s(message, "message_id");
            if (!messageId.startsWith("om_")) continue;
            String body = extractText(s(message, "content"));
            if (body == null) continue;
            List<String> imgKeys = mtype.equals("post") ? postImgKeys(body) : List.of();
            String text = stripPostImgs(body).strip();
            if (!text.regionMatches(true, 0, "/ai", 0, 3) && "post".equals(mtype)) {
                int nl = text.indexOf(10);   // post 渲染串首行常是标题：/ai 在第二行开头同样算触发
                if (nl > 0 && text.substring(nl + 1).regionMatches(true, 0, "/ai", 0, 3)) text = text.substring(nl + 1);
            }
            if (!text.regionMatches(true, 0, "/ai", 0, 3)) continue;
            out.add(new DmAsk(chatId, messageId, senderId, text.substring(3).strip(), false, imgKeys));
        }
        return out;
    }

    /**
     * 白名单群触发解析（12-11 B方案）：用【你的身份】轮询群消息，不依赖机器人在群。
     * 人类发送者 + text 消息 + （@了 yixi[mention id=self] 或 @所有人）→ 剥@词后转发；
     * 剥完为空（裸@问好）跳过。@所有人形态做防御性覆盖：mentions 的 @_all/空id/名称"所有人"
     * 或正文含"@所有人"（无实群样本，宁多判不漏判——白名单本身就是用户显式授权）。
     */
    static List<DmAsk> parseGroupMentions(String chatId, JsonArray messages, String self) {
        List<DmAsk> out = new ArrayList<>();
        for (JsonElement el : messages) {
            if (!el.isJsonObject()) continue;
            JsonObject message = el.getAsJsonObject();
            if ("true".equals(s(message, "deleted"))) continue;
            String mtype = s(message, "msg_type");
            if (!mtype.equals("text") && !mtype.equals("post")) continue;   // 12-11 富文本图文混排
            if (!(message.get("sender") instanceof JsonObject sender)) continue;
            String senderId = s(sender, "id");
            if (!senderId.startsWith("ou_") || senderId.equals(self) || "app".equals(s(sender, "sender_type"))) continue;
            String body = extractText(s(message, "content"));
            if (body == null) continue;
            List<String> gImgs = mtype.equals("post") ? postImgKeys(body) : List.of();
            body = stripPostImgs(body);
            boolean hit = false;
            StringBuilder cleaned = new StringBuilder(body);
            if (message.has("mentions") && message.get("mentions").isJsonArray()) {
                for (JsonElement mel : message.getAsJsonArray("mentions")) {
                    if (!mel.isJsonObject()) continue;
                    JsonObject mn = mel.getAsJsonObject();
                    String id = s(mn, "id"), key = s(mn, "key"), name = s(mn, "name");
                    if (id.equals(self)) hit = true;
                    if (key.equals("@_all") || name.equals("所有人") || id.isEmpty()) hit = true;
                    if (!name.isEmpty()) replaceAll(cleaned, "@" + name, " ");
                }
            }
            if (body.contains("@所有人") || body.contains("@_all")) hit = true;
            replaceAll(cleaned, "@_all", " ");
            replaceAll(cleaned, "@所有人", " ");
            for (int j = 0; j < 10; j++) replaceAll(cleaned, "@_user_" + j, " ");
            String query = cleaned.toString().strip();
            if (!hit || query.isEmpty()) continue;
            out.add(new DmAsk(chatId, s(message, "message_id"), senderId, query, true, gImgs));
        }
        return out;
    }

    /** post 渲染串抽出全部 img_key */
    static List<String> postImgKeys(String rendered) {
        List<String> keys = new ArrayList<>();
        var m = POST_IMG.matcher(rendered);
        while (m.find() && keys.size() < 6) keys.add(m.group(1));
        return keys;
    }

    static String stripPostImgs(String rendered) {
        return POST_IMG.matcher(rendered).replaceAll(" ");
    }

    private static void replaceAll(StringBuilder sb, String from, String to) {
        int i; while ((i = sb.indexOf(from)) >= 0) sb.replace(i, i + from.length(), to);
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

    /** 轮询和自测使用 CLI 应用域的 open_id。 */
    java.util.function.Supplier<String> larkSelfId = LarkUserSend::requireAuthUserOpenId;

    /** 返回本轮入队条数。扫描成功与代答送达独立记录。 */
    int pollOnce() {
        BotInstance router = currentRouter();
        Instant now = clock.instant();
        if (router == null || !router.isEnabled()) {
            scanStart = now;
            return 0;
        }
        String self;
        try {
            self = larkSelfId.get();
        } catch (IllegalStateException e) {
            scanError = e.getMessage();
            return 0;
        }
        if (self == null || self.isBlank()) {
            scanError = "lark-cli 用户身份不可用，请在后端运行账号下检查 lark-cli auth status";
            return 0;
        }
        if (!lastSelf.isEmpty() && !lastSelf.equals(self)) scanStart = now;
        lastSelf = self;

        List<String> chatIds;
        try {
            chatIds = parseUserChatIds(readItems(chatListArgs(), "chats", 30));
        } catch (Exception e) {
            scanError = "读取私聊列表失败：" + e.getMessage();
            return 0;
        }
        Instant cutoff = now.minus(FRESH_MINUTES, ChronoUnit.MINUTES);
        Instant since = (scanStart.isAfter(cutoff) ? scanStart : cutoff).truncatedTo(ChronoUnit.SECONDS);
        int queued = 0;
        String error = "";
        for (String chatId : selectChats(chatIds)) {
            try {
                for (DmAsk ask : parseAiRequests(chatId, readItems(messagesArgs(chatId, since), "messages", 15), self)) {
                    if (enqueue(router, ask)) queued++;
                }
            } catch (RejectedExecutionException e) {
                error = "私聊代答队列已满，未入队的消息将在后续扫描重试";
                break;
            } catch (Exception e) {
                error = "读取私聊消息失败：" + e.getMessage();
            }
        }
        // 12-11 B方案：白名单群轮询（用户身份）——群里 @我 和 @所有人 都代答
        for (String gid : KbCatalogService.splitCodes(router.getRouterAllChatIds())) {
            if (!gid.startsWith("oc_")) continue;
            try {
                for (DmAsk ask : parseGroupMentions(gid, readItems(messagesArgs(gid, since), "messages", 15), self)) {
                    if (enqueue(router, ask)) queued++;
                }
            } catch (RejectedExecutionException e) {
                error = "代答队列已满，群消息将在后续扫描重试";
                break;
            } catch (Exception e) {
                error = "读取群消息失败(" + gid + ")：" + e.getMessage();
            }
        }
        scanError = error;
        lastPollAt = LocalDateTime.now(clock.withZone(ZoneId.systemDefault())).toString();
        return queued;
    }

    private JsonArray readItems(List<String> args, String key, int timeout) throws IOException {
        LarkUserSend.CliResult result = cli.run(args, timeout);
        LarkUserSend.Result status = LarkUserSend.classify(result.stdout(), result.stderr(), result.exit());
        if (!status.ok()) throw new IOException(status.brief());
        JsonObject data = JsonParser.parseString(result.stdout()).getAsJsonObject().getAsJsonObject("data");
        if (data != null && data.get(key) instanceof JsonArray items) return items;
        throw new IOException("lark-cli 输出缺少 data." + key);
    }

    /** 先扫最活跃会话，其余按偏移轮转，避免活跃会话持续占满每轮。 */
    private List<String> selectChats(List<String> chatIds) {
        if (chatIds.size() <= CHATS_PER_ROUND) return chatIds;
        List<String> batch = new ArrayList<>(chatIds.subList(0, ACTIVE_CHAT_SLOTS));
        int remaining = chatIds.size() - ACTIVE_CHAT_SLOTS;
        for (int i = ACTIVE_CHAT_SLOTS; i < CHATS_PER_ROUND; i++) {
            batch.add(chatIds.get(ACTIVE_CHAT_SLOTS + chatOffset % remaining));
            chatOffset = (chatOffset + 1) % remaining;
        }
        return batch;
    }

    private boolean enqueue(BotInstance router, DmAsk ask) {
        synchronized (seen) {
            if (seen.containsKey(ask.msgId())) return false;
            seen.put(ask.msgId(), true);
            try {
                replies.execute(() -> handleAsk(router, ask));
            } catch (RejectedExecutionException e) {
                seen.remove(ask.msgId());
                throw e;
            }
        }
        return true;
    }

    /** 送达重试（12-10 孙炫荣漏答复盘）：lark-cli 偶发崩溃（如 exit=255）不该吞掉整条代答。
     *  "至多一次"防的是重复送达——未送达的重试不构成重复，最多 3 次、间隔 3s。 */
    private static final int SEND_ATTEMPTS = 3;
    static final long SEND_RETRY_MS = 3000;

    /** 占位秒回文案（12-10 现网实证：调研型问题 Claude 要跑 5 分钟，提问者全程无反馈） */
    static String placeholderText(String query) {
        if (query == null || query.isBlank()) return null;
        String q = query.strip().replace(String.valueOf(chr10()), " ");
        if (q.length() > 24) q = q.substring(0, 24) + "…";
        return "🤔 收到，正在查「" + q + "」，稍等～";
    }

    private static char chr10() { return (char) 10; }

    private void handleAsk(BotInstance router, DmAsk ask) {
        String text = null;
        try {
            // 先占位秒回（长任务可见性）；占位失败不影响正答
            if (!ask.query().isEmpty()) {
                try { ackFn.apply(ask.msgId(), placeholderText(ask.query())); } catch (Exception ignored) {}
            }
            List<String> imgPaths = new ArrayList<>();
            for (String key : ask.imgKeys()) {
                if (imgPaths.size() >= 4) break;   // 单条最多带 4 图，防爆上下文
                try { imgPaths.add(imgDl.apply(ask.msgId(), key)); }
                catch (Exception e) { log.warn("[RouterDm] 图片下载失败 key={}: {}", key, e.getMessage()); }
            }
            String effQ = ask.query().isEmpty() ? "（用户只发了图片，请看图作答）" : ask.query();
            text = ask.query().isEmpty() && imgPaths.isEmpty() ? "在 /ai 后面带上你想问的内容就行～"
                    : dispatch.answer(router.getId(), ask.group() ? "group" : "dm", ask.chatId(), ask.senderOpenId(), effQ, imgPaths);
            String body = RouterDispatchService.replyBody(text);
            LarkUserSend.Result result = LarkUserSend.Result.fail("未发送");
            for (int i = 1; i <= SEND_ATTEMPTS; i++) {
                result = replyFn.apply(ask.msgId(), body);
                if (result.ok()) break;
                log.warn("[RouterDm] 送达第{}/{}次失败: {} msgId={}", i, SEND_ATTEMPTS, result.brief(), ask.msgId());
                if (i < SEND_ATTEMPTS) {
                    try { Thread.sleep(SEND_RETRY_MS); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
            if (!result.ok()) {
                // 重试耗尽仍未送达：写进问答账（页面可见，不再只躺在日志里）
                dispatch.recordSendFailure(router.getId(), ask.query().isEmpty() ? "（用户只发了图片，请看图作答）" : ask.query(), "重试" + SEND_ATTEMPTS + "次仍未送达: " + result.brief());
                throw new IllegalStateException(result.brief());
            }
            replyError = "";
            processedTotal.incrementAndGet();
            log.info("[RouterDm] 已代答: msgId={}", ask.msgId());
        } catch (Exception e) {
            replyError = "私聊代答失败：" + e.getMessage();
            log.warn("[RouterDm] {} msgId={}", replyError, ask.msgId());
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
        String reply = dispatch.answer(router.getId(), "simulation", "self", "self", question);
        String body = RouterDispatchService.replyBody("🧪【模拟提问】" + question.strip() + "\n\n" + reply);
        String self = larkSelfId.get();
        if (self != null && !self.isBlank()) {
            LarkUserSend.Result r = LarkUserSend.sendText(self, body);
            if (!r.ok()) throw new IllegalStateException("模拟答案已生成但发送失败: " + r.brief());
        } else {
            throw new IllegalStateException("模拟答案已生成，但 lark-cli 用户身份不可用，无法送达私聊");
        }
        processedTotal.incrementAndGet();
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
        pollThread = BlockingIoThreads.start("router-dm-poller", () -> {
            while (running) {
                try { Thread.sleep(POLL_INTERVAL_MS); pollOnce(); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                catch (Exception e) { scanError = "私聊轮询异常：" + e.getMessage(); }
            }
        });
        log.info("[RouterDm] 私聊轮询线程已启动: {}", pollThread.getName());
    }

    /** Router 页展示的运行态 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("lastPollAt", lastPollAt);
        String scan = scanError;
        String reply = replyError;
        m.put("lastError", scan.isEmpty() ? reply : reply.isEmpty() ? scan : scan + " | " + reply);
        m.put("processedTotal", processedTotal.get());
        synchronized (seen) {
            m.put("seenCount", seen.size());
        }
        m.put("authOpenId", lastSelf);
        return m;
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        running = false;
        if (pollThread != null) pollThread.interrupt();
        replyWorker.shutdownNow();
    }
}
