package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Router 私聊轮询单测（12-09-router）：解析纯函数 + pollOnce 状态机（cli/reply 全接缝，
 * 绝不触碰真实 lark-cli 与网络）。
 */
class RouterDmPollerTest {

    private static final String OWNER = "ou_yixi000000000000000000000001";
    private static final Instant START = Instant.parse("2026-12-10T10:00:15Z");
    private static final String NOW = "2026-12-10 18:00";

    // ===== 纯函数 =====

    @Test
    void chatIdsOnlyUserP2p() {
        String json = """
                {"ok":true,"data":{"chats":[
                  {"chat_id":"oc_human","p2p_target_type":"user","chat_mode":"p2p"},
                  {"chat_id":"oc_bot","p2p_target_type":"bot"},
                  {"chat_id":"bad","p2p_target_type":"user"}]}}""";
        assertEquals(List.of("oc_human"), RouterDmPoller.parseUserChatIds(JsonParser.parseString(json).getAsJsonObject()
                .getAsJsonObject("data").getAsJsonArray("chats")));
    }

    @Test
    void aiRequestsFilterAllTheWrongOnes() {
        String json = """
                {"data":{"messages":[
                 {"message_id":"om_ask1","msg_type":"text","create_time":"%s","deleted":false,
                  "sender":{"id":"ou_asker","id_type":"open_id"},"content":"{\\"text\\":\\"/AI 报价单何时发\\"}"},
                 {"message_id":"om_owner","msg_type":"text","create_time":"%s",
                  "sender":{"id":"%s","id_type":"open_id"},"content":"{\\"text\\":\\"/ai 自己发的\\"}"},
                 {"message_id":"om_plain","msg_type":"text","create_time":"%s",
                  "sender":{"id":"ou_asker","id_type":"open_id"},"content":"{\\"text\\":\\"在吗没口令\\"}"},
                 {"message_id":"om_bot","msg_type":"text","create_time":"%s",
                  "sender":{"id":"cli_a0fcea","id_type":"app_id"},"content":"{\\"text\\":\\"/ai bot消息\\"}"},
                 {"message_id":"om_del","msg_type":"text","create_time":"%s","deleted":true,
                  "sender":{"id":"ou_asker","id_type":"open_id"},"content":"{\\"text\\":\\"/ai 删掉的\\"}"},
                 {"message_id":"om_bare","msg_type":"text","create_time":"%s",
                  "sender":{"id":"ou_asker","id_type":"open_id"},"content":"{\\"text\\":\\"/ai\\"}"},
                 {"message_id":"om_agent","msg_type":"text","create_time":"%s",
                  "sender":{"id":"ou_agent","id_type":"open_id","is_agent":true},"content":"/ai AI 发送的"},
                 {"message_id":"om_img","msg_type":"image","create_time":"%s",
                  "sender":{"id":"ou_asker","id_type":"open_id"},"content":"{\\"image_key\\":\\"img_1\\"}"}
                ]}}""".formatted(NOW, NOW, OWNER, NOW, NOW, NOW, NOW, NOW, NOW);
        var asks = RouterDmPoller.parseAiRequests("oc_x", JsonParser.parseString(json).getAsJsonObject()
                .getAsJsonObject("data").getAsJsonArray("messages"), OWNER);
        assertEquals(2, asks.size(), "只余 正常提问 + 裸口令(用法提示)");
        assertEquals("报价单何时发", asks.get(0).query());
        assertEquals("", asks.get(1).query(), "裸 /ai=空正文哨兵");
        assertEquals("om_ask1", asks.get(0).msgId());
    }

    @Test
    void extractTextBothShapes() {
        assertEquals("hi", RouterDmPoller.extractText("{\"text\":\"hi\"}"));
        assertEquals("raw", RouterDmPoller.extractText("raw"));
        assertNull(RouterDmPoller.extractText(null));
    }

