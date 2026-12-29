package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 飞书项目（Meego/Meegle）story 桥（12-02-story）：URL 解析、进展评论块提取、
 * 结果分类（纯函数可单测）+ meegle CLI 进程通道。
 *
 * <p>执行通道铁律（12-02/12-03 两次现网证据）：绝不走 cmd.exe /c——带 & 的 URL 会被
 * cmd 当场切碎（'openScene' is not recognized…），评论正文的换行/引号/% 同样不可靠。
 * 唯一入口 = node.exe 直调 @lark-project/meegle/bin/meegle.js，参数经 ProcessBuilder
 * argv 数组原样传递。
 */
public final class MeegleCli {

    private MeegleCli() {}

    // ===== 纯函数 =====

    /** 工作项详情链接的权威解析：仅 https + host=project.feishu.cn + /<空间>/<工作项类型>/detail/<数字>；query 一律无视 */
    public record StoryRef(String simpleName, String workItemId) {}

    public static StoryRef parseStoryRef(String url) {
        if (url == null) return null;
        try {
            URI u = new URI(url.strip());
            if (!"https".equalsIgnoreCase(u.getScheme()) || !"project.feishu.cn".equalsIgnoreCase(u.getHost())) return null;
            String path = u.getPath() == null ? "" : u.getPath();
            // 12-29：工作项类型段不再写死 story——飞书项目自定义工作项（如 supplier）同样是 /<空间>/<类型>/detail/<id>
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^/([a-z0-9][a-z0-9-]*)/([a-z0-9][a-z0-9_-]*)/detail/([0-9]+)/?$").matcher(path);
            return m.matches() ? new StoryRef(m.group(1), m.group(3)) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 回复剥离块后的正文 cleaned；block=待发评论（null=无块）；none=无块或显式「无」（不发送） */
    public record BlockExtract(String cleaned, String block, boolean none) {}

    public static final String BLOCK_MARK = "【需求进展评论】";

    /**
     * 从实例回复提取【需求进展评论】块（只取首个，防重复刷评论）。
     * 块内容=标记行之后连续的列表行（- / * / 1. / 缩进续行），遇空行或非列表行即止——
     * 块在文本中间时其后的普通文字归还正文。
     */
    public static BlockExtract extractStoryComment(String reply) {
        if (reply == null) return new BlockExtract("", null, true);
        int i = reply.indexOf(BLOCK_MARK);
        if (i < 0) return new BlockExtract(reply, null, true);
        String head = reply.substring(0, i);
        String[] lines = reply.substring(i + BLOCK_MARK.length()).split("\n", -1);
        int k = 0;
        while (k < lines.length && lines[k].isBlank()) k++;
        List<String> block = new ArrayList<>();
        int blockEnd = k;
        // 显式「无」独占一行（契约格式，兼容标记后内联「：无」）随标记一起吞掉——
        // 否则它残留进归还用户的正文，行尾挂一个孤零零的「无」（契约外泄）
        if (k < lines.length) {
            String first = lines[k].strip().replaceFirst("^[：:]\\s*", "");
            if (first.equals("无") || first.equalsIgnoreCase("none")) blockEnd = k + 1;
        }
        for (int j = k; j < lines.length; j++) {
            String s = lines[j].strip();
            boolean listish = s.startsWith("- ") || s.startsWith("* ") || s.matches("^\\d+[.、]\\s?\\S.*")
                    || (!block.isEmpty() && (lines[j].startsWith("  ") || lines[j].startsWith("\t")) && !s.isEmpty());
            if (!listish) break;
            block.add(lines[j]);
            blockEnd = j + 1;
        }
        String blockText = String.join("\n", block).strip();
        // 列表写法的「无」（- 无 / * 无 / 1. 无）同样=显式不动作——绝不能把一行「无」刷进协作方可见的 story
        String bare = blockText.replaceAll("(?m)^\\s*(?:[-*•]|\\d+[.、])\\s*", "").strip();
        boolean none = bare.isEmpty() || bare.equals("无") || bare.equalsIgnoreCase("none");
        String tail = String.join("\n", java.util.Arrays.copyOfRange(lines, blockEnd, lines.length));
        String cleaned = (head + "\n" + tail).strip();
        return new BlockExtract(cleaned, none ? null : blockText, none);
    }

    /** 分类结果：kind = OK | NEED_LOGIN | FAILED */
    public record Outcome(String kind, String brief) {}

    public static final String LOGIN_HINT =
            "⏸ meegle 未登录或授权过期：在后端服务器执行 `meegle auth login` 完成授权；"
                    + "之后下一条动作评论会自动补发待发队列。";

    /** comment add 等写操作的输出分类。成功形态实测= {"action":"create","success":true}（12-03） */
    public static Outcome classifyResult(String json, int exit) {
        if (json != null && !json.isBlank()) {
            try {
                JsonObject o = JsonParser.parseString(json).getAsJsonObject();
                if (prim(o, "success").equals("true")) return new Outcome("OK", "");
                if (o.has("error") && o.get("error").isJsonObject()) {
                    JsonObject e = o.getAsJsonObject("error");
                    String hay = (prim(e, "code") + " " + prim(e, "message")).toLowerCase();
                    if (hay.contains("login") || hay.contains("auth") || hay.contains("token") || hay.contains("未登录")) {
                        return new Outcome("NEED_LOGIN", LOGIN_HINT + "（原始: " + brief(json) + "）");
                    }
                    return new Outcome("FAILED", "meegle: " + brief(hay));
                }
                // success 显式 false 且无 error 对象也算失败——发评论是不可逆外发，误报「📌 已发」比报失败更糟
                if (o.has("success") && o.get("success").isJsonPrimitive() && !"true".equals(prim(o, "success"))) {
                    return new Outcome("FAILED", "meegle success=false: " + brief(json));
                }
                if (!o.has("error")) return new Outcome("OK", "");
            } catch (Exception ignored) { /* 非 JSON 落到下面 */ }
        }
        if (exit == 0) return new Outcome("OK", "");
        return new Outcome("FAILED", "meegle 输出无法解析（exit=" + exit + "）: " + brief(json));
    }

    public static boolean isAuthed(String authStatusJson) {
        try {
            JsonObject o = JsonParser.parseString(authStatusJson).getAsJsonObject();
            return prim(o, "authenticated").equals("true");
        } catch (Exception e) { return false; }
    }

    /** story 入库产物：kind = OK | NEED_LOGIN | FAILED */
    public record StoryDoc(String kind, String title, String markdown) {}

    /** workitem get --fields _all 的输出 → 标题+状态+需求描述 markdown（形态=12-03 实测 7189149069） */
    public static StoryDoc parseStoryWorkitem(String json) {
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            if (o.has("error") && o.get("error").isJsonObject()) {
                JsonObject e = o.getAsJsonObject("error");
                String hay = (prim(e, "code") + " " + prim(e, "message")).toLowerCase();
                if (hay.contains("login") || hay.contains("auth") || hay.contains("token")) {
                    return new StoryDoc("NEED_LOGIN", "", LOGIN_HINT);
                }
                return new StoryDoc("FAILED", "", "meegle: " + brief(hay));
            }
            if (!o.has("work_item_attribute") || !o.get("work_item_attribute").isJsonObject()) {
                return new StoryDoc("FAILED", "", "story 返回缺少 work_item_attribute（输出形态变化）: " + brief(json));
            }
            JsonObject a = o.getAsJsonObject("work_item_attribute");
            String name = prim(a, "work_item_name");
            StringBuilder md = new StringBuilder("# 需求story: ").append(name.isBlank() ? "(无标题)" : name).append("\n\n");
            if (a.has("work_item_status") && a.get("work_item_status").isJsonObject()) {
                md.append("当前状态: ").append(prim(a.getAsJsonObject("work_item_status"), "name")).append("\n\n");
            }
            String desc = "";
            if (o.has("work_item_fields") && o.get("work_item_fields").isJsonArray()) {
                for (JsonElement el : o.getAsJsonArray("work_item_fields")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject f = el.getAsJsonObject();
                    // 实测（12-03）字段项键名是 key/name/value；field_key/field_value 作兼容兜底
                    String fk = firstNonEmpty(prim(f, "field_key"), prim(f, "key"));
                    if (!"description".equals(fk)) continue;
                    JsonElement v = f.has("field_value") && !f.get("field_value").isJsonNull()
                            ? f.get("field_value")
                            : (f.has("value") && !f.get("value").isJsonNull() ? f.get("value") : null);
                    if (v == null) continue;
                    desc = v.isJsonPrimitive() ? v.getAsString() : v.toString();
                }
            }
            md.append("## 需求描述\n\n").append(desc.isBlank() ? "（该 story 无描述正文）" : desc.strip()).append("\n");
            return new StoryDoc("OK", name, md.toString());
        } catch (Exception e) {
            return new StoryDoc("FAILED", "", "story 输出无法解析: " + brief(json));
        }
    }

    private static String prim(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() > 180 ? t.substring(0, 180) + "…" : t;
    }

    // ===== 进程通道：node.exe 直调 meegle.js（绕 cmd，见类注释铁律） =====

    record Run(String stdout, String stderr, int exit) {}

    private static volatile String cachedEntry;   // 空串=已探测且不存在

    /** 从 PATH 各目录探测 npm 前缀下的 meegle.js；结果缓存 */
    static String meegleEntry() {
        String hit = cachedEntry;
        if (hit != null) return hit.isEmpty() ? null : hit;
        String path = System.getenv("PATH");
        String found = "";
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) {
                if (dir.isBlank()) continue;
                File f = new File(dir, "node_modules" + File.separator + "@lark-project"
                        + File.separator + "meegle" + File.separator + "bin" + File.separator + "meegle.js");
                if (f.isFile()) { found = f.getAbsolutePath(); break; }
            }
        }
        cachedEntry = found;
        return found.isEmpty() ? null : found;
    }

    /**
     * Windows 启动器脚本（单行、无空格无双引号）：argv 以 JSON 经环境变量 MEEGLE_ARGS 传入，
     * 再由 node spawnSync 调 meegle.js。根因（12-21 现网）：Java ProcessBuilder→node 的 argv
     * 在真换行处截断（story 评论只剩「- 背景」一行，后两条 bullet + 后续参数全丢），而 node
     * spawn 会正确引用参数，换行/引号/反斜杠/&|% 原样到达子进程。
     */
    static final String WIN_ARGV_LAUNCHER =
            "const{spawnSync}=require('child_process');"
                    + "const r=spawnSync(process.execPath,[process.env.MEEGLE_ENTRY,...JSON.parse(process.env.MEEGLE_ARGS)],{stdio:'inherit'});"
                    + "process.exit(r.status==null?1:r.status);";

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /** argv → JSON 数组字符串（换行/引号/反斜杠全部 JSON 转义，无真换行；经环境变量传递） */
    static String argvJson(List<String> args) {
        JsonArray a = new JsonArray();
        for (String s : args) a.add(s == null ? "" : s);
        return a.toString();
    }

    /** 实际命令行：Windows 走 node -e 启动器（argv 走环境变量）；其它平台 node entry args 直连 */
    static List<String> buildCommand(String entry, List<String> args, boolean windows) {
        List<String> cmd = new ArrayList<>();
        cmd.add("node");
        if (windows) {
            cmd.add("-e");
            cmd.add(WIN_ARGV_LAUNCHER);
        } else {
            cmd.add(entry);
            cmd.addAll(args);
        }
        return cmd;
    }

    static ProcessBuilder newProcessBuilder(String entry, List<String> args, boolean windows) {
        ProcessBuilder pb = new ProcessBuilder(buildCommand(entry, args, windows));
        if (windows) {
            pb.environment().put("MEEGLE_ENTRY", entry);
            pb.environment().put("MEEGLE_ARGS", argvJson(args));
        }
        return pb;
    }

    /** 执行一次 meegle 命令（args 不含 node/入口前缀）；超时杀树，异常不外抛为进程类错误 */
    static Run run(List<String> args, int timeoutSec) throws IOException {
        String entry = meegleEntry();
        if (entry == null) throw new IOException("未找到 meegle CLI（node_modules/@lark-project/meegle/bin/meegle.js 不在 PATH 覆盖的 npm 前缀下）");
        Process p = newProcessBuilder(entry, args, isWindows()).start();
        StringBuilder so = new StringBuilder(), se = new StringBuilder();
        Thread r1 = BlockingIoThreads.start("meegle-out", () -> drain(p.getInputStream(), so));
        Thread r2 = BlockingIoThreads.start("meegle-err", () -> drain(p.getErrorStream(), se));
        try {
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                TerminalSession.killDescendants(p);
                p.destroyForcibly();
                throw new IOException("meegle 执行超时（" + timeoutSec + "s）");
            }
            r1.join(3000); r2.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            TerminalSession.killDescendants(p);
            p.destroyForcibly();
            throw new IOException("meegle 执行被中断");
        }
        return new Run(so.toString(), se.toString(), p.exitValue());
    }

    private static void drain(InputStream in, StringBuilder sink) {
        try (InputStream s = in) {
            byte[] all = s.readAllBytes();
            synchronized (sink) { sink.append(new String(all, StandardCharsets.UTF_8)); }
        } catch (IOException ignored) {}
    }

    // ===== 业务门面 =====

    /** 当前 meegle 登录态（auth status 失败按未登录处理——卡点比盲发好） */
    public static boolean authOk() {
        try {
            Run r = run(List.of("auth", "status", "--format", "json"), 20);
            return isAuthed(r.stdout());
        } catch (IOException e) {
            return false;
        }
    }

    /** comment add 命令行参数（content 作为单个 token 原样传递；多行截断由 run 的启动器通道兜住） */
    static List<String> commentAddArgs(StoryRef ref, String content) {
        return List.of("comment", "add",
                "--work-item-id", ref.workItemId(),
                "--project-key", ref.simpleName(),
                "--content", content,
                "--format", "json");
    }

    /** 向 story 发一条 markdown 评论（work_item_id/simpleName 已由 parseStoryRef 白名单化，argv 传递无注入面） */
    public static Outcome addComment(StoryRef ref, String content) {
        try {
            Run r = run(commentAddArgs(ref, content), 60);
            String out = r.stdout().isBlank() ? r.stderr() : r.stdout();
            return classifyResult(out, r.exit());
        } catch (IOException e) {
            return new Outcome("FAILED", "meegle 进程失败: " + brief(e.getMessage()));
        }
    }

    /** 拉 story 详情（标题+状态+需求描述），供条目解析入库 */
    public static StoryDoc fetchStory(StoryRef ref) {
        try {
            Run r = run(List.of("workitem", "get",
                    "--work-item-id", ref.workItemId(),
                    "--project-key", ref.simpleName(),
                    "--fields", "_all",
                    "--format", "json"), 90);
            String out = r.stdout().isBlank() ? r.stderr() : r.stdout();
            return parseStoryWorkitem(out);
        } catch (IOException e) {
            return new StoryDoc("FAILED", "", "meegle 进程失败: " + brief(e.getMessage()));
        }
    }
}
