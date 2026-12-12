package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class RouterDispatchService {
    static final String UNAVAILABLE = "这条我暂时答不上来，等 yixi 本人看下～";
    private static final int MAX_CONFIG_LENGTH = 4000;
    private static final Pattern ALIAS = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N} _.-]{0,39}");
    private static final Pattern EXPLICIT = Pattern.compile("^\\[([^\\]\\r\\n]+)](?!\\()\\s*([\\s\\S]*)$");
    private static final Pattern ADDRESS = Pattern.compile(
            "^(?:请\\s*)?(?:我想(?:和|跟|找|了解)|帮我(?:问(?:一下)?|查(?:一下)?|找|转给)|问(?:一下)?|查(?:一下)?|看(?:看|一下)|了解|找|转给|让|请)\\s*"
                    + "|^(?:please\\s+)?(?:ask|talk to|send to)\\s+", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME_SEPARATOR = Pattern.compile("^\\s*(?:[:,，、：]|请|帮我|给我|查一下|的|进度|进展|报价|状态|怎么样|如何|怎么)");

    private static final String ROLE = "供应商开发|供应商对接|供应商接入|直连开发|供应商|直连|对接|接入|开发|实例"
            + "|\\b(?:supplier development|supplier integration|supplier)\\b";
    private static final String NAME_GAP = "[\\s:：._·—–-]*";
    private static final Pattern ROLE_PREFIX = Pattern.compile("^(?:(?:" + ROLE + ")" + NAME_GAP + ")+");
    private static final Pattern ROLE_SUFFIX = Pattern.compile("(?:" + NAME_GAP + "(?:" + ROLE + "))+$");

    private final RouterA2aTransport a2a = new RouterA2aTransport();
    private final BotInstanceRepository instances;
    private final ClaudeCodeService claude;
    private final InstanceKnowledgePointers pointers;
    private final com.lark.oapi.sample.ws.repository.RouterQaLogRepository qaLogs;

    RouterDispatchService(BotInstanceRepository instances, ClaudeCodeService claude, InstanceKnowledgePointers pointers,
                          com.lark.oapi.sample.ws.repository.RouterQaLogRepository qaLogs) {
        this.instances = instances;
        this.claude = claude;
        this.pointers = pointers;
        this.qaLogs = qaLogs;
    }

    @jakarta.annotation.PreDestroy
    void closeTransport() {
        a2a.close();
    }

    public record TargetOption(Long id, String name, boolean enabled) {}

    public List<TargetOption> options() {
        return instances.findAll().stream()
                .filter(instance -> !instance.isRouterMode())
                .sorted(Comparator.comparing(BotInstance::getId))
                .map(instance -> new TargetOption(instance.getId(), instance.getName(), instance.isEnabled()))
                .toList();
    }

    /** Protocol-only probe. No user-supplied question or model execution, even for enabled instances. */
    public boolean checkA2a(long targetId) {
        if (targetId <= 0 || instances.findById(targetId).filter(t -> !t.isRouterMode()).isEmpty()) return false;
        String result = a2a.send(targetId, "ping", text -> {
            if (!"ping".equals(text)) return null;
            return instances.findById(targetId).filter(t -> !t.isRouterMode())
                    .map(t -> "pong:" + t.getId()).orElse(null);
        });
        return ("pong:" + targetId).equals(result);
    }

    public void validateTargets(String config) {
        Set<Long> requested = parseTargets(config).ids();
        if (requested.isEmpty()) return;
        Set<Long> available = instances.findAllById(requested).stream()
                .filter(instance -> !instance.isRouterMode())
                .map(BotInstance::getId).collect(Collectors.toSet());
        if (!available.containsAll(requested)) {
            throw new IllegalArgumentException("转发目标中有不存在的实例，或把 Router 本身设成了目标");
        }
    }

    /** The origin is supplied by the transport. It never comes from the prompt. */
    String answer(Long routerId, String channel, String chatId, String sender, String question) {
        return answer(routerId, channel, chatId, sender, question, List.of());
    }

    /** 12-11 多模态：imgPaths=已下载到本地磁盘的图片绝对路径（Claude Read 工具可读） */
    String answer(Long routerId, String channel, String chatId, String sender, String question, List<String> imgPaths) {
        Outcome out = answerInner(routerId, channel, chatId, sender, question, imgPaths);
        recordQa(routerId, channel, sender, question, out);   // 记账失败绝不影响代答（recordQa 内吞异常）
        return out.answer();
    }

    /** 代答结果 + 落账用元数据 */
    record Outcome(String answer, String targetName, boolean answered) {}

    private Outcome answerInner(Long routerId, String channel, String chatId, String sender, String question, List<String> imgPaths) {
        BotInstance router = instances.findById(routerId).filter(BotInstance::isRouterMode)
                .filter(BotInstance::isEnabled).orElse(null);
        if (router == null) return new Outcome(UNAVAILABLE, "（Router未配置）", false);

        TargetConfig config = parseTargets(router.getRouterTargets());
        Map<String, Set<Long>> aliases = config.ids().isEmpty() ? Map.of()
                : withInstanceNames(config, instances.findAllById(config.ids()));
        Route route = resolve(aliases, question);
        if (route.notice() != null) return new Outcome(route.notice(), "（未转发）", false);
        BotInstance target = route.targetId() == null ? router : instances.findById(route.targetId())
                .filter(instance -> instance.isEnabled() && !instance.isRouterMode()).orElse(null);
        if (target == null) return new Outcome("指定的实例当前不可用，请换一个实例或稍后再试。", "（目标不可用）", false);

        String lane = String.join(":", "router", routerId.toString(), channel, chatId, sender, target.getId().toString());
        String reply = route.targetId() == null
                ? runAgent(router, lane, route.question(), imgPaths)
                : a2a.send(target.getId(), route.question(), text -> {
                    // Recheck the saved grants on receipt. A removal or pause must win over an in-flight route.
                    boolean allowed = instances.findById(routerId).filter(BotInstance::isRouterMode)
                            .filter(BotInstance::isEnabled)
                            .map(r -> parseTargets(r.getRouterTargets()).ids().contains(target.getId())).orElse(false);
                    if (!allowed) return null;
                    return instances.findById(target.getId()).filter(t -> t.isEnabled() && !t.isRouterMode())
                            .map(t -> runAgent(t, lane, text, imgPaths)).orElse(null);
                });
        if (reply == null || reply.isBlank() || reply.startsWith("❌ Claude 对话失败:"))
            return new Outcome(UNAVAILABLE, target.getName(), false);
        return new Outcome(reply.strip(), target.getName(), true);
    }

    private String runAgent(BotInstance target, String lane, String question, List<String> imgPaths) {
        String directory = target.getClaudeWorkingDir();
        if (directory == null || directory.isBlank()) directory = target.getShellWorkingDir();
        String prompt = "〔Router 代答〕请以 yixi 的身份直接回答飞书提问，只输出回复正文本身："
                + "禁止添加\"飞书回复内容\"\"可直接发出\"之类的框架语或说明，禁止开头放 --- 分隔线，"
                + "禁止解释你在做什么。内容应能独立阅读。\n问题：" + question;
        if (!imgPaths.isEmpty()) {
            prompt = prompt + "\n〔附件〕用户随消息发了 " + imgPaths.size() + " 张图片，已存本地，用 Read 工具查看后结合图片回答：" + String.join("；", imgPaths);
        }
        String input = InstanceKnowledgePointers.composePointers(pointers.buildSupplierPointers(target.getId()), prompt);
        return claude.chatInLane(lane, target.getId(), input, directory, target.getClaudeModel(), TurnListener.NOOP);
    }

    /** 送达失败回写最近一条账（12-10）：答案生成了但没发出去，页面上必须看得见 */
    void recordSendFailure(Long routerId, String question, String error) {
        try {
            var row = qaLogs.findTop1ByRouterIdAndQuestionOrderByIdDesc(routerId, question == null ? "" : question)
                    .orElse(null);
            if (row == null) return;
            String mark = error == null ? "发送失败" : error;
            row.setSendError(mark.length() > 900 ? mark.substring(0, 900) + "…" : mark);
            qaLogs.save(row);
        } catch (RuntimeException e) {
            System.err.println("[RouterQa] 送达失败回写异常: " + e.getMessage());
        }
    }

    /** 每次问答落一行账；任何异常吞掉（留档失败 ≠ 不回答） */
    private void recordQa(Long routerId, String channel, String sender, String question, Outcome out) {
        try {
            com.lark.oapi.sample.ws.model.entity.RouterQaLog row = new com.lark.oapi.sample.ws.model.entity.RouterQaLog();
            row.setChannel(channel == null ? "dm" : channel);
            row.setRouterId(routerId);
            row.setSender(sender == null || sender.isBlank() ? "（未知）" : sender);
            row.setQuestion(question == null ? "" : question);
            row.setAnswer(out.answer());
            row.setTargetName(out.targetName());
            row.setAnswered(out.answered());
            qaLogs.save(row);
        } catch (RuntimeException e) {
            System.err.println("[RouterQa] 问答落档失败（不影响代答）: " + e.getMessage());
        }
    }

    static String replyBody(String answer) {
        return stripReplyPreamble(answer) + "\n\n（ai自动回复）";
    }

    /**
     * 剥离模型不听话时残留的"框架头"（12-10 孙炫荣案：目标实例会话惯例泄漏出
     * 「飞书回复内容（可直接发出）：\n\n---」前缀）。只削头部：循环删「框架语行 / 纯---分隔线 / 空行」，
     * 遇到第一行正文即停——绝不碰正文内部的分隔线与内容。
     */
    static String stripReplyPreamble(String answer) {
        if (answer == null) return "";
        String[] lines = answer.strip().split("\n", -1);
        int i = 0;
        while (i < lines.length) {
            String t = lines[i].strip();
            boolean frame = t.isEmpty()
                    || t.matches("[-—=*_]{3,}")                     // 纯分隔线
                    || t.matches("(?i)^.{0,10}(回复|答复|回答)(内容|正文)[^。！？!?]{0,16}[:：]$")  // 框架头，必以冒号收尾
                    || t.matches("^以下是[^。！？!?]{0,24}(回复|内容)[^。！？!?]{0,12}[:：]$");
            if (!frame) break;
            i++;
        }
        if (i == 0) return answer.strip();
        // 全被削光（极端）→ 返回原文兜底，宁留框架不发空
        String rest = String.join("\n", java.util.Arrays.copyOfRange(lines, i, lines.length)).strip();
        return rest.isEmpty() ? answer.strip() : rest;
    }

    record TargetConfig(Set<Long> ids, Map<String, Long> aliases) {}

    static TargetConfig parseTargets(String config) {
        Map<String, Long> aliases = new LinkedHashMap<>();
        Set<Long> ids = new LinkedHashSet<>();
        if (config == null || config.isBlank()) return new TargetConfig(ids, aliases);
        if (config.length() > MAX_CONFIG_LENGTH) throw new IllegalArgumentException("转发目标配置不能超过 4000 字符");
        int lineNumber = 0;
        for (String line : config.split("\\R")) {
            lineNumber++;
            if (line.isBlank()) continue;
            String[] parts = line.strip().split("[:：]", 2);
            long id;
            try {
                id = Long.parseLong(parts[0].strip());
                if (id <= 0) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("第 " + lineNumber + " 行的实例 ID 无效");
            }
            ids.add(id);
            if (parts.length == 1) continue;
            for (String text : parts[1].split("[,，]", -1)) {
                String alias = normalize(text);
                if (!ALIAS.matcher(alias).matches()) {
                    throw new IllegalArgumentException("第 " + lineNumber + " 行的别名无效，每个别名需为 1–40 个字符");
                }
                Long previous = aliases.putIfAbsent(alias, id);
                if (previous != null && previous != id) throw new IllegalArgumentException("别名被多个实例使用：" + alias);
            }
        }
        return new TargetConfig(ids, aliases);
    }

    static Map<String, Set<Long>> withInstanceNames(TargetConfig config, List<BotInstance> instances) {
        Map<String, Set<Long>> targets = new LinkedHashMap<>();
        config.aliases().forEach((alias, id) -> targets.put(alias, Set.of(id)));
        for (BotInstance instance : instances) {
            if (instance.isRouterMode() || !config.ids().contains(instance.getId()) || instance.getName() == null) continue;
            String full = normalize(instance.getName());
            addDerivedAlias(config, targets, instance.getId(), full);
            String supplier = ROLE_SUFFIX.matcher(ROLE_PREFIX.matcher(full).replaceFirst("")).replaceFirst("");
            if (supplier.length() >= 2) addDerivedAlias(config, targets, instance.getId(), supplier);
        }
        return targets;
    }

    private static void addDerivedAlias(TargetConfig config, Map<String, Set<Long>> targets, Long id, String name) {
        if (!name.isBlank() && !config.aliases().containsKey(name)) {
            targets.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(id);
        }
    }

    record Route(Long targetId, String question, String notice) {}

    static Route resolve(Map<String, Set<Long>> targets, String question) {
        String text = question.strip().replaceFirst("(?i)^/ai(?=\\s|\\[|$)\\s*", "");
        if (text.isBlank()) return new Route(null, "", "请写上你想问的问题。");
        var explicit = EXPLICIT.matcher(text);
        if (explicit.matches()) {
            if (targets.isEmpty()) return new Route(null, "", "Router 暂未配置可用的转发实例。");
            Set<Long> selected = targets.get(normalize(explicit.group(1)));
            if (selected == null) return new Route(null, "", "没有找到这个实例。可用名称：" + aliases(targets));
            if (selected.size() > 1) return ambiguous(targets);
            if (explicit.group(2).isBlank()) return new Route(null, "", "请在 [实例名称] 后面写上你的问题。");
            return new Route(selected.iterator().next(), explicit.group(2).strip(), null);
        }

        if (targets.isEmpty()) return new Route(null, text, null);
        String normalized = normalize(text);
        var address = ADDRESS.matcher(normalized);
        int start = address.find() ? address.end() : 0;
        String names = targets.keySet().stream().sorted(Comparator.comparingInt(String::length).reversed())
                .map(Pattern::quote).collect(Collectors.joining("|"));
        var match = Pattern.compile("(?<![a-z0-9_-])(?:" + names + ")(?![a-z0-9_-])").matcher(normalized);
        if (!match.find(start) || match.start() != start) return new Route(null, text, null);
        String first = match.group();
        if (start == 0 && match.end() != normalized.length()
                && !NAME_SEPARATOR.matcher(normalized.substring(match.end())).find()) return new Route(null, text, null);

        Set<Long> matches = new LinkedHashSet<>();
        matches.addAll(targets.get(first));
        while (match.find()) matches.addAll(targets.get(match.group()));
        if (matches.size() > 1) return ambiguous(targets);
        if (normalized.substring(start).equals(first)) {
            return new Route(null, "", "请在实例名称后面写上你的问题。");
        }
        return new Route(matches.iterator().next(), text, null);
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value.strip(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static Route ambiguous(Map<String, Set<Long>> targets) {
        return new Route(null, "", "匹配到多个实例，请用 [完整实例名称] 指定一个实例。可用名称：" + aliases(targets));
    }

    private static String aliases(Map<String, Set<Long>> targets) {
        return String.join("、", targets.entrySet().stream().filter(entry -> entry.getValue().size() == 1)
                .limit(10).map(Map.Entry::getKey).toList());
    }
}