    @Test
    void authOpenIdParsedFromCliStatus() {
        assertEquals("ou_1dde4cf24d7864386c156c538d316097", LarkUserSend.parseAuthOpenId(
                "{\"identities\":{\"user\":{\"status\":\"needs_refresh\",\"openId\":\"ou_1dde4cf24d7864386c156c538d316097\"}}}".replace("ou_1dde4cf24d7864386c156c538d316097","ou_1dde4cf24d7864386c156c538d316097")));
        assertEquals("", LarkUserSend.parseAuthOpenId("{\"identities\":{}}"));
        assertEquals("", LarkUserSend.parseAuthOpenId("not json"));
    }

    @Test
    void pollOnceSkipsWhenLarkIdentityUnavailable() {
        List<String[]> replies = new ArrayList<>();
        RouterDmPoller p = harness(List.of(msgs(List.of("om_a"))), replies, new ArrayList<>(), routerOn());
        p.larkSelfId = () -> null;   // 未登录/CLI 坏 → 静默跳过并记错误，绝不误处理
        assertEquals(0, p.pollOnce());
        assertEquals(0, replies.size());
        assertFalse(((String) p.status().get("lastError")).isBlank(), "卡点记录在状态快照");
    }

    @Test
    void argvBuilders() {
        assertEquals(List.of("im", "+chat-list", "--types=p2p", "--sort", "active_time", "--page-size", "100",
                "--page-all", "--as", "user", "--format", "json"), RouterDmPoller.chatListArgs());
        assertEquals(List.of("im", "+chat-messages-list", "--chat-id", "oc_1", "--start", START.toString(),
                "--order", "asc", "--page-all", "--no-reactions", "--as", "user", "--format", "json"),
                RouterDmPoller.messagesArgs("oc_1", START));
        // 12-09 argv 换行截断修复：正文走 --content JSON（Gson 转义后 argv 里无真换行，
        // Windows Java→node 传参会在真换行处截断——--text/--markdown 裸文本形态已废弃）
        var ra = LarkUserSend.replyArgs("om_ab12_34-56", "正文 & %VAR% <br>\n多行");
        assertEquals(List.of("im", "+messages-reply", "--message-id", "om_ab12_34-56",
                "--content", "{\"text\":\"正文 & %VAR% <br>\\n多行\"}", "--as", "user", "--format", "json"), ra);
        assertThrows(IllegalArgumentException.class, () -> LarkUserSend.replyArgs("bad id; rm -rf", "x"));
        assertThrows(IllegalArgumentException.class, () -> LarkUserSend.sendArgs("evil", "x"));
    }

    // ===== pollOnce 状态机 =====

    private final List<RouterDispatchService> dispatchers = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void closeTransports() {
        dispatchers.forEach(RouterDispatchService::closeTransport);
    }

    private RouterDmPoller harness(List<String> msgRounds, List<String[]> replies,
                                   List<String> claudePrompts, BotInstance router, BotInstance... targets) {
        BotInstanceRepository repo = mock(BotInstanceRepository.class);
        when(repo.findAll()).thenReturn(router == null ? List.of() : List.of(router));
        ClaudeCodeService claude = mock(ClaudeCodeService.class);
        when(claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> { claudePrompts.add(inv.getArgument(2)); return "yixi最近不在，我代他回：周五前发你。"; });
        if (router != null) when(repo.findById(router.getId())).thenReturn(Optional.of(router));
        for (BotInstance target : targets) {
            when(repo.findById(target.getId())).thenReturn(Optional.of(target));
        }
        RouterDispatchService dispatch = new RouterDispatchService(repo, claude, mock(InstanceKnowledgePointers.class), mock(com.lark.oapi.sample.ws.repository.RouterQaLogRepository.class));
        dispatchers.add(dispatch);
        RouterDmPoller p = new RouterDmPoller(repo, dispatch, Clock.fixed(START, ZoneOffset.UTC));
        p.replies = Runnable::run;
        p.larkSelfId = () -> OWNER;   // pollOnce 排除"自己"用 lark 域 id（12-09 cross app 修复）
        String chats = """
                {"ok":true,"data":{"chats":[{"chat_id":"oc_1","p2p_target_type":"user"}]}}""";
        final int[] msgCalls = {0};
        p.cli = (args, to) -> {
            if (args.contains("+chat-list")) return ok(chats);
            if (args.contains("+chat-messages-list"))
                return ok(msgRounds.get(Math.min(msgCalls[0]++, msgRounds.size() - 1)));   // 轮次耗尽后重复末轮
            throw new AssertionError(args);
        };
        p.replyFn = (msgId, body) -> { replies.add(new String[]{msgId, body}); return new LarkUserSend.Result(true, false, ""); };
        p.ackFn = (msgId, body) -> new LarkUserSend.Result(true, false, "");   // 占位默认吞掉，单独用例再挂捕获
        return p;
    }

