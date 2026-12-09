package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.dto.TestResultDTO;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.ChatMessage;
import com.lark.oapi.sample.ws.model.entity.UserMode;
import com.lark.oapi.sample.ws.repository.ChatMessageRepository;
import com.lark.oapi.sample.ws.repository.UserModeRepository;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.Client;
import com.lark.oapi.core.utils.Jsons;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.event.cardcallback.P2CardActionTriggerHandler;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class FeishuBotService {

    private static final Logger log = LoggerFactory.getLogger(FeishuBotService.class);

    private final UserModeRepository userModeRepo;
    private final ChatMessageRepository chatMessageRepo;
    private final ShellService shellService;
    private final ClaudeCodeService claudeCodeService;
    private final SkillHookService skillHookService;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<SupplierWorkflowService> supplierWorkflows;

    // ===== 供应商知识库指针注入（②a）：CHAT 模式消息附带"该实例绑定工作的知识底座在哪、怎么读" =====
    // ObjectProvider 延迟取用：指针属于增强信息，取数/组装任何异常都不得影响对话主链路
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.lark.oapi.sample.ws.repository.SupplierJobRepository> supplierJobs;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<SupplierWikiService> supplierWiki;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<SupplierKbService> supplierKb;
    // 12-08-llm-wiki：绑定知识库指针同样延迟取用+失败静默（读 wikiCodes 用既有 botInstanceRepo）
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<KbCatalogService> kbCatalog;

    /** 指针块数上限（多工作按 updatedAt 新→旧取前 N 块） */
    static final int POINTER_MAX_BLOCKS = 3;
    /** 指针后缀总字符预算（超出截掉尾部块，用户消息永不被挤掉） */
    static final int POINTER_BUDGET_CHARS = 2400;

    enum Mode { SHELL, CHAT }

    // 始终允许访问的 OpenID
    private static final Set<String> ALLOWED_OPEN_IDS = Set.of(
            "ou_0632d12fbcbe5d2ff8f4c5446f271acd"
    );

    // S1 首个私聊者自动绑定（11-17-unblock-instance-chat）：未绑定实例收到首条 p2p 消息时写入 authorized_open_id
    @org.springframework.beans.factory.annotation.Autowired
    private com.lark.oapi.sample.ws.repository.BotInstanceRepository botInstanceRepo;

    /** 权限判定结果（S1）：ALLOW=放行；AUTO_BIND=未绑定实例的 p2p 首聊，绑定成功后放行；DENY=拒止 */
    enum AccessDecision { ALLOW, AUTO_BIND, DENY }

    /**
     * 权限判定纯函数（可单测，11-17-unblock-instance-chat S1）：
     * <ul>
     *   <li>全局白名单命中 → 放行（原语义不变，null openId 安全）</li>
     *   <li>实例已绑定（非空白）→ 严格匹配，行为与改动前完全一致</li>
     *   <li>实例未绑定 → 仅 p2p 且发送者 openId 有效时返回 AUTO_BIND（首个私聊者自动绑定）；
     *       群聊 / 未知会话类型 / 空 openId 一律维持拒止（AC2：群聊绝不自动绑定）</li>
     * </ul>
     */
    static AccessDecision decideAccess(Set<String> globalAllowed, String authorizedOpenId, String openId, String chatType) {
        if (openId != null && globalAllowed.contains(openId)) return AccessDecision.ALLOW;
        String bound = authorizedOpenId == null ? "" : authorizedOpenId.trim();
        if (!bound.isEmpty()) return bound.equals(openId) ? AccessDecision.ALLOW : AccessDecision.DENY;
        if ("p2p".equals(chatType) && openId != null && !openId.isBlank()) return AccessDecision.AUTO_BIND;
        return AccessDecision.DENY;
    }

    /** 12-09-router：群消息 Router 门禁判定（pass=转发 query；否则静默跳过） */
    record RouterGate(boolean pass, String query) {}

    /**
     * Router 代答门禁（纯函数）。两种触发：
     * ①直接 @yixi（owner 在 mentionedIds 且非 @所有人）→ 任意群都接；
     * ②@所有人（text 含 "@_all"）→ 仅当 chatId 在 allChatWhitelist 白名单内才接
     *   ——防止大群 @所有人 触发 yixi 账号轰炸所有人（用户 2026-12-09 明确要求此收紧）。
     * 其余不接：发送方是机器人（防 bot 互@风暴）、去@占位后无正文（裸@不回，防骚扰）、
     * owner 未配置（fail-closed）。@所有人命中时把 "@_all" 占位从 query 剥掉。
     */
    static RouterGate decideRouterGate(String ownerOpenId, Set<String> mentionedIds, String senderType,
                                       String text, String chatId, Set<String> allChatWhitelist) {
        if (senderType != null && "app".equalsIgnoreCase(senderType.trim())) return new RouterGate(false, "");
        String owner = ownerOpenId == null ? "" : ownerOpenId.trim();
        if (owner.isEmpty() || text == null) return new RouterGate(false, "");
        boolean mentionsAll = text.contains("@_all");
        boolean pass;
        if (mentionsAll) {
            // @所有人：只看白名单，绝不允许靠 owner 被展开而绕过
            Set<String> wl = allChatWhitelist == null ? Set.of() : allChatWhitelist;
            pass = chatId != null && wl.contains(chatId.trim());
        } else {
            pass = mentionedIds != null && mentionedIds.contains(owner);
        }
        if (!pass) return new RouterGate(false, "");
        String q = text.replace("@_all", " ").replaceAll("@_user_\\d+\\s*", " ").trim();
        if (q.isEmpty()) return new RouterGate(false, "");
        return new RouterGate(true, q);
    }

    /**
     * S1：实例未绑定时自动绑定首个私聊者。只允许由已鉴权的飞书事件回调链路调用（无任何 HTTP 入口）。
     * 落库前先读当前行：并发窗口内别人已绑定 → 回到严格匹配语义（不覆盖）；
     * 绑定成功同步 conn.instance 内存快照（本进程后续消息直接放行）。
     * 任何异常 → false（fail-closed，本轮维持拒止），且不触碰沙箱/模型/目录等其他字段。
     */
    boolean autoBindFirstPrivateChatter(BotInstance instance, String openId) {
        if (instance == null || instance.getId() == null || botInstanceRepo == null) return false;
        try {
            BotInstance fresh = botInstanceRepo.findById(instance.getId()).orElse(null);
            if (fresh == null) return false;
            String bound = fresh.getAuthorizedOpenId() == null ? "" : fresh.getAuthorizedOpenId().trim();
            if (!bound.isEmpty()) {
                // 并发窗口：处理本条消息期间别人已绑定 → 按已绑定的严格匹配语义处理
                instance.setAuthorizedOpenId(fresh.getAuthorizedOpenId());
                return bound.equals(openId);
            }
            fresh.setAuthorizedOpenId(openId);
            botInstanceRepo.save(fresh);
            instance.setAuthorizedOpenId(openId);
            log.info("[FeishuBot][{}] 实例未绑定授权用户，已自动绑定首个私聊者: openId={}", instance.getName(), openId);
            return true;
        } catch (Exception e) {
            log.warn("[FeishuBot][{}] 自动绑定失败（本轮维持拒止）: {}", instance.getName(), e.getMessage());
            return false;
        }
    }

    // 已发送过欢迎消息的用户（本次服务运行期间）
    private final Set<String> greetedUsers = ConcurrentHashMap.newKeySet();

    // 多实例连接管理：instanceId -> InstanceConnection
    private final Map<Long, InstanceConnection> connections = new ConcurrentHashMap<>();

    // 每实例最后收到消息的时间（实例状态"空闲/摸鱼/睡觉"分级依据）
    private final Map<Long, Long> lastMessageTime = new ConcurrentHashMap<>();

    /** 实例的飞书 WS 是否在线 */
    public boolean isInstanceConnected(Long instanceId) {
        return connections.containsKey(instanceId);
    }

    /**
     * WS 长连接的<b>真实</b>存活状态 — 反射读 SDK 内部的 conn 字段（null=断线重连中）。
     * connections 里有对象只代表"连过"，云桌面夜间断网时 SDK 会静默重连数小时，
     * 表面状态与真实状态脱节，管理面板需要这个真实信号（2026-09-08 断线9.5小时无人察觉的教训）。
     */
    public boolean isWsAlive(Long instanceId) {
        InstanceConnection conn = connections.get(instanceId);
        if (conn == null || conn.wsClient == null) return false;
        try {
            java.lang.reflect.Field f = com.lark.oapi.ws.Client.class.getDeclaredField("conn");
            f.setAccessible(true);
            return f.get(conn.wsClient) != null;
        } catch (Exception e) {
            log.debug("[FeishuBot] 反射探测 WS 状态失败，乐观视为在线: {}", e.getMessage());
            return true;   // 反射失败不阻塞状态展示
        }
    }

    /** 实例最后一次收到消息的时间戳（0=从未） */
    public long getLastMessageTime(Long instanceId) {
        return lastMessageTime.getOrDefault(instanceId, 0L);
    }

    public FeishuBotService(UserModeRepository userModeRepo,
                            ChatMessageRepository chatMessageRepo,
                            ShellService shellService,
                            ClaudeCodeService claudeCodeService,
                            SkillHookService skillHookService) {
        this.userModeRepo = userModeRepo;
        this.chatMessageRepo = chatMessageRepo;
        this.shellService = shellService;
        this.claudeCodeService = claudeCodeService;
        this.skillHookService = skillHookService;
    }

    @PreDestroy
    public void onDestroy() {
        disconnectAll();
        shellService.destroy();
    }

    // ===== 多实例连接管理 =====

    /**
     * 连接一个实例的飞书 WebSocket
     */
    public void connectInstance(BotInstance instance) {
        if (instance.getFeishuAppId().isBlank()) {
            log.warn("[FeishuBot] 实例「{}」飞书 APP ID 为空，跳过", instance.getName());
            return;
        }

        // 先断开该实例的旧连接
        disconnectInstance(instance.getId());

        String appId = instance.getFeishuAppId();
        String appSecret = instance.getFeishuAppSecret();
        Long instanceId = instance.getId();

        Client httpClient = Client.newBuilder(appId, appSecret).build();

        EventDispatcher handler = EventDispatcher.newBuilder("", "")
                .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                    @Override
                    public void handle(P2MessageReceiveV1 event) throws Exception {
                        // SDK 对 listener 异常只在自己的 logger(com.lark.oapi.ws.Client)里打一行
                        // "handle message failed" 就吞掉（SSE 日志面板还丢栈）：整体 try/catch 把任何
                        // 夭折变成带实例上下文的可见错误（2026-11 "157 行后零痕迹"事故的治本插桩）。
                        // 字段提取本身也可能抛，openId/msgId 在 try 外同步记录，供 catch 块打日志。
                        String dbgOpenId = null, dbgMsgId = null, dbgChatType = null, dbgChatId = null;
                        try {
                        var eventData = event.getEvent();
                        var sender = eventData.getSender();
                        var message = eventData.getMessage();
                        // 机器人发送方的 sender_id 可能为空：判空防 NPE（否则整个事件处理抛异常）
                        var sid = sender != null ? sender.getSenderId() : null;
                        final String openId = sid != null ? sid.getOpenId() : null;
                        final String messageId = message.getMessageId();
                        final String msgType = message.getMessageType();
                        final String rawContent = message.getContent();
                        final String chatType = message.getChatType();
                        final String chatId = message.getChatId();
                        // senderType 同样必须判空：sender 可空（见上），旧代码在此裸 deref = 会被 SDK 静默吞掉的潜伏 NPE
                        final String senderType = sender != null ? sender.getSenderType() : null;
                        dbgOpenId = openId; dbgMsgId = messageId; dbgChatType = chatType; dbgChatId = chatId;

                        log.info("[Feishu][{}] 收到消息: openId={}, chatType={}, msgType={}, msgId={}, senderType={}",
                                instance.getName(), openId, chatType, msgType, messageId, senderType);

                        // 幂等：飞书长连接在重连/未及时 ack 时会重投同一条消息 → 同一需求被 Claude 执行两遍
                        if (!firstDelivery(instanceId, messageId)) {
                            log.info("[Feishu][{}] 重复投递，忽略: messageId={}", instance.getName(), messageId);
                            return;
                        }
                        // 机器人互 @ 防死循环：发送方是机器人（sender_type=app，或配置的已知机器人 open_id）则计数，
                        // 连续超过上限就不再回复，直到真人发言
                        // BotLoopGuard.key 内部已判空（chatId/threadId 为 null 时拼空串），此处无需额外加固
                        String loopKey = BotLoopGuard.key(instanceId, chatId, message.getThreadId());
                        if (isBotSender(senderType, openId)) {
                            BotLoopGuard.Verdict v = botLoopGuard.noteBotTurn(loopKey, System.currentTimeMillis());
                            if (!v.allowed()) {
                                log.warn("[Feishu][{}] 机器人互聊防循环触发：chat={} 连续 {} 条机器人消息（上限 {}），暂停回复直到有人发言",
                                        instance.getName(), chatId, v.count(), v.limit());
                                if (v.justTripped()) {
                                    final String notifyOpenId = openId;
                                    Thread.ofVirtual().start(() -> replyText(instanceId, notifyOpenId, chatType, chatId,
                                            "⏸ 检测到机器人之间连续对话，为避免死循环已暂停回复；有人发言后自动恢复。"));
                                }
                                return;
                            }
                        } else {
                            botLoopGuard.reset(loopKey);
                        }

                        // 长时间断线后重连会补投积压的旧消息：超过 30 分钟的不再执行（避免半夜醒来跑一堆过期指令）
                        String createTime = message.getCreateTime();
                        boolean expired = isExpired(createTime);
                        // 过期判定的入参与结果常态留痕（一消息一行）：现场排"为什么没反应"时不用再猜
                        log.info("[Feishu][{}] 过期判定: msgId={}, createTime={}, now={}, expired={}",
                                instance.getName(), messageId, createTime, System.currentTimeMillis(), expired);
                        if (expired) {
                            log.warn("[Feishu][{}] 消息已过期（{}），忽略: messageId={}", instance.getName(), createTime, messageId);
                            return;
                        }

                        // 12-09-router：被 @ 名单（Router 门禁输入）。SDK 的 MentionEvent.getId() 返回 UserId
                        // 对象（非 String，2.5.3 实测），取其 openId；无 mentions 时按空集——Router 不回话
                        // （fail-closed），不会误答普通消息
                        final java.util.Set<String> mentionedIds = new java.util.HashSet<>();
                        var mArr = message.getMentions();
                        if (mArr != null) for (var mt : mArr) {
                            String mid = mt == null || mt.getId() == null ? null : mt.getId().getOpenId();
                            if (mid != null && !mid.isBlank()) mentionedIds.add(mid.trim());
                        }
                        final String senderTypeForGate = senderType;

                        // 与 handleMessage 入口日志配对：区分"线程没启动" vs "启动了但死在里面"
                        log.info("[Feishu][{}] 派发处理线程: msgId={}", instance.getName(), messageId);
                        Thread.ofVirtual().name("msg-" + messageId).start(() -> {
                            try {
                                handleMessage(instanceId, openId, chatType, chatId, messageId, msgType, rawContent,
                                        mentionedIds, senderTypeForGate);
                            } catch (Exception e) {
                                log.error("[Handler] 处理消息异常: openId={}", openId, e);
                                replyText(instanceId, openId, chatType, chatId, "处理消息时出错了: " + e.getMessage());
                            }
                        });
                        } catch (Exception e) {
                            log.error("[Feishu][{}] 事件处理异常（SDK 原本会静默吞掉）: openId={}, msgId={}",
                                    instance.getName(), dbgOpenId, dbgMsgId, e);
                            try {
                                replyText(instanceId, dbgOpenId, dbgChatType, dbgChatId, "⚠️ 消息处理出错，请重试");
                            } catch (Exception replyEx) {
                                log.error("[Feishu][{}] 失败提示回复也异常: openId={}, msgId={}",
                                        instance.getName(), dbgOpenId, dbgMsgId, replyEx);
                            }
                        }
                    }
                })
                .onP2CardActionTrigger(new P2CardActionTriggerHandler() {
                    @Override
                    public P2CardActionTriggerResponse handle(P2CardActionTrigger event) throws Exception {
                        try {
                            var data = event.getEvent();
                            String openId = data.getOperator().getOpenId();
                            var actionValue = data.getAction().getValue();
                            String choice = actionValue != null && actionValue.containsKey("choice")
                                    ? String.valueOf(actionValue.get("choice")) : "";

                            log.info("[Card][{}] 按钮点击: openId={}, choice={}", instance.getName(), openId, choice);

                            // 先回复一条消息显示用户选了什么
                            Thread.ofVirtual().name("card-" + openId).start(() -> {
                                try {
                                    // 发送选择反馈
                                    replyText(instanceId, openId, "p2p", "",
                                            "✅ 你选择了: **" + choice + "**");
                                    // 将按钮选择作为消息处理
                                    // 已知风险（本次不修，防扩大）：choice 未做 JSON 转义直接拼串，
                                    // 按钮值含引号/反斜杠时会拼出非法 JSON（extractText 兜底返回原文，不致崩）
                                    handleMessage(instanceId, openId, "p2p", "", "", "text",
                                            "{\"text\":\"" + choice + "\"}");
                                } catch (Exception e) {
                                    log.error("[Card] 处理按钮点击异常", e);
                                }
                            });

                            return new P2CardActionTriggerResponse();
                        } catch (Exception e) {
                            // 与消息事件同理：SDK 对回调异常静默处理，这里兜底可见化
                            log.error("[Card][{}] 按钮事件处理异常（SDK 原本会静默吞掉）", instance.getName(), e);
                            return new P2CardActionTriggerResponse();
                        }
                    }
                })
                .build();

        com.lark.oapi.ws.Client wsClient = new com.lark.oapi.ws.Client.Builder(appId, appSecret)
                .eventHandler(handler)
                .build();
        try {
            wsClient.start();
            connections.put(instanceId, new InstanceConnection(wsClient, httpClient, instance));
            log.info("[FeishuBot] 实例「{}」飞书 WebSocket 已连接 (appId={})", instance.getName(), appId);
        } catch (Exception e) {
            log.error("[FeishuBot] 实例「{}」飞书连接失败: {}", instance.getName(), e.getMessage());
        }
    }

    /**
     * 断开指定实例的连接
     */
    public void disconnectInstance(Long instanceId) {
        InstanceConnection conn = connections.remove(instanceId);
        if (conn != null) {
            closeWsClient(conn.wsClient);
            conn.wsClient = null;
            log.info("[FeishuBot] 实例 id={} 已断开", instanceId);
        }
        // 不再自动销毁终端 — 终端只在 workingDir/model 变更时由 ClaudeCodeService 自动回收
    }

    /**
     * 真正关闭飞书 WS 长连接。
     * SDK 2.5.3 的 ws.Client 没有公开 close API，且 onClosed 会触发自动重连，
     * 因此通过反射：先关 autoReconnect，再调 protected disconnect()，最后停掉内部 executor（pingLoop）。
     * 不关闭的后果：实例更新重连后新旧两个连接同时收事件，消息被重复处理或静默吞掉。
     */
    private void closeWsClient(com.lark.oapi.ws.Client ws) {
        if (ws == null) return;
        try {
            var clazz = com.lark.oapi.ws.Client.class;
            java.lang.reflect.Field ar = clazz.getDeclaredField("autoReconnect");
            ar.setAccessible(true);
            ar.set(ws, Boolean.FALSE);

            java.lang.reflect.Method disconnect = clazz.getDeclaredMethod("disconnect");
            disconnect.setAccessible(true);
            disconnect.invoke(ws);

            java.lang.reflect.Field ex = clazz.getDeclaredField("executor");
            ex.setAccessible(true);
            Object executor = ex.get(ws);
            if (executor instanceof java.util.concurrent.ExecutorService es) {
                es.shutdownNow();
            }
            log.info("[FeishuBot] WS 客户端已关闭（autoReconnect=false + disconnect + executor 停止）");
        } catch (Exception e) {
            log.warn("[FeishuBot] 关闭 WS 客户端失败（SDK 无公开 close API，已尝试反射）: {}", e.getMessage());
        }
    }

    /**
     * 断开所有实例的连接
     */
    public void disconnectAll() {
        connections.keySet().forEach(this::disconnectInstance);
    }

    /**
     * 获取当前连接数
     */
    public int getConnectionCount() {
        return connections.size();
    }

    // ===== 测试连通性 =====

    public TestResultDTO testConnection(String appId, String appSecret) {
        try {
            Client testClient = Client.newBuilder(appId, appSecret).build();
            testClient.im().message().list(com.lark.oapi.service.im.v1.model.ListMessageReq.newBuilder()
                    .containerIdType("chat")
                    .containerId("oc_test")
                    .pageSize(1)
                    .build());
            return TestResultDTO.ok("飞书连接成功", "APP ID: " + appId);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            // 网络/DNS 类异常必须如实报失败 —— 旧逻辑把它们吞成"凭证有效"，
            // 断网整夜时测试按钮依然显示绿色（2026-09-10 实际误导过排查）
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            boolean network = root instanceof java.net.UnknownHostException
                    || root instanceof java.net.ConnectException
                    || root instanceof java.net.SocketTimeoutException
                    || root instanceof java.net.NoRouteToHostException
                    || root instanceof java.net.SocketException
                    || msg.contains("UnknownHost") || msg.contains("不知道这样的主机")
                    || msg.contains("Connection reset") || msg.contains("timed out");
            if (network) {
                return TestResultDTO.fail("无法连接飞书服务器（网络/DNS 故障，与凭证无关）",
                        root.getClass().getSimpleName() + ": " + msg);
            }
            if (msg.contains("invalid") || msg.contains("99991663") || msg.contains("99991664")
                    || msg.contains("1000040346") || msg.contains("app_id") || msg.contains("app_secret")) {
                return TestResultDTO.fail("飞书凭证无效", msg);
            }
            return TestResultDTO.ok("飞书凭证有效（业务错误，鉴权通过）", "APP ID: " + appId);
        }
    }

    // ===== 消息处理 =====

    /** 单张图片大小上限（base64 前的原始字节数） */
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;

    // ===== 入站消息幂等（参考 larksuite/openclaw-lark src/messaging/inbound/dedup.ts） =====

    @org.springframework.beans.factory.annotation.Value("${feishu.loop-guard.max-bot-turns:10}")
    private int loopGuardMaxTurns = 10;
    @org.springframework.beans.factory.annotation.Value("${feishu.loop-guard.idle-reset-minutes:10}")
    private long loopGuardIdleMinutes = 10;
    /** 额外视为机器人的 open_id（逗号分隔，如自家其他实例机器人；sender_type=app 的天然识别） */
    @org.springframework.beans.factory.annotation.Value("${feishu.loop-guard.bot-open-ids:}")
    private String loopGuardBotOpenIds = "";
    private volatile BotLoopGuard botLoopGuard = new BotLoopGuard(10, 10 * 60_000L);
    private volatile java.util.Set<String> knownBotOpenIds = java.util.Set.of();

    @jakarta.annotation.PostConstruct
    void initLoopGuard() {
        botLoopGuard = new BotLoopGuard(loopGuardMaxTurns, loopGuardIdleMinutes * 60_000L);
        knownBotOpenIds = java.util.Arrays.stream(loopGuardBotOpenIds.split(","))
                .map(String::trim).filter(x -> !x.isEmpty()).collect(java.util.stream.Collectors.toUnmodifiableSet());
        log.info("[Feishu] 机器人互聊防循环: 连续上限 {} 条, 空闲 {} 分钟重置, 额外机器人 open_id {} 个",
                loopGuardMaxTurns, loopGuardIdleMinutes, knownBotOpenIds.size());
    }

    /** 飞书事件 sender_type：user=真人，app=机器人（含其他应用机器人）；另可配置已知机器人 open_id 兜底 */
    boolean isBotSender(String senderType, String openId) {
        return isBotSenderType(senderType) || (openId != null && knownBotOpenIds.contains(openId));
    }

    static boolean isBotSenderType(String senderType) {
        return senderType != null && "app".equalsIgnoreCase(senderType.trim());
    }

    private static final long MSG_EXPIRY_MS = 30L * 60 * 1000;
    private final MessageDedup dedup = new MessageDedup(12L * 3600 * 1000, 5000);

    boolean firstDelivery(Long instanceId, String messageId) {
        return messageId == null || messageId.isBlank() || dedup.firstSeen(instanceId + ":" + messageId);
    }

    static boolean isExpired(String createTimeMs) {
        if (createTimeMs == null || createTimeMs.isBlank()) return false;
        try {
            return System.currentTimeMillis() - Long.parseLong(createTimeMs.trim()) > MSG_EXPIRY_MS;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 日志预览用：截前 max 字符，超长补省略号（null 安全，纯函数可单测） */
    static String preview(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private void handleMessage(Long instanceId, String openId, String chatType, String chatId, String messageId, String msgType, String rawContent) {
        handleMessage(instanceId, openId, chatType, chatId, messageId, msgType, rawContent, java.util.Set.of(), "user");
    }

    /** 12-09-router：带被@名单与发送方类型的完整形态（卡片动作等旧调用走空集委托，行为逐字不变） */
    private void handleMessage(Long instanceId, String openId, String chatType, String chatId, String messageId,
                               String msgType, String rawContent, java.util.Set<String> mentionedIds, String senderType) {
        // 入口日志与 handler 的"派发处理线程"配对：区分"线程没启动" vs "启动了但死在里面"
        // （text 要到下面才解析，入口先打 msgType + rawContent 前 60 字）
        log.info("[Chat][{}] 开始处理: openId={}, chatType={}, msgType={}, msgId={}, raw前60字={}",
                instanceId, openId, chatType, msgType, messageId, preview(rawContent, 60));
        InstanceConnection conn = connections.get(instanceId);
        if (conn == null) {
            log.warn("[Chat] 实例连接不存在（僵尸事件?），丢弃: instanceId={}, msgId={}", instanceId, messageId);
            return;
        }

        lastMessageTime.put(instanceId, System.currentTimeMillis());   // 活跃时间（状态分级用）

        BotInstance instance = conn.instance;

        // ===== 解析消息内容：text / image / sticker =====
        boolean isText = "text".equals(msgType);
        boolean isImage = "image".equals(msgType);
        boolean isSticker = "sticker".equals(msgType);
        if (!isText && !isImage && !isSticker) {
            replyText(instanceId, openId, chatType, chatId, "暂时只支持文本、图片和表情包消息。");
            return;
        }

        String text = "";
        if (isText) {
            text = extractText(rawContent);
            if (text == null || text.isBlank()) {
                replyText(instanceId, openId, chatType, chatId, "消息内容为空。");
                return;
            }
            text = text.replaceAll("@_user_\\d+\\s*", "").trim();
            if (text.isEmpty()) {
                // 旧代码在此静默 return = "收到消息后再无痕迹"的候选真凶之一（群里只 @机器人 不带正文即触发）
                log.info("[Chat] 去@提及后无正文，忽略: msgId={}, openId={}", messageId, openId);
                return;
            }
        }

        // 12-09-router（12-09 用户改需求：去掉 "/ai" 口令，@yixi即代答）：Router 实例群路径唯一
        // 入口——消息 @ 到yixi就转发。放在历史保存与 /供应商 等命令处理之前：群内普通消息
        // （没@yixi）对 Router 零副作用（不写历史、不触发确定性命令、裸@无正文也不回——防骚扰）。
        // 授权语义=「被 @ 到yixi」本身（跳过 S1 个人绑定门禁——否则同事全被"无权访问"拒死）；
        // 私聊 Router 仍走原实例语义（yixi自己调试用）。回复身份见 chat 完成段的 routerAsk 分支。
        boolean routerAsk = false;
        if (instance.isRouterMode() && "group".equals(chatType)) {
            RouterGate gate = decideRouterGate(instance.getRouterOwnerOpenId(), mentionedIds, senderType,
                    isText ? text : null, chatId, KbCatalogService.splitCodes(instance.getRouterAllChatIds())
                            .stream().collect(java.util.stream.Collectors.toSet()));
            if (!gate.pass()) {
                log.info("[Router][{}] 群消息忽略（未@yixi/无正文/发送方为机器人）: msgId={}", instanceId, messageId);
                return;
            }
            text = gate.query();
            routerAsk = true;
            log.info("[Router][{}] 命中代答: 提问者={}, 正文前60字={}", instanceId, openId, preview(gate.query(), 60));
        }

        // Workflow commands are deterministic application actions, never routed through Claude or shell.
        // 12-09-router：Router 代答消息绝不落入确定性命令分支（提问者不是yixi）
        if (isText && !routerAsk && (text.equals("/供应商") || text.startsWith("/供应商 "))) {
            try { replyText(instanceId, openId, chatType, chatId, supplierWorkflows.getObject().feishuReply(instanceId, openId, text)); }
            catch (IllegalArgumentException ex) { replyText(instanceId, openId, chatType, chatId, "待办处理失败：" + ex.getMessage()); }
            return;
        }

        // 保存用户消息到对话历史。saveChatMessage 内部已捕获 DB 异常（log.warn），
        // 此处再兜一层：历史丢一两条可接受，DB 故障静默杀死整条回复链路不可接受
        try {
            saveChatMessage(instanceId, openId, "user",
                    isText ? text : (isImage ? "[图片]" : "[表情包]"), chatType);
        } catch (Exception e) {
            log.error("[Chat] 保存对话历史失败（不影响本轮回复，继续处理）: instanceId={}, openId={}", instanceId, openId, e);
        }

        // 权限检查：允许的 openId 或实例配置的 openId；未绑定实例的 p2p 首聊自动绑定发送者并放行本轮
        // （S1，11-17-unblock-instance-chat：打破"唯一写入口被权限判定挡死"的出厂死锁；群聊不自动绑定）
        // 12-09-router：Router 代答的准入=decideRouterGate 的"@到yixi"本身，整体跳过 S1 判定与欢迎语
        if (!routerAsk) {
            AccessDecision access = decideAccess(ALLOWED_OPEN_IDS, instance.getAuthorizedOpenId(), openId, chatType);
            if (access == AccessDecision.AUTO_BIND) {
                access = autoBindFirstPrivateChatter(instance, openId) ? AccessDecision.ALLOW : AccessDecision.DENY;
            }
            if (access != AccessDecision.ALLOW) {
                log.info("[Chat][{}] 权限拒止: openId={}, chatType={}, 实例绑定={}", instanceId, openId, chatType,
                        preview(instance.getAuthorizedOpenId(), 40));
                replyText(instanceId, openId, chatType, chatId, "⛔ 无权访问此机器人。");
                return;
            }

            // 首次消息推送欢迎
            String greetKey = instanceId + ":" + openId;
            if (!greetedUsers.contains(greetKey)) {
                greetedUsers.add(greetKey);
                Mode mode = loadMode(openId, instance);
                String modeLabel = mode == Mode.CHAT ? "🤖 Claude 对话模式" : "🖥️ Shell 模式";
                replyText(instanceId, openId, chatType, chatId, "当前模式: " + modeLabel + "\n输入 /shell 或 /chat 切换模式");
            }
        }

        // 提前准备实例配置（命令处理如 /new 也需要正确的目录）
        String dir = instance.getClaudeWorkingDir();
        if (dir == null || dir.isBlank()) dir = instance.getShellWorkingDir();
        if (dir == null) dir = "";
        String model = instance.getClaudeModel();
        if (model == null) model = "";

        if (isText && !routerAsk && text.startsWith("/")) {
            try {
                if (handleCommand(instanceId, openId, chatType, chatId, text, instance, dir, model)) return;
            } catch (Exception e) {
                log.error("[Command] 命令处理异常: {}", text, e);
                replyText(instanceId, openId, chatType, chatId, "❌ 命令执行出错: " + e.getMessage());
                return;
            }
        }

        Mode mode = loadMode(openId, instance);
        if (mode == Mode.CHAT) {
            // ===== 媒体消息：下载图片并转成 image content block =====
            List<TerminalSession.ImageAttachment> images = List.of();
            if (isImage || isSticker) {
                String fileKey = extractMediaKey(rawContent, isImage ? "image_key" : "file_key");
                if (fileKey == null || fileKey.isBlank()) {
                    replyText(instanceId, openId, chatType, chatId, "❌ 无法解析" + (isImage ? "图片" : "表情包") + "资源。");
                    return;
                }
                MediaData media = downloadMedia(conn.httpClient, messageId, fileKey, isImage ? "image" : "file");
                if (media == null) {
                    replyText(instanceId, openId, chatType, chatId, isSticker
                            ? "😅 飞书接口暂不支持下载商店表情包资源。可以截图后以图片形式发给我，我就能看到啦。"
                            : "❌ 图片下载失败。请确认应用已开通「获取消息资源」权限（im:resource），且机器人与消息在同一会话中。");
                    return;
                }
                if (!media.mediaType.startsWith("image/")) {
                    replyText(instanceId, openId, chatType, chatId, "暂只支持图片类文件（收到的是 " + media.mediaType + "）。");
                    return;
                }
                if (media.bytes.length > MAX_IMAGE_BYTES) {
                    replyText(instanceId, openId, chatType, chatId, "❌ 图片过大（" + (media.bytes.length / 1024 / 1024) + "MB > 10MB），请压缩后重发。");
                    return;
                }
                images = List.of(new TerminalSession.ImageAttachment(
                        media.mediaType, java.util.Base64.getEncoder().encodeToString(media.bytes)));
                text = isSticker
                        ? "用户发来一个表情包，请理解表情包的画面内容和情绪，并作出回应。"
                        : "用户发来一张图片，请查看图片内容并作出回应。";
                log.info("[Chat][{}] 媒体消息: type={}, {}KB, mediaType={}",
                        instance.getName(), isImage ? "image" : "sticker", media.bytes.length / 1024, media.mediaType);
            }

            log.info("[Chat][{}] 调用 Claude: openId={}, dir={}, model={}, 图片={}张",
                    instance.getName(), openId, dir, model, images.size());
            // ②a 供应商知识库指针：拼在用户文本之后（图片消息则拼在说明文案之后），Shell/命令分支不经过这里
            String finalText = composePointers(buildSupplierPointers(instanceId), routerAsk
                    ? "〔Router 代答〕有人在群里 @ 了 yixi，你正以 yixi 的账号代答：回答直接发回本群，"
                    + "口语化自包含、可独立阅读，不要要求对方私聊或补充无法获取的上下文。\n问题：" + text : text);
            try {
                // 12-09-router：代答不走流式卡片（卡片是机器人身份）——等终局文本后以**yixi账号**
                // 引用回复原提问，结尾固定缀"（ai自动回复）"（用户 12-09 原话）。用户身份发不出去
                // （lark-cli 未登录/refresh 过期）→ 机器人身份兜底送达 + 卡点提示，回答绝不了空。
                if (routerAsk) {
                    String reply = claudeCodeService.chat(instanceId, openId, finalText, images, dir, model, TurnListener.NOOP);
                    String body = (reply == null || reply.isBlank()) ? "这条问题我暂时没生成回复，换个说法再问下？"
                            : reply.strip() + "\n\n（ai自动回复）";
                    LarkUserSend.Result r = LarkUserSend.replyMarkdown(messageId, body);
                    if (r.ok()) {
                        log.info("[Router][{}] 已以 yixi 账号代答（{}字）", instance.getName(), body.length());
                    } else {
                        log.warn("[Router][{}] 用户身份发送失败(可能未登录)，机器人兜底: {}", instance.getName(), r.brief());
                        replyText(instanceId, openId, chatType, chatId, r.needLogin()
                                ? body + "\n\n⏸ " + r.brief() + "——本条暂以机器人身份送达" : body);
                    }
                    saveChatMessage(instanceId, openId, "bot", reply, chatType);
                    skillHookService.onTurnCompleted(instanceId, text, reply);
                    return;
                }
                // 流式卡片控制器：CardKit 原地增量更新，完成判定由协议 result 事件驱动（零等待）
                boolean isGroup = "group".equals(chatType);
                StreamingCardController controller = new StreamingCardController(
                        conn.httpClient, isGroup ? "chat_id" : "open_id", isGroup ? chatId : openId);
                String reply = claudeCodeService.chat(instanceId, openId, finalText, images, dir, model, controller);
                log.info("[Chat][{}] Claude 轮次完成 ({}字, 卡片送达={})",
                        instance.getName(), reply != null ? reply.length() : 0, controller.isDelivered());
                if (controller.isDelivered()) {
                    // 卡片已承载完整回复，只补存历史记录
                    saveChatMessage(instanceId, openId, "bot", reply, chatType);
                } else if (reply != null && !reply.isBlank()) {
                    // 卡片通道完全失败的兜底：退回普通消息
                    replyText(instanceId, openId, chatType, chatId, reply);
                }
                // Skill 自进化 Hook：轮次完成后异步判定（内部吞异常，绝不影响对话链路）
                skillHookService.onTurnCompleted(instanceId, text, reply);
            } catch (Exception e) {
                log.error("[Chat][{}] Claude 调用异常", instance.getName(), e);
                replyText(instanceId, openId, chatType, chatId, "❌ Claude 调用失败: " + e.getMessage());
            }
        } else {
            if (!isText) {
                replyText(instanceId, openId, chatType, chatId, "🖥️ Shell 模式不支持图片消息，发送 /chat 切换到对话模式。");
                return;
            }
            log.info("[Shell][{}] 执行: openId={}, cmd={}", instance.getName(), openId, text);
            String output = shellService.execute(text);
            replyText(instanceId, openId, chatType, chatId, output);
        }
    }

    // ===== 供应商知识库指针（②a） =====

    /**
     * 取该实例绑定工作（ACTIVE+COMPLETED，updatedAt 新→旧）的知识底座指针文本，每工作一块：
     * WIKI 模式取 {@link SupplierWikiService#feishuPointer}，TEXT 模式取 {@link SupplierKbService#feishuKbPointer}。
     * 无绑定工作/服务不可用/任何异常 → 空列表（绝不注入、绝不影响对话主链路）。
     */
    private List<String> buildSupplierPointers(Long instanceId) {
        try {
            var jobs = supplierJobs.getObject()
                    .findByInstanceIdAndStatusInOrderByUpdatedAtDesc(instanceId, List.of("ACTIVE", "COMPLETED"));
            List<String> pointers = new java.util.ArrayList<>();
            Set<String> covered = new java.util.HashSet<>();
            for (var job : jobs) {
                covered.add(supplierKb.getObject().kbCode(job));
                String p = "WIKI".equals(job.getKnowledgeMode())
                        ? supplierWiki.getObject().feishuPointer(job)
                        : supplierKb.getObject().feishuKbPointer(job);
                if (p != null && !p.isBlank()) pointers.add(p);
            }
            // 12-08-llm-wiki：实例手动绑定的知识库（跨 job/临时需求的档案）——同一 kbCode 已被 job 指针
            // 覆盖则跳过防重复；任何异常整段静默降级（增强信息不得影响对话主链路，沿用既有纪律）
            try {
                var inst = botInstanceRepo.findById(instanceId).orElse(null);
                if (inst != null) {
                    for (String code : KbCatalogService.splitCodes(inst.getWikiCodes())) {
                        if (covered.contains(code)) continue;
                        String p = kbCatalog.getObject().bindingPointer(code);
                        if (p != null && !p.isBlank()) { pointers.add(p); covered.add(code); }
                    }
                }
            } catch (Exception e) {
                log.warn("[Chat][{}] 绑定 wiki 指针组装失败（本轮跳过）: {}", instanceId, e.getMessage());
            }
            return pointers;
        } catch (Exception e) {
            log.warn("[Chat][{}] 供应商指针组装失败（本轮不注入）: {}", instanceId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 纯组装函数（可单测）：把指针块拼到用户文本之后。
     * <ul>
     *   <li>无有效指针块 → 原文一字不动（绝不为空注入添加任何噪声）</li>
     *   <li>最多 {@link #POINTER_MAX_BLOCKS} 块，块序 = 入参序（调用方已按 updatedAt 新→旧排好）</li>
     *   <li>指针总长 ≤ {@link #POINTER_BUDGET_CHARS} 字符，超出的尾部块整块丢弃（不截半块）</li>
     *   <li>整段以「（系统注入，非用户消息）」标记开头，防 agent 把指针当作用户话语</li>
     * </ul>
     */
    static String composePointers(List<String> pointers, String userText) {
        String base = userText == null ? "" : userText;
        if (pointers == null || pointers.isEmpty()) return base;
        StringBuilder suffix = new StringBuilder();
        int blocks = 0;
        for (String p : pointers) {
            if (p == null || p.isBlank()) continue;
            if (blocks >= POINTER_MAX_BLOCKS) break;
            String block = (suffix.length() == 0 ? "" : "\n\n") + p.strip();
            if (suffix.length() + block.length() > POINTER_BUDGET_CHARS) break;   // 超预算：截掉尾部块
            suffix.append(block);
            blocks++;
        }
        if (suffix.length() == 0) return base;
        return base + "\n\n（系统注入，非用户消息）\n" + suffix;
    }

    // ===== 媒体下载与识别 =====

    private record MediaData(String mediaType, byte[] bytes) {}

    /** 从消息 content JSON 提取 image_key / file_key（对照 openclaw-lark converters/image.ts、sticker.ts） */
    private String extractMediaKey(String rawContent, String keyName) {
        try {
            JsonObject json = Jsons.DEFAULT.fromJson(rawContent, JsonObject.class);
            if (json != null && json.has(keyName)) return json.get(keyName).getAsString();
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 下载消息中的媒体资源（im.message.resource API，需 im:resource 权限）。
     * 注意：飞书 API 明确「暂不支持表情包资源下载」，sticker 会走 type=file 尝试，失败返回 null 由上层友好提示。
     */
    private MediaData downloadMedia(Client client, String messageId, String fileKey, String type) {
        try {
            var resp = client.im().messageResource().get(
                    com.lark.oapi.service.im.v1.model.GetMessageResourceReq.newBuilder()
                            .messageId(messageId)
                            .fileKey(fileKey)
                            .type(type)
                            .build());
            if (resp.getData() == null) {
                log.warn("[Media] 下载失败: code={}, msg={}, fileKey={}", resp.getCode(), resp.getMsg(), fileKey);
                return null;
            }
            byte[] bytes = resp.getData().toByteArray();
            String mediaType = detectMediaType(bytes, resp.getFileName());
            log.info("[Media] 下载成功: {}KB, mediaType={}, fileName={}", bytes.length / 1024, mediaType, resp.getFileName());
            return new MediaData(mediaType, bytes);
        } catch (Exception e) {
            log.warn("[Media] 下载异常: fileKey={}, {}", fileKey, e.getMessage());
            return null;
        }
    }

    /** 按魔数识别图片 MIME（飞书响应不一定带可靠文件名） */
    static String detectMediaType(byte[] b, String fileName) {
        if (b.length >= 4 && b[0] == (byte) 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length >= 3 && b[0] == (byte) 0xFF && b[1] == (byte) 0xD8 && b[2] == (byte) 0xFF) return "image/jpeg";
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') return "image/gif";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        if (fileName != null) {
            String lower = fileName.toLowerCase();
            if (lower.endsWith(".png")) return "image/png";
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
            if (lower.endsWith(".gif")) return "image/gif";
            if (lower.endsWith(".webp")) return "image/webp";
        }
        return "application/octet-stream";
    }

    private boolean handleCommand(Long instanceId, String openId, String chatType, String chatId, String text, BotInstance instance, String dir, String model) {
        String cmd = text.trim().toLowerCase();
        return switch (cmd) {
            case "/shell" -> {
                saveMode(openId, Mode.SHELL, instance);
                replyText(instanceId, openId, chatType, chatId, "🖥️ 已切换到 Shell 模式");
                yield true;
            }
            case "/chat" -> {
                saveMode(openId, Mode.CHAT, instance);
                replyText(instanceId, openId, chatType, chatId, "🤖 已切换到 Claude 对话模式");
                yield true;
            }
            case "/new" -> {
                claudeCodeService.newSession(instanceId, dir, model);
                replyText(instanceId, openId, chatType, chatId, "✨ 已开启新 session");
                yield true;
            }
            case "/sessions" -> {
                replyText(instanceId, openId, chatType, chatId, claudeCodeService.listSessions());
                yield true;
            }
            case "/reset", "/clear" -> {
                claudeCodeService.newSession(instanceId, dir, model);
                replyText(instanceId, openId, chatType, chatId, "Session 已重置 ✨");
                yield true;
            }
            case "/help" -> {
                Mode current = loadMode(openId, instance);
                String modeLabel = current == Mode.CHAT ? "🤖 Claude" : "🖥️ Shell";
                replyText(instanceId, openId, chatType, chatId, "当前模式: " + modeLabel + "\n\n/shell /chat /new /sessions /help");
                yield true;
            }
            default -> false;
        };
    }

    // ===== 模式持久化（按实例目录） =====

    private String getInstanceWorkDir(BotInstance instance) {
        String dir = instance.getClaudeWorkingDir();
        if (dir == null || dir.isBlank()) dir = instance.getShellWorkingDir();
        return dir != null ? dir : "";
    }

    private Mode loadMode(String openId, BotInstance instance) {
        String workDir = getInstanceWorkDir(instance);
        Optional<UserMode> existing = userModeRepo.findByOpenIdAndWorkingDir(openId, workDir);
        if (existing.isPresent()) {
            return "CHAT".equals(existing.get().getMode()) ? Mode.CHAT : Mode.SHELL;
        }
        return Mode.SHELL;
    }

    private void saveMode(String openId, Mode mode, BotInstance instance) {
        String workDir = getInstanceWorkDir(instance);
        Optional<UserMode> existing = userModeRepo.findByOpenIdAndWorkingDir(openId, workDir);
        if (existing.isPresent()) {
            UserMode um = existing.get();
            um.setMode(mode.name());
            um.setUpdatedAt(LocalDateTime.now());
            userModeRepo.save(um);
        } else {
            UserMode um = new UserMode();
            um.setOpenId(openId);
            um.setWorkingDir(workDir);
            um.setMode(mode.name());
            um.setUpdatedAt(LocalDateTime.now());
            userModeRepo.save(um);
        }
        log.info("[Mode] 保存: openId={}, dir={}, mode={}", openId, workDir, mode);
    }

    // ===== 回复消息（使用对应实例的 httpClient） =====

    /**
     * 主动向指定实例的某个用户推送文本（E2E 流水线终报等系统通知用）。
     * 连接不存在或 openId 为空时静默跳过。
     * <p>
     * 语义保持不变（尽力而为、不抛异常、不阻塞调用方）——需要把"为什么没发出去"落库展示的调用方
     * （如临时需求卡点通知，11-17-adhoc-blocker-notify 决策 4）请改用 {@link #notifyUserChecked}。
     */
    public void notifyUser(Long instanceId, String openId, String content) {
        NotifyResult result = notifyUserChecked(instanceId, openId, content);
        if (!result.ok()) log.warn("[Feishu] notifyUser 跳过: 实例 {} — {}", instanceId, result.reason());
    }

    /**
     * 推送结果：ok=false 时 {@code reason} 是可直接落库/上屏的人话原因。
     * 存在的理由：{@link #notifyUser} 对"实例未连接 / 未绑定 openId / 服务端拒收"一律静默 return，
     * 只留一行 WARN 日志；而卡点通知要求"绝不允许推送失败后用户毫不知情"，故把同一套判定结果返回给调用方。
     */
    public record NotifyResult(boolean ok, String reason) {
        public static final NotifyResult OK = new NotifyResult(true, "");
    }

    /**
     * {@link #notifyUser} 的"失败可见"版：投递路径、尽力而为、不抛异常、不阻塞——全部与 notifyUser 一致，
     * 唯一区别是把失败原因返回给调用方（调用方自行决定落库与展示）。
     */
    public NotifyResult notifyUserChecked(Long instanceId, String openId, String content) {
        if (instanceId == null) return new NotifyResult(false, "未绑定飞书实例");
        if (openId == null || openId.isBlank()) {
            return new NotifyResult(false, "该实例尚未绑定飞书私聊用户（先在飞书里私聊它一句完成绑定）");
        }
        if (!connections.containsKey(instanceId)) {
            log.warn("[Feishu] notifyUser 跳过: 实例 {} 未连接", instanceId);
            return new NotifyResult(false, "飞书实例未连接（长连接未建立或已断开）");
        }
        String failure = replyText(instanceId, openId, "p2p", "", content);
        return failure == null ? NotifyResult.OK : new NotifyResult(false, failure);
    }

    /** Unlike best-effort chat replies, workflow delivery must report provider failure to its outbox. */
    public void sendWorkflowNotice(Long instanceId, String openId, String content, String uuid) throws Exception {
        var connection = connections.get(instanceId);
        if (connection == null || connection.httpClient == null) throw new IllegalStateException("飞书实例未连接，通知保留待重试");
        // Text message limit is byte-based. Preserve the task URL/command even when the question is long.
        if (content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 28000) {
            int tail = content.lastIndexOf("\n打开工作台");
            content = content.substring(0, Math.min(5000, content.length())) + "\n（详情见工作台）" + (tail >= 0 ? content.substring(tail) : "");
        }
        var json = new JsonObject(); json.addProperty("text", content);
        var request = CreateMessageReq.newBuilder().receiveIdType("open_id")
                .createMessageReqBody(CreateMessageReqBody.newBuilder().receiveId(openId).uuid(uuid).msgType("text").content(json.toString()).build()).build();
        var response = connection.httpClient.im().message().create(request);
        if (!response.success()) throw new IllegalStateException("飞书发送失败 code=" + response.getCode() + ": " + response.getMsg());
    }

    /**
     * 发送文本（自动转卡片、超长自动拆分）。
     *
     * @return null = 全部拆分消息投递成功；非 null = 失败原因（人话，可直接落库/上屏）。
     *         既有调用方（飞书对话回复等）沿用"尽力而为"语义、忽略返回值即可，行为一字未变；
     *         只有需要把失败暴露给用户的 {@link #notifyUserChecked} 会读它。
     */
    private String replyText(Long instanceId, String openId, String chatType, String chatId, String content) {
        InstanceConnection conn = connections.get(instanceId);
        if (conn == null || conn.httpClient == null) {
            log.warn("[Feishu] replyText 跳过: instanceId={}, conn={}", instanceId, conn != null ? "有" : "null");
            return "飞书实例未连接（长连接未建立或已断开）";
        }

        // 保存机器人回复到对话历史
        saveChatMessage(instanceId, openId, "bot", content, chatType);

        // 群聊用 chat_id 回复，私聊用 open_id 回复
        boolean isGroup = "group".equals(chatType);
        String receiveId = isGroup ? chatId : openId;
        String receiveIdType = isGroup ? "chat_id" : "open_id";
        log.info("[Feishu] 发送回复: instanceId={}, receiveId={}, {}字", instanceId, receiveId, content.length());

        // 检测是否有选项
        List<CardBuilder.Option> options = CardBuilder.hasOptions(content)
                ? CardBuilder.extractOptions(content) : null;
        // 长文本自动拆分为多条卡片
        List<String> cardJsons = CardBuilder.buildCards(content, options);
        log.info("[Feishu] 发送 {} 条卡片消息{}", cardJsons.size(),
                options != null ? " (" + options.size() + " 个按钮)" : "");

        String failure = null;
        for (String cardJson : cardJsons) {
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType(receiveIdType)
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(receiveId)
                            .uuid(UUID.randomUUID().toString())
                            .msgType("interactive")
                            .content(cardJson)
                            .build())
                    .build();
            try {
                var resp = conn.httpClient.im().message().create(req);
                if (!resp.success()) {
                    log.error("[Feishu] 回复失败: code={}, msg={}", resp.getCode(), resp.getMsg());
                    if (failure == null) failure = "飞书发送失败 code=" + resp.getCode() + ": " + resp.getMsg();
                }
            } catch (Exception e) {
                log.error("[Feishu] 发送消息异常", e);
                if (failure == null) failure = "飞书发送异常: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }
        return failure;
    }

    private void saveChatMessage(Long instanceId, String openId, String role, String content, String chatType) {
        try {
            ChatMessage msg = new ChatMessage();
            msg.setInstanceId(instanceId);
            msg.setOpenId(openId);
            msg.setRole(role);
            msg.setContent(content);
            msg.setChatType(chatType);
            chatMessageRepo.save(msg);
        } catch (Exception e) {
            log.warn("[ChatHistory] 保存消息失败: {}", e.getMessage());
        }
    }

    private String extractText(String rawContent) {
        try {
            JsonObject json = Jsons.DEFAULT.fromJson(rawContent, JsonObject.class);
            if (json.has("text")) return json.get("text").getAsString();
            return null;
        } catch (Exception e) {
            return rawContent;
        }
    }

    // ===== 内部类 =====

    private static class InstanceConnection {
        volatile com.lark.oapi.ws.Client wsClient;
        final Client httpClient;
        final BotInstance instance;

        InstanceConnection(com.lark.oapi.ws.Client wsClient, Client httpClient, BotInstance instance) {
            this.wsClient = wsClient;
            this.httpClient = httpClient;
            this.instance = instance;
        }
    }
}
