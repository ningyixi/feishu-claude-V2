package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * lark-cli 用户身份代发消息（12-09-router）：Router 的回复要"以yixi账号出现在会话里"，
 * 唯一通道 = lark-cli 已维护的 user_access_token（自动续期）。
 *
 * <p>通道纪律（12-02/12-03 两次现网教训固化）：绝不走 cmd.exe /c——AI 回复正文里
 * & / % 换行 引号 什么都有；Windows 直调 Node 入口，其他平台通过 PATH 运行 lark-cli。
 * 命令构造是纯函数（{@link #replyArgs}/{@link #sendArgs}），单测逐字断言 argv——
 * 补上 12-02 评审点名的"参数数组无断言"缺口。
 */
public final class LarkUserSend {

    private LarkUserSend() {}

    /** ok=已以用户身份送达；needLogin=身份失效需 auth login；否则 FAILED（brief 带原因） */
    public record Result(boolean ok, boolean needLogin, String brief) {
        static Result done() { return new Result(true, false, ""); }
        static Result login() { return new Result(false, true,
                "⏸ lark-cli 用户身份未登录或已过期：在服务器执行 `lark-cli auth login` 重新授权。"); }
        static Result fail(String why) { return new Result(false, false, why); }
    }

    /**
     * 多行文本必须走 --content 的 JSON 形态，不能用 --text/--markdown 传裸文本——
     * Windows 上 Java ProcessBuilder→node 的 argv 会在**真换行处截断参数**
     * （12-09 现网：代答消息只剩第一行；JSON 里换行是字面 
 两字符，argv 安全，
     * 飞书侧已实测完整还原多行渲染）。
     */
    static String textContentJson(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("text", text == null ? "" : text);
        return o.toString();   // Gson 负责把换行/引号/unicode 全部转义
    }

    /** 引用回复某条消息（reply 形态，会话里显示为对原消息的回复，发送者=yixi账号） */
    public static List<String> replyArgs(String messageId, String text) {
        if (messageId == null || !messageId.matches("om_[A-Za-z0-9_-]{4,64}"))
            throw new IllegalArgumentException("非法飞书消息 id，拒绝代发: " + messageId);
        List<String> a = new ArrayList<>();
        a.add("im"); a.add("+messages-reply"); a.add("--message-id"); a.add(messageId);
        a.add("--content"); a.add(textContentJson(text));
        a.add("--as"); a.add("user"); a.add("--format"); a.add("json");
        return a;
    }

    /** p2p 直发某 open_id（Router 页"发测试消息"/模拟送达用） */
    public static List<String> sendArgs(String userOpenId, String text) {
        if (userOpenId == null || !userOpenId.matches("ou_[A-Za-z0-9]{8,64}"))
            throw new IllegalArgumentException("非法 open_id: " + userOpenId);
        List<String> a = new ArrayList<>();
        a.add("im"); a.add("+messages-send"); a.add("--user-id"); a.add(userOpenId);
        a.add("--content"); a.add(textContentJson(text));
        a.add("--as"); a.add("user"); a.add("--format"); a.add("json");
        return a;
    }

    /** lark-cli JSON 输出分类（stdout 空白看 stderr——12-02 实测失败 JSON 在 stderr） */
    static Result classify(String stdout, String stderr, int exit) {
        String src = stdout != null && !stdout.isBlank() ? stdout : (stderr == null ? "" : stderr);
        if (src.isBlank()) return Result.fail("lark-cli 无任何输出（exit=" + exit + "）");
        try {
            JsonObject o = JsonParser.parseString(src).getAsJsonObject();
            if (exit == 0 && o.has("ok") && o.get("ok").isJsonPrimitive() && o.get("ok").getAsBoolean()) return Result.done();
            JsonObject err = o.has("error") && o.get("error").isJsonObject() ? o.getAsJsonObject("error") : null;
            String type = err != null && err.has("type") && err.get("type").isJsonPrimitive() ? err.get("type").getAsString() : "";
            String msg = err != null && err.has("message") && err.get("message").isJsonPrimitive() ? err.get("message").getAsString() : "";
            String normalized = msg.toLowerCase(Locale.ROOT);
            if ("authentication".equalsIgnoreCase(type) || (type.isEmpty()
                    && (normalized.contains("login") || normalized.contains("token") || msg.contains("未登录")))) {
                return Result.login();
            }
            if (err != null) return Result.fail("lark-cli: " + brief(type + " " + msg));
            return Result.fail("lark-cli 未确认操作成功（exit=" + exit + "）");
        } catch (Exception e) {
            return Result.fail("lark-cli 输出无法解析（exit=" + exit + "）");
        }
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() > 180 ? t.substring(0, 180) + "…" : t;
    }

    private static volatile String cachedPrefix;

    /**
     * lark-cli 调用前缀（12-10 exit=255 根因修复）：npm 薄壳 run.js 用 execFileSync 转发时
     * 会把正文经 shell 语义再解析，| & < > 反引号 全被 cmd 吃掉（1.0.85/1.0.100 现网复锤，
     * dry-run 亦炸）；真身 bin/lark-cli.exe 直调四类元字符全安全。优先 exe，缺失回退 node+run.js。
     * 返回 "exe路径" 或 "node|run.js路径"（竖线仅内部编码用），空串=未安装。
     */
    static String[] cliPrefix() {
        String hit = cachedPrefix;
        if (hit != null) return hit.isEmpty() ? new String[0] : hit.split("\\|", 2);
        String exe = "", js = "";
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) {
                if (dir.isBlank()) continue;
                File base = new File(dir, "node_modules" + File.separator + "@larksuite" + File.separator + "cli");
                File e = new File(base, "bin" + File.separator + "lark-cli.exe");
                if (exe.isEmpty() && e.isFile()) exe = e.getAbsolutePath();
                File r = new File(base, "scripts" + File.separator + "run.js");
                if (js.isEmpty() && r.isFile()) js = r.getAbsolutePath();
                if (!exe.isEmpty()) break;
            }
        }
        String[] prefix = !exe.isEmpty() ? new String[]{exe}
                : (!js.isEmpty() ? new String[]{"node", js} : new String[0]);
        cachedPrefix = prefix.length == 0 ? "" : String.join("|", prefix);
        return prefix;
    }

    /**
     * 当前 lark-cli 登录用户在 <b>cli 应用作用域</b>下的 open_id（auth status → identities.user.openId）。
     * open_id 按应用隔离（12-09 现网 "open_id cross app" 教训）：私聊轮询排除自己、自测消息
     * 发送目标都必须用这个值——而不是 Router 配置里（机器人应用作用域）的 open_id。
     */

    /**
     * 下载消息内图片资源（12-11 多模态代答）：lark-cli 要求 --output 为 cwd 相对路径
     * （绝对/.. 被拒），返回其响应里的 saved_path 绝对路径；按文件魔数修正扩展名
     * （Claude Read 工具按后缀路由解码器）。失败抛 IOException。
     */
    public static String downloadMessageImage(String messageId, String fileKey) throws java.io.IOException {
        String safe = (messageId + "_" + fileKey).replaceAll("[^A-Za-z0-9_.-]", "_");
        if (safe.length() > 120) safe = safe.substring(0, 120);
        List<String> args = List.of("im", "+messages-resources-download",
                "--message-id", messageId, "--file-key", fileKey, "--type", "image",
                "--output", "router-img" + "/" + safe + ".img", "--as", "user", "--format", "json");
        CliResult r = run(args, 25);
        Result st = classify(r.stdout(), r.stderr(), r.exit());
        if (!st.ok()) throw new java.io.IOException("图片下载失败: " + st.brief());
        com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(r.stdout()).getAsJsonObject();
        String path = o.getAsJsonObject("data").get("saved_path").getAsString();
        java.nio.file.Path src = java.nio.file.Path.of(path);
        byte[] head = new byte[12];
        int len;
        try (var in = new java.io.FileInputStream(src.toFile())) { len = in.read(head); }
        if (len < 4) throw new java.io.IOException("图片文件过小: " + path);
        String ext;
        if ((head[0] & 0xff) == 0x89) ext = ".png";
        else if ((head[0] & 0xff) == 0xFF && (head[1] & 0xff) == 0xD8) ext = ".jpg";
        else if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F') ext = ".gif";
        else if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F') ext = ".webp";
        else ext = ".png";
        java.nio.file.Path dst = java.nio.file.Path.of(path.substring(0, path.length() - 4) + ext);
        java.nio.file.Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return dst.toAbsolutePath().toString();
    }

    public static String authUserOpenId() {
        try {
            return requireAuthUserOpenId();
        } catch (IllegalStateException e) {
            return null;
        }
    }

    static String requireAuthUserOpenId() {
        CliResult result;
        try {
            // auth status 默认输出 JSON，且不接受 --format。
            result = run(List.of("auth", "status"), 20);
        } catch (IOException e) {
            throw new IllegalStateException("无法运行 lark-cli：" + brief(e.getMessage()), e);
        }
        String id = parseAuthOpenId(result.stdout());
        if (result.exit() == 0 && !id.isEmpty()) return id;
        throw new IllegalStateException("lark-cli 用户身份不可用，请在后端运行账号下检查 lark-cli auth status");
    }

    /** 纯解析（可单测）：identities.user.openId，缺失/坏 JSON 返回空串 */
    static String parseAuthOpenId(String authStatusJson) {
        try {
            JsonObject o = JsonParser.parseString(authStatusJson).getAsJsonObject();
            if (!o.has("identities") || !o.getAsJsonObject("identities").has("user")) return "";
            JsonObject u = o.getAsJsonObject("identities").getAsJsonObject("user");
            return u.has("openId") && u.get("openId").isJsonPrimitive() ? u.get("openId").getAsString().trim() : "";
        } catch (Exception e) { return ""; }
    }

    public static Result replyMarkdown(String messageId, String markdown) {
        try { return runCli(replyArgs(messageId, markdown), 45); }
        catch (IllegalArgumentException e) { return Result.fail(e.getMessage()); }
    }

    public static Result sendText(String userOpenId, String text) {
        try { return runCli(sendArgs(userOpenId, text), 45); }
        catch (IllegalArgumentException e) { return Result.fail(e.getMessage()); }
    }

    /** 原始 CLI 执行（12-09-router 私聊轮询复用）：返回三件套由调用方解析 JSON */
    public record CliResult(String stdout, String stderr, int exit) {}

    /**
     * Windows CreateProcess 命令行转义（CommandLineToArgvW 逆运算）：JDK ProcessBuilder 对
     * 参数内嵌 `"` 不做转义，JSON 载荷会被拆成散词（12-09 现网 positional arguments 报错）。
     * 规则：反斜杠串仅在紧邻 `"` 时加倍，`"` 前加奇数反斜杠。非 Windows 原样返回。
     * 真换行同理必须消失——Windows argv 在换行处截断参数（--content JSON 已把换行转义成
     * 字面 
 两字符，天然安全；本函数负责剩下的引号/反斜杠）。恶意样本往返等价已由
     * RouterDmPollerTest + 现网多行送达双重验证。
     */
    static String winArg(String s) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) return s;
        final char BS = (char) 92;   // 反斜杠；(char)92 规避源码转义歧义
        final String BS_STR = String.valueOf(BS);
        if (s.indexOf('"') < 0 && s.indexOf(BS) < 0) return s;
        StringBuilder sb = new StringBuilder();
        int backslashes = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == BS) { backslashes++; continue; }
            if (c == '"') { sb.append(BS_STR.repeat(backslashes * 2 + 1)).append('"'); backslashes = 0; continue; }
            sb.append(BS_STR.repeat(backslashes)).append(c);
            backslashes = 0;
        }
        sb.append(BS_STR.repeat(backslashes));
        return sb.toString();
    }

    public static CliResult run(List<String> args, int timeoutSec) throws IOException {
        List<String> cmd = new ArrayList<>();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            String[] prefix = cliPrefix();
            if (prefix.length == 0) throw new IOException("未找到 lark-cli（bin/lark-cli.exe 或 scripts/run.js 均不在 PATH 覆盖），请检查后端运行账号");
            cmd.addAll(java.util.Arrays.asList(prefix));
            for (String arg : args) cmd.add(winArg(arg));   // exe 与 node 回退都需要：JDK 对 argv 内嵌引号不转义
        } else {
            cmd.add("lark-cli");
            cmd.addAll(args);
        }
        Process p = new ProcessBuilder(cmd).start();
        StringBuilder so = new StringBuilder(), se = new StringBuilder();
        Thread r1 = BlockingIoThreads.start("lark-cli-out", () -> drain(p.getInputStream(), so));
        Thread r2 = BlockingIoThreads.start("lark-cli-err", () -> drain(p.getErrorStream(), se));
        try {
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                TerminalSession.killDescendants(p);
                p.destroyForcibly();
                throw new IOException("lark-cli 执行超时（" + timeoutSec + "s）");
            }
            r1.join(3000); r2.join(3000);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            TerminalSession.killDescendants(p);
            p.destroyForcibly();
            throw new IOException("lark-cli 执行被中断");
        }
        return new CliResult(so.toString(), se.toString(), p.exitValue());
    }

    private static Result runCli(List<String> args, int timeoutSec) {
        try {
            CliResult r = run(args, timeoutSec);
            return classify(r.stdout(), r.stderr(), r.exit());
        } catch (IOException e) {
            return Result.fail("lark-cli 进程失败: " + brief(e.getMessage()));
        }
    }

    private static void drain(InputStream in, StringBuilder sink) {
        try (InputStream s = in) {
            byte[] all = s.readAllBytes();
            synchronized (sink) { sink.append(new String(all, StandardCharsets.UTF_8)); }
        } catch (IOException ignored) {}
    }
}