    private BotInstance routerOn() {
        BotInstance r = new BotInstance();
        r.setId(99L);
        r.setRouterMode(true);
        r.setRouterOwnerOpenId(OWNER);
        r.setEnabled(true);
        r.setClaudeWorkingDir("D:/router");
        r.setClaudeModel("qwen3.8-flash-anthropic");
        return r;
    }

    private static String msgs(List<String> ids) {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"data\":{\"messages\":[");
        for (String id : ids) {
            sb.append("{\"message_id\":\"").append(id).append("\",\"msg_type\":\"text\",\"create_time\":\"")
              .append(NOW).append("\",\"sender\":{\"id\":\"ou_asker\",\"id_type\":\"open_id\"},")
              .append("\"content\":\"{\\\"text\\\":\\\"/ai 问题-").append(id).append("\\\"}\"},");
        }
        if (!ids.isEmpty()) sb.setLength(sb.length() - 1);
        return sb.append("]}}").toString();
    }

    private static LarkUserSend.CliResult ok(String json) {
        return new LarkUserSend.CliResult(json, "", 0);
    }

    @Test
    void firstScanAnswersNewChatAndNextScanDeduplicates() {
        List<String[]> replies = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        var p = harness(List.of(msgs(List.of("om_first"))), replies, prompts, routerOn());
        var cli = p.cli;
        p.cli = (args, timeout) -> {
            if (args.contains("+chat-messages-list")) {
                assertEquals(START.toString(), args.get(args.indexOf("--start") + 1));
            }
            return cli.run(args, timeout);
        };
        assertEquals(1, p.pollOnce());
        assertEquals(0, p.pollOnce());
        assertEquals(1, replies.size());
        assertTrue(replies.getFirst()[1].endsWith("（ai自动回复）"));
        assertTrue(prompts.getFirst().contains("yixi 的身份"));
    }

    @Test
    void selectedInstanceReplyGoesBackToOriginalPrivateMessage() {
        BotInstance router = routerOn();
        router.setRouterTargets("7: 采购助手");
        BotInstance target = new BotInstance();
        target.setId(7L);
        target.setClaudeWorkingDir("D:/purchasing");
        List<String[]> replies = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        String json = msgs(List.of("om_first")).replace("问题-om_first", "[采购助手] 报价进展");
        var poller = harness(List.of(json), replies, prompts, router, target);

        assertEquals(1, poller.pollOnce());
        assertEquals("om_first", replies.getFirst()[0]);
        assertTrue(replies.getFirst()[1].contains("周五前发你"));
        assertTrue(prompts.getFirst().endsWith("问题：报价进展"));
    }

    @Test
    void rotatesPastFirstEightChats() {
        var p = harness(List.of(), new ArrayList<>(), new ArrayList<>(), routerOn());
        var chatList = IntStream.range(0, 12)
                .mapToObj(i -> "{\"chat_id\":\"oc_" + i + "\",\"p2p_target_type\":\"user\"}")
                .collect(Collectors.joining(",", "{\"ok\":true,\"data\":{\"chats\":[", "]}}"));
        List<String> scanned = new ArrayList<>();
        p.cli = (args, timeout) -> {
            if (args.contains("+chat-list")) return ok(chatList);
            scanned.add(args.get(args.indexOf("--chat-id") + 1));
            return ok(msgs(List.of()));
        };
        p.pollOnce();
        assertEquals(List.of("oc_0", "oc_1", "oc_2", "oc_3", "oc_4", "oc_5", "oc_6", "oc_7"), scanned);
        scanned.clear();
        p.pollOnce();
        assertEquals(List.of("oc_0", "oc_1", "oc_2", "oc_3", "oc_8", "oc_9", "oc_10", "oc_11"), scanned);
    }

    @Test
    void scanAndReplyFailuresRemainVisible() {
        var p = harness(List.of(msgs(List.of("om_failed"))), new ArrayList<>(), new ArrayList<>(), routerOn());
        var cli = p.cli;
        p.cli = (args, timeout) -> new LarkUserSend.CliResult("", """
                {"ok":false,"error":{"type":"permission","message":"missing im scope"}}
                """, 1);
        assertEquals(0, p.pollOnce());
        assertTrue(p.status().get("lastError").toString().contains("missing im scope"));
        assertEquals("", p.status().get("lastPollAt"));

        p.cli = cli;
        p.replyFn = (id, body) -> LarkUserSend.Result.fail("reply blocked");
        assertEquals(1, p.pollOnce());
        var err = p.status().get("lastError").toString();
        assertTrue(err.contains("reply blocked"));
        assertFalse(err.contains("missing im scope"));
        assertEquals(0, p.pollOnce());
        assertEquals(err, p.status().get("lastError"));
        assertEquals(0, p.status().get("processedTotal"));
    }

    @Test
    void queueRejectionLeavesMessageAvailableForNextScan() {
        List<String[]> replies = new ArrayList<>();
        var p = harness(List.of(msgs(List.of("om_first"))), replies, new ArrayList<>(), routerOn());
        p.replies = task -> { throw new RejectedExecutionException(); };
        assertEquals(0, p.pollOnce());
        assertTrue(replies.isEmpty());
        p.replies = Runnable::run;
        assertEquals(1, p.pollOnce());
        assertEquals(1, replies.size());
    }

    @Test
    void cliRequiresAnExplicitSuccessResult() {
        assertTrue(LarkUserSend.classify("{\"ok\":true}", "", 0).ok());
        assertFalse(LarkUserSend.classify("{\"ok\":true}", "", 1).ok());
        assertFalse(LarkUserSend.classify("{\"ok\":false}", "", 0).ok());
        assertFalse(LarkUserSend.classify("", "", 0).ok());
    }

    @Test
    void noRouterConfiguredZeroWork() {
        List<String[]> replies = new ArrayList<>();
        RouterDmPoller p = harness(List.of(msgs(List.of("om_a"))), replies, new ArrayList<>(), null);
        assertEquals(0, p.pollOnce());
        assertEquals(0, replies.size());
    }

    // ===== 12-10 送达重试：偶发发送失败不该吞掉代答（孙炫荣 10:10 漏答复盘） =====

    @Test
    void sendFailureRetriesUpToThreeTimesThenMarksLedger() {
        var repo = mock(com.lark.oapi.sample.ws.repository.BotInstanceRepository.class);
        BotInstance router = new BotInstance();
        router.setId(99L); router.setRouterMode(true); router.setName("R"); router.setRouterOwnerOpenId(OWNER);
        router.setEnabled(true);
        when(repo.findAll()).thenReturn(List.of(router));
        when(repo.findById(99L)).thenReturn(java.util.Optional.of(router));
        var claudeSvc = mock(ClaudeCodeService.class);
        when(claudeSvc.chatInLane(anyString(), anyLong(), anyString(), anyString(), any(), any())).thenReturn("答案");
        String chats = "{\"ok\":true,\"data\":{\"chats\":[{\"chat_id\":\"oc_retry\",\"p2p_target_type\":\"user\"}]}}";

        // 场景1：前2次失败第3次成功 → 送达成功且账上无 sendError
        var qaLogs = mock(com.lark.oapi.sample.ws.repository.RouterQaLogRepository.class);
        RouterDmPoller p = new RouterDmPoller(repo, new RouterDispatchService(repo, claudeSvc, mock(InstanceKnowledgePointers.class), qaLogs));
        p.larkSelfId = () -> OWNER;
        p.replies = Runnable::run;
        final int[] calls = {0};
        p.replyFn = (mid, body) -> { calls[0]++; return calls[0] >= 3 ? new LarkUserSend.Result(true, false, "") : LarkUserSend.Result.fail("exit=255 偶发崩溃"); };
        p.cli = (args, to) -> new LarkUserSend.CliResult(args.contains("+chat-list") ? chats : MSGS, "", 0);
        assertEquals(1, p.pollOnce());
        assertEquals(3, calls[0], "前两次失败应重试到第三次");
        var cap = ArgumentCaptor.forClass(com.lark.oapi.sample.ws.model.entity.RouterQaLog.class);
        verify(qaLogs, atLeastOnce()).save(cap.capture());
        assertTrue(cap.getAllValues().stream().allMatch(r -> r.getSendError().isEmpty()), "最终成功不应标记送达失败");

        // 场景2：3次全失败 → 问答账上能看到 sendError
        var qaLogs2 = mock(com.lark.oapi.sample.ws.repository.RouterQaLogRepository.class);
        var logRow = new com.lark.oapi.sample.ws.model.entity.RouterQaLog();
        logRow.setQuestion("hi");
        when(qaLogs2.findTop1ByRouterIdAndQuestionOrderByIdDesc(anyLong(), anyString())).thenReturn(java.util.Optional.of(logRow));
        RouterDmPoller p2 = new RouterDmPoller(repo, new RouterDispatchService(repo, claudeSvc, mock(InstanceKnowledgePointers.class), qaLogs2));
        p2.larkSelfId = () -> OWNER;
        p2.replies = Runnable::run;
        p2.replyFn = (mid, body) -> LarkUserSend.Result.fail("持续崩溃");
        p2.cli = (args, to) -> new LarkUserSend.CliResult(args.contains("+chat-list") ? chats : MSGS, "", 0);
        p2.pollOnce();
        assertTrue(logRow.getSendError().contains("持续崩溃"), "重试耗尽必须把送达失败写进问答账，实际=" + logRow.getSendError());
    }

    private static final String MSGS = "{\"ok\":true,\"data\":{\"messages\":[{\"message_id\":\"om_retry1\",\"msg_type\":\"text\",\"create_time\":\""
            + NOW + "\",\"sender\":{\"id\":\"ou_asker\",\"id_type\":\"open_id\"},\"content\":\"{\\\"text\\\":\\\"/ai hi\\\"}\"}]}}";

    // ===== 12-10 占位秒回 =====

    @Test
    void ackPlaceholderSentOncePerAskBeforeAnswer() {
        List<String[]> acks = new ArrayList<>();
        var p = harness(List.of(msgs(List.of("om_ack1"))), new ArrayList<>(), new ArrayList<>(), routerOn());
        p.ackFn = (id, body) -> { acks.add(new String[]{id, body}); return new LarkUserSend.Result(true, false, ""); };
        assertEquals(1, p.pollOnce());
        assertEquals(1, acks.size(), "占位秒回应恰好一条");
        assertEquals("om_ack1", acks.get(0)[0]);
        assertTrue(acks.get(0)[1].startsWith("🤔 收到"), "占位文案");
    }

    @Test
    void placeholderIsShortQuotedAndSuffixed() {
        assertEquals("🤔 收到，正在查「看看mews的实时接口的测试要求」，稍等～", RouterDmPoller.placeholderText("看看mews的实时接口的测试要求"));
        String longQ = "这个".repeat(30);
        String ph = RouterDmPoller.placeholderText(longQ);
        assertTrue(ph.contains("…"), "超长问题截断加省略号");
        assertNull(RouterDmPoller.placeholderText("  "));
    }

    // ===== 12-11 B方案：白名单群轮询（用户身份，@我和@都回） =====

    private static com.google.gson.JsonArray jarr(String json) {
        return com.google.gson.JsonParser.parseString(json).getAsJsonArray();
    }

    @Test
    void groupParserTriggersOnMentionMeAndAll() {
        String gmsgs = "[{\"message_id\":\"om_g1\",\"msg_type\":\"text\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"@_user_1 明天能给我报价吗\","
                + "\"mentions\":[{\"id\":\"" + OWNER + "\",\"key\":\"@_user_1\",\"name\":\"宁亦锡\"}]},"
                + "{\"message_id\":\"om_g2\",\"msg_type\":\"text\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"@_all 周会改到三点\","
                + "\"mentions\":[{\"id\":\"\",\"key\":\"@_all\",\"name\":\"所有人\"}]},"
                + "{\"message_id\":\"om_g3\",\"msg_type\":\"text\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},\"content\":\"随便聊聊\","
                + "\"mentions\":[]},"
                + "{\"message_id\":\"om_g4\",\"msg_type\":\"text\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"" + OWNER + "\",\"id_type\":\"open_id\"},"
                + "\"content\":\"@_user_1 自@\",\"mentions\":[{\"id\":\"" + OWNER + "\",\"name\":\"宁亦锡\"}]},"
                + "{\"message_id\":\"om_g5\",\"msg_type\":\"text\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"@_user_1 \",\"mentions\":[{\"id\":\"" + OWNER + "\",\"name\":\"宁亦锡\"}]}]";
        List<RouterDmPoller.DmAsk> asks = RouterDmPoller.parseGroupMentions("oc_g", jarr(gmsgs), OWNER);
        assertEquals(1, asks.size(), "12-12 语义：只回真@我(om_g1)；@所有人(om_g2)、无@、自己发的、裸@ 都不回");
        assertEquals("om_g1", asks.get(0).msgId());
        assertEquals("明天能给我报价吗", asks.get(0).query(), "@词剥净");
        assertTrue(asks.get(0).group());
    }

    @Test
    void renderedAtAllAloneNeverTriggers() {
        String m = "[{\"message_id\":\"om_g6\",\"msg_type\":\"text\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},\"content\":\"@所有人 注意发布窗口\"}]";
        assertEquals(0, RouterDmPoller.parseGroupMentions("oc_g", jarr(m), OWNER).size(),
                "12-12 用户明确要求：@所有人 即便在白名单群也不代答");
    }

    @Test
    void atAllPlusAtMeStillTriggersOnMe() {
        String m = "[{\"message_id\":\"om_g7\",\"msg_type\":\"text\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"@所有人 @_user_1 顺便帮看下发布窗口\","
                + "\"mentions\":[{\"id\":\"\",\"key\":\"@_all\",\"name\":\"所有人\"},"
                + "{\"id\":\"" + OWNER + "\",\"key\":\"@_user_1\",\"name\":\"宁亦锡\"}]}]";
        List<RouterDmPoller.DmAsk> asks = RouterDmPoller.parseGroupMentions("oc_g", jarr(m), OWNER);
        assertEquals(1, asks.size(), "既@所有人又@我 → 因@我而回");
        assertEquals("顺便帮看下发布窗口", asks.get(0).query());
    }

    @Test
    void pollOnceScansWhitelistedGroupChats() {
        BotInstance router = routerOn();
        router.setRouterAllChatIds("oc_group_x");
        List<String[]> out = new ArrayList<>();
        var p = harness(List.of(msgs(List.of("om_dm_empty"))), out, new ArrayList<>(), router);
        p.cli = (args, to) -> {
            if (args.contains("+chat-list")) return ok(chatsOne());
            if (args.contains("oc_group_x")) return ok(groupMsgRound());
            return ok(msgs(List.of()));
        };
        int queued = p.pollOnce();
        assertEquals(1, queued, "白名单群里@yixi的消息应入队");
        assertEquals("om_gd1", out.get(0)[0], "回复目标=该群消息");
    }

    private static String chatsOne() {
        return "{\"ok\":true,\"data\":{\"chats\":[{\"chat_id\":\"oc_1\",\"p2p_target_type\":\"user\"}]}}";
    }

    private static String groupMsgRound() {
        return "{\"ok\":true,\"data\":{\"messages\":[{\"message_id\":\"om_gd1\",\"msg_type\":\"text\",\"create_time\":\""
                + NOW + "\",\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"@_user_1 mews什么时候提测\","
                + "\"mentions\":[{\"id\":\"" + OWNER + "\",\"key\":\"@_user_1\",\"name\":\"宁亦锡\"}]}]}}";
    }

    // ===== 12-11 多模态：文字+图片(post) =====

    @Test
    void postParserExtractsTextAndImageKeys() {
        String rendered = "标题行\n/ai 这张图是什么颜色![Image](img_v3_a1)中间![Image](img_v3_b2)";
        assertEquals(java.util.List.of("img_v3_a1", "img_v3_b2"), RouterDmPoller.postImgKeys(rendered));
        assertTrue(RouterDmPoller.stripPostImgs(rendered).contains("这张图是什么颜色"), "剥图留文");
        assertFalse(RouterDmPoller.stripPostImgs(rendered).contains("img_v3"), "图标记全剥净");
    }

    @Test
    void dmPostWithImageTriggersAndSendsLocalPathsToClaude() {
        List<String[]> out = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        String postMsg = "[{\"message_id\":\"om_post1\",\"msg_type\":\"post\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"周报\n/ai 这个报错什么意思![Image](img_err01)\"}]";
        var p = harness(List.of("{\"ok\":true,\"data\":{\"messages\":" + postMsg + "}}"), out, prompts, routerOn());
        p.imgDl = (mid, key) -> "D:/data/router-img/" + mid + "-" + key + ".png";
        assertEquals(1, p.pollOnce(), "post未触发? status=" + p.status());
        assertEquals("om_post1", out.get(0)[0]);
        assertTrue(prompts.get(0).contains("这个报错什么意思"), "标题行不干扰问题提取: " + prompts.get(0));
        assertTrue(prompts.get(0).contains("img_err01.png"), "本地图片路径注入提示词");
        assertTrue(prompts.get(0).contains("Read 工具"), "指引 Claude 读图");
    }

    @Test
    void dmPostImageOnlyStillAnswers() {
        List<String[]> out = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        String postMsg = "[{\"message_id\":\"om_post2\",\"msg_type\":\"post\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"/ai ![Image](img_only1)\"}]";
        var p = harness(List.of("{\"ok\":true,\"data\":{\"messages\":" + postMsg + "}}"), out, prompts, routerOn());
        p.imgDl = (mid, key) -> "D:/x/" + key + ".png";
        assertEquals(1, p.pollOnce());
        assertTrue(prompts.get(0).contains("只发了图片") || prompts.get(0).contains("img_only1.png"), "只发图也要作答");
    }

    @Test
    void groupPostMentionTriggersWithImages() {
        List<String[]> out = new ArrayList<>();
        BotInstance router = routerOn();
        router.setRouterAllChatIds("oc_gpost");
        var p = harness(List.of(msgs(List.of("om_none"))), out, new ArrayList<>(), router);
        String gp = "{\"ok\":true,\"data\":{\"messages\":[{\"message_id\":\"om_gp\",\"msg_type\":\"post\",\"create_time\":\"" + NOW + "\","
                + "\"sender\":{\"id\":\"ou_friend\",\"id_type\":\"open_id\"},"
                + "\"content\":\"@宁亦锡 看下这个界面![Image](img_gp1)\","
                + "\"mentions\":[{\"id\":\"" + OWNER + "\",\"name\":\"宁亦锡\"}]}]}}";
        p.cli = (args, to) -> args.contains("+chat-list") ? ok(chatsOne()) : (args.contains("oc_gpost") ? ok(gp) : ok(msgs(List.of())));
        p.imgDl = (mid, key) -> "D:/g/" + key + ".png";
        assertEquals(1, p.pollOnce(), "群里富文本@我+图 应触发");
        assertEquals("om_gp", out.get(0)[0]);
    }
}
