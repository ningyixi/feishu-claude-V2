package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Router 私聊轮询单测（12-09-router）：解析纯函数 + pollOnce 状态机（cli/reply 全接缝，
 * 绝不触碰真实 lark-cli 与网络）。
 */
class RouterDmPollerTest {

    private static final String OWNER = "ou_yixi000000000000000000000001";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String NOW = LocalDateTime.now().format(TS);

    // ===== 纯函数 =====

    @Test
    void chatIdsOnlyUserP2p() {
        String json = """
                {"ok":true,"data":{"chats":[
                  {"chat_id":"oc_human","p2p_target_type":"user","chat_mode":"p2p"},
                  {"chat_id":"oc_bot","p2p_target_type":"bot"},
                  {"chat_id":"bad","p2p_target_type":"user"}]}}""";
        assertEquals(List.of("oc_human"), RouterDmPoller.parseUserChatIds(json));
        assertEquals(List.of(), RouterDmPoller.parseUserChatIds("garbage"));
    }

    @Test
    void aiRequestsFilterAllTheWrongOnes() {
        String json = """
                {"data":{"messages":[
                 {"message_id":"om_ask1","msg_type":"text","create_time":"%s","deleted":false,
                  "sender":{"id":"ou_asker","id_type":"open_id"},"content":"{\\"text\\":\\"/ai 报价单何时发\\"}"},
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
                 {"message_id":"om_img","msg_type":"image","create_time":"%s",
                  "sender":{"id":"ou_asker","id_type":"open_id"},"content":"{\\"image_key\\":\\"img_1\\"}"}
                ]}}""".formatted(NOW, NOW, OWNER, NOW, NOW, NOW, NOW, NOW, NOW);
        var asks = RouterDmPoller.parseAiRequests("oc_x", json, OWNER);
        assertEquals(2, asks.size(), "只余 正常提问 + 裸口令(用法提示)");
        assertEquals("报价单何时发", asks.get(0).query());
        assertEquals("", asks.get(1).query(), "裸 /ai=空正文哨兵");
        assertEquals("om_ask1", asks.get(0).msgId());
    }

    @Test
    void extractTextBothShapesAndFreshness() {
        assertEquals("hi", RouterDmPoller.extractText("{\"text\":\"hi\"}"));
        assertEquals("raw", RouterDmPoller.extractText("raw"));
        assertNull(RouterDmPoller.extractText(null));
        assertTrue(RouterDmPoller.isFresh(NOW));
        assertFalse(RouterDmPoller.isFresh("2026-01-01 10:00"));
        assertFalse(RouterDmPoller.isFresh("乱码"));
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
        assertEquals(List.of("im", "+chat-list", "--types=p2p", "--as", "user", "--format", "json"),
                RouterDmPoller.chatListArgs());
        assertTrue(RouterDmPoller.messagesArgs("oc_1").contains("oc_1"));
        // 12-09 argv 换行截断修复：正文走 --content JSON（Gson 转义后 argv 里无真换行，
        // Windows Java→node 传参会在真换行处截断——--text/--markdown 裸文本形态已废弃）
        var ra = LarkUserSend.replyArgs("om_ab12_34-56", "正文 & %VAR% <br>\n多行");
        assertEquals(List.of("im", "+messages-reply", "--message-id", "om_ab12_34-56",
                "--content", "{\"text\":\"正文 & %VAR% <br>\\n多行\"}", "--as", "user", "--format", "json"), ra);
        assertThrows(IllegalArgumentException.class, () -> LarkUserSend.replyArgs("bad id; rm -rf", "x"));
        assertThrows(IllegalArgumentException.class, () -> LarkUserSend.sendArgs("evil", "x"));
    }

    // ===== pollOnce 状态机 =====

    private RouterDmPoller harness(List<String> msgRounds, List<String[]> replies,
                                   List<String> claudePrompts, BotInstance router) {
        BotInstanceRepository repo = mock(BotInstanceRepository.class);
        when(repo.findAll()).thenReturn(router == null ? List.of() : List.of(router));
        ClaudeCodeService claude = mock(ClaudeCodeService.class);
        when(claude.chatInLane(anyString(), anyLong(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> { claudePrompts.add(inv.getArgument(2)); return "yixi最近不在，我代他回：周五前发你。"; });
        RouterDmPoller p = new RouterDmPoller(repo, claude);
        p.larkSelfId = () -> OWNER;   // pollOnce 排除"自己"用 lark 域 id（12-09 cross app 修复）
        String chats = """
                {"ok":true,"data":{"chats":[{"chat_id":"oc_1","p2p_target_type":"user"}]}}""";
        final int[] msgCalls = {0};
        p.cli = (args, to) -> {
            if (args.contains("+chat-list")) return chats;
            if (args.contains("+chat-messages-list"))
                return msgRounds.get(Math.min(msgCalls[0]++, msgRounds.size() - 1));   // 轮次耗尽后重复末轮
            return "";
        };
        p.replyFn = (msgId, body) -> { replies.add(new String[]{msgId, body}); return new LarkUserSend.Result(true, false, ""); };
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
        StringBuilder sb = new StringBuilder("{\"data\":{\"messages\":[");
        for (String id : ids) {
            sb.append("{\"message_id\":\"").append(id).append("\",\"msg_type\":\"text\",\"create_time\":\"")
              .append(NOW).append("\",\"sender\":{\"id\":\"ou_asker\",\"id_type\":\"open_id\"},")
              .append("\"content\":\"{\\\"text\\\":\\\"/ai 问题-").append(id).append("\\\"}\"},");
        }
        if (!ids.isEmpty()) sb.setLength(sb.length() - 1);
        return sb.append("]}}").toString();
    }

    @Test
    void firstScanSeedsOnlyThenNewMessagesAnsweredOnce() {
        // 第1轮：存在 om_old → 只种子化不回答；第2轮：新消息 om_new → 回答一次；第3轮：同消息不再回答
        List<String> rounds = List.of(msgs(List.of("om_old")), msgs(List.of("om_new", "om_old")));
        List<String[]> replies = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        RouterDmPoller p = harness(rounds, replies, prompts, routerOn());
        // harness 的按次回放只支持两轮内容；第三轮复用第二轮 → seen 应挡住重发
        assertEquals(0, p.pollOnce(), "首扫必须只登记");
        assertEquals(1, p.pollOnce(), "第二轮新提问回答一次");
        assertEquals(0, p.pollOnce(), "同一 message_id 永不再答（至多一次）");
        assertEquals(1, replies.size());
        assertTrue(replies.get(0)[1].endsWith("（ai自动回复）"), "固定后缀");
        assertTrue(prompts.get(0).contains("yixi 的身份"), "代答指令在场");
    }

    @Test
    void noRouterConfiguredZeroWork() {
        List<String[]> replies = new ArrayList<>();
        RouterDmPoller p = harness(List.of(msgs(List.of("om_a"))), replies, new ArrayList<>(), null);
        assertEquals(0, p.pollOnce());
        assertEquals(0, replies.size());
    }
}
