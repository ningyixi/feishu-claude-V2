package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 供应商知识库解析管线（R2，Java 移植自"内容获取 → 文本提取与清洗 → 分块存储"参考方案）：
 * <ul>
 *   <li>URL：HttpClient 手动重定向（≤3 跳，每跳复核 SSRF），优先探测 .md 直链；
 *       HTML 经 Jsoup 去 script/style/隐藏元素 + 链接绝对化，再 flexmark 转 Markdown</li>
 *   <li>PDF：文件头/大小/页数校验，PDFBox 按页提取（sortByPosition≈layout 模式）；
 *       无可提取文字的页标注疑似扫描件（OCR 出范围）；URL 指向 PDF 下载时走字节流同管线</li>
 *   <li>分块：按标题/空行优先、约 {@value #CHUNK_CHARS} 字符切块，保留原文行号定位</li>
 * </ul>
 * 纯静态、可单测；网络与 SSRF 校验集中在本类。
 */
public final class DocParser {

    public static final int CHUNK_CHARS = 6000;
    public static final int MAX_FETCH_BYTES = 5 * 1024 * 1024;      // 网页正文上限 5MB
    public static final long MAX_PDF_BYTES = 50L * 1024 * 1024;     // 本地/下载 PDF 上限 50MB
    public static final int MAX_PDF_PAGES = 800;
    public static final int MAX_REDIRECTS = 3;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration MD_PROBE_TIMEOUT = Duration.ofSeconds(4);

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)   // 手动跟随：每一跳都复核 SSRF
            .build();

    private DocParser() {}

    /** 抓取结果：Markdown 全文、页面标题、最终 URL（重定向后） */
    public record Fetched(String markdown, String title, String finalUrl) {}

    // ===== 来源类型判定（三入口唯一权威：AdHocService / QuickProbeService / SupplierKbService 必须都走这里） =====

    /** 支持「点解析」异步机析的条目类型（reparse 白名单与两条流水线的触发白名单共用，防再走散） */
    public static final java.util.List<String> PARSABLE_TYPES =
            java.util.List.of("url", "pdf", "html", "md", "docx", "pptx", "xlsx", "doc", "feishu_doc", "meego_story");

    /**
     * 文档来源行 → KB 条目类型（11-23-kb-office-documents O3：三入口同一判定）。
     * http(s) → url；扩展名 → pdf / html / md / docx / pptx / xlsx；
     * .doc 返回标记类型 "doc"——真实格式由 {@link SupplierOfficeParser#resolveOfficeFile} 按 magic bytes 定
     * （OLE2-Word → 真解析；实为 OOXML(zip) → 按 docx/pptx/xlsx 收录并记 mislabeledExtension），不许按扩展名信任。
     * 其余抛 IllegalArgumentException。
     */
    public static String detectSourceType(String line) {
        String v = line == null ? "" : line.strip();
        String low = v.toLowerCase();
        // 12-02-story：飞书项目 story 详情链接（host 也是 .feishu.cn 子域，必须先于 feishu_doc 判定，
        // 否则被 docs+fetch 路线误吞——那条路读不了 Meego 工作项）
        if (MeegleCli.parseStoryRef(v) != null) return "meego_story";
        if (isFeishuDocUrl(low)) return "feishu_doc";   // 12-02：飞书/Lark 文档链接走 lark-cli 读取，不是普通网页抓取
        if (low.startsWith("http://") || low.startsWith("https://")) return "url";
        if (low.endsWith(".pdf")) return "pdf";
        if (low.endsWith(".html") || low.endsWith(".htm")) return "html";
        if (low.endsWith(".md") || low.endsWith(".markdown") || low.endsWith(".txt")) return "md";
        if (low.endsWith(".docx")) return "docx";
        if (low.endsWith(".pptx")) return "pptx";
        if (low.endsWith(".xlsx")) return "xlsx";
        if (low.endsWith(".doc")) return "doc";
        throw new IllegalArgumentException("无法识别的文档来源（支持 http(s) 链接 / .pdf/.html/.htm/.md/.markdown/.txt"
                + "/.docx/.pptx/.xlsx/.doc 本地路径；老式 .ppt/.xls 请先在 Office 里另存为对应新格式）: " + v);
    }

    // ===== URL =====

    /** SSRF 防护：仅 http(s)，拒绝回环/私网/链路本地/任意地址（含 IPv6） */
    public static void assertSafeUrl(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("URL 非法: " + url);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equals("http") || scheme.equals("https"))) {
            throw new IllegalArgumentException("仅支持 http/https，拒绝: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("URL 无主机名: " + url);
        try {
            for (java.net.InetAddress addr : java.net.InetAddress.getAllByName(host)) {
                if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()
                        || addr.isAnyLocalAddress() || addr.isMulticastAddress()) {
                    throw new IllegalArgumentException("SSRF 拦截：目标解析到内网/保留地址 " + addr.getHostAddress());
                }
            }
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("域名无法解析: " + host);
        }
    }

    /**
     * URL → Markdown。策略：先探测 url+".md" 直链（参考方案"优先 Markdown 地址"），
     * 失败/回 HTML 则抓原页清洗转换；content-type 或 .pdf 后缀识别 PDF 下载并转字节流管线。
     * 探测采信与最终正文均过软 404 守卫（11-27，同 {@link #fetchPage}）。
     */
    public static Fetched fetchUrlToMarkdown(String url) throws IOException {
        assertSafeUrl(url);
        // 1) 优先探测同路径 .md 直链（参考方案"优先 Markdown 地址"；只在 path 后追加，避免拼坏域名）
        String mdProbe = mdProbeUrl(url);
        if (mdProbe != null) {
            try {
                Body probe = httpGet(mdProbe, MAX_FETCH_BYTES, MD_PROBE_TIMEOUT);
                String text = new String(probe.bytes(), StandardCharsets.UTF_8);
                if (adoptMdProbe(text)) {   // 软 404 壳不采信，回退抓原 URL（11-27）
                    String title = firstHeadingOr(text, url);
                    return new Fetched(chunk(header("来源URL(MD直链)", probe.finalUrl()) + text.strip() + "\n"),
                            title, probe.finalUrl());
                }
            } catch (IOException ignored) { /* 无 md 直链或解析失败，回退原网页 */ }
        }

        // 2) 抓原页
        Body resp = httpGet(url, MAX_FETCH_BYTES, READ_TIMEOUT);
        String ctype = resp.contentType();
        String name = URI.create(resp.finalUrl()).getPath() == null ? "" : URI.create(resp.finalUrl()).getPath().toLowerCase();
        if (ctype.contains("application/pdf") || name.endsWith(".pdf")) {
            String md = pdfBytesToMarkdown(resp.bytes(), resp.finalUrl());
            return new Fetched(md, "PDF: " + resp.finalUrl(), resp.finalUrl());
        }
        if (ctype.contains("text/markdown") || (ctype.startsWith("text/") && !looksLikeHtml(new String(resp.bytes(), StandardCharsets.UTF_8)))) {
            String text = new String(resp.bytes(), StandardCharsets.UTF_8);
            if (looksLikeSoftNotFound(text)) throw new IOException(softNotFoundHint(resp.finalUrl()));   // 软 404 守卫（11-27）
            return new Fetched(header("来源URL(纯文本)", resp.finalUrl()) + chunk(text.strip()), firstHeadingOr(text, url), resp.finalUrl());
        }
        String html = new String(resp.bytes(), StandardCharsets.UTF_8);
        String md = cleanHtmlToMarkdown(html, resp.finalUrl());
        // 空正文守卫：JS 渲染的 SPA 文档站抓不到内容，宁可 FAILED 提示，不能让 agent 误信"已解析"
        if (md.strip().length() < 80) {
            throw new IOException("页面正文提取为空（疑似 JS 动态渲染站点，需浏览器渲染——不在当前支持范围；"
                    + "建议改用导出 PDF 入库，或把文档内容粘贴为「笔记」条目）");
        }
        if (looksLikeSoftNotFound(md)) throw new IOException(softNotFoundHint(resp.finalUrl()));   // 软 404 守卫（11-27）
        Document doc = Jsoup.parse(html, resp.finalUrl());
        String title = doc.title() != null && !doc.title().isBlank()
                ? doc.title() : firstHeadingOr(md, url);
        return new Fetched(header("来源URL", resp.finalUrl()) + chunk(md), title, resp.finalUrl());
    }

    /**
     * HTML 字符串 → Markdown（无网络、无 baseUrl 的纯函数，供本地 HTML 文件入库解析与单测使用）。
     * 复用 {@link #cleanHtmlToMarkdown} 同一条清洗管线：Jsoup 剥 script/style/noscript/nav/隐藏元素
     * 等噪音 → flexmark 转 Markdown → setext 标题归一为 ATX(#)。相对链接无基址可解析时保持原样。
     */
    public static String htmlToMarkdown(String html) {
        return cleanHtmlToMarkdown(html, null);
    }

    /** HTML → 清洗 → Markdown（无网络，纯函数，供单测）。标题最终为 ATX(#)风格，保证分块边界可识别 */
    public static String cleanHtmlToMarkdown(String html, String baseUrl) {
        Document doc = Jsoup.parse(html, baseUrl == null ? "" : baseUrl);
        doc.outputSettings().prettyPrint(false);
        doc.select("script, style, noscript, template, svg, canvas, iframe, form, button, input, select, textarea, nav, "
                + "[aria-hidden=true], [hidden], [style*=display:none]").remove();
        doc.select("a[href]").forEach(a -> { String abs = a.absUrl("href"); if (!abs.isBlank()) a.attr("href", abs); });
        doc.select("img[src]").forEach(i -> { String abs = i.absUrl("src"); if (!abs.isBlank()) i.attr("src", abs); });
        // 只留 body，去掉页头杂讯
        String body = doc.body() != null ? doc.body().html() : doc.html();
        String md = FlexmarkHtmlConverter.builder().build().convert(body).strip();
        return setextToAtx(md);
    }

    /**
     * setext 标题（标题行 + ===/--- 下划线，flexmark 对 h1/h2 的默认输出）归一为 ATX # 风格。
     * 判定依据 Markdown 规范：非围栏内、上一行非空文本、当前行纯 =/- 重复串 ⇒ 必为 setext 标题；
     * 独立出现的 ---（前面是空行）是分割线，不动。
     */
    public static String setextToAtx(String md) {
        String[] lines = md.split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean inFence = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String t = line.strip();
            if (t.startsWith("```") || t.startsWith("~~~")) inFence = !inFence;
            boolean underline = !inFence && i > 0 && t.matches("[=-]+")
                    && (t.contains("=") || t.length() >= 2) && !lines[i - 1].isBlank();
            if (underline) {
                int prevNl = out.lastIndexOf("\n", Math.max(0, out.length() - 2));
                if (out.length() >= 1 && prevNl < 0) prevNl = -1;
                String heading = out.substring(prevNl + 1, out.length() - 1);
                out.setLength(prevNl + 1);
                out.append(t.charAt(0) == '=' ? "# " : "## ").append(heading.strip()).append('\n');
                continue;   // 下划线被吸收
            }
            out.append(line).append('\n');
        }
        return out.toString().stripTrailing() + "\n";
    }

    /** 构造同 path 的 .md 探测地址：path 为空/根时不探测；保留原 query/fragment */
    static String mdProbeUrl(String url) {
        try {
            URI u = new URI(url);
            String path = u.getPath() == null ? "" : u.getPath();
            if (path.isEmpty() || path.equals("/")) return null;
            return new URI(u.getScheme(), u.getUserInfo(), u.getHost(), u.getPort(), path + ".md", u.getQuery(), null).toString();
        } catch (URISyntaxException e) {
            return null;
        }
    }

    // ===== 软 404 守卫（11-27-gitbook-404） =====
    // GitBook 对"HTML 路由存在、.md 后缀路由不认"的路径（如空间根别名）返回
    // HTTP 200 + text/markdown 的 "Page Not Found" 兜底文案（软 404）。docs.mews.com
    // 实测证据与原文夹具见 .trellis/tasks/11-27-gitbook-404/research/gitbook-soft-404.md。

    private static final java.util.regex.Pattern SOFT_404_HEADING = java.util.regex.Pattern.compile(
            "(?i)^#{1,3}\\s*(page\\s+not\\s+found|not\\s+found|404)\\b");

    /**
     * 判定"状态码 200 但内容是 404 兜底壳"。双条件合取缺一不可：
     * ① 前 10 行内出现 not-found 风格**标题行**（围栏代码块内的行不是标题，跳过——
     * 与 {@link #setextToAtx} 同一 fence 判定口径，防止"展示 404 响应示例"的合法
     * 文档页被误伤）；② 正文自述 "does not exist"。
     * 如此不误伤讲错误码的合法文档页（如标题 "Handling 404 errors"）——
     * 正反夹具均以 Mews 实测响应原文写死在 DocParserSoftNotFoundTest。
     */
    static boolean looksLikeSoftNotFound(String md) {
        if (md == null || md.isBlank()) return false;
        String[] lines = md.split("\n", 12);
        boolean headingHit = false;
        boolean inFence = false;
        for (int i = 0; i < Math.min(10, lines.length); i++) {
            String t = lines[i].strip();
            if (t.startsWith("```") || t.startsWith("~~~")) { inFence = !inFence; continue; }
            if (!inFence && SOFT_404_HEADING.matcher(t).find()) { headingHit = true; break; }
        }
        return headingHit && md.toLowerCase().contains("does not exist");
    }

    /** md 直链探测采信判定：非 HTML 且非软 404 壳才直接采信，否则回退抓原 URL */
    static boolean adoptMdProbe(String text) {
        return !looksLikeHtml(text) && !looksLikeSoftNotFound(text);
    }

    private static String softNotFoundHint(String url) {
        return "页面内容形如 404 兜底页（URL 可能不是真实页面路径；GitBook 类站点可查站点 llms.txt"
                + " 索引或在真实页面内确认 .md 地址）: " + url;
    }

    // ===== 飞书需求文档（12-02-kb-lark-cli）：lark-cli 只读拉正文 =====

    /**
     * https 且 host 恰为 feishu.cn / larksuite.com 或其子域。host 用 URI 解析后比较，
     * `feishu.cn.evil.com`（后缀伪装）与 `x.feishu.cn@evil.com`（userinfo 绕过）都不命中；
     * 仅 https（飞书文档无 http 形态）。
     */
    static boolean isFeishuDocUrl(String lowerUrl) {
        if (!lowerUrl.startsWith("https://")) return false;
        try {
            String host = new URI(lowerUrl).getHost();
            if (host == null) return false;
            // 12-02-story：project.feishu.cn 是 Meego（lark-cli 读不了工作项），归 feishu_doc 只会必败——排除
            if (host.equals("project.feishu.cn")) return false;
            return host.equals("feishu.cn") || host.endsWith(".feishu.cn")
                    || host.equals("larksuite.com") || host.endsWith(".larksuite.com");
        } catch (URISyntaxException e) { return false; }
    }

    /** classifyLarkFetch 判定结果：kind = OK | NEED_LOGIN | FAILED */
    public record LarkFetch(String kind, String content, String errorBrief) {}

    /** 卡点文案（R2）：必须自带可复制的登录命令，且与"文档没权限/其它错误"（FAILED）严格分开（R5） */
    static final String LARK_LOGIN_HINT =
            "⏸ lark-cli 用户身份未登录或授权已过期：在后端服务器执行 `lark-cli auth login` 完成授权，然后点「重新解析」即可带回正文。";

    /**
     * lark-cli docs +fetch 的 stdout → 三分支。样本形态=12-02 对 didatravel.feishu.cn
     * 实测输出（夹具见 DocParserFeishuDocTest）；ok=true 但无正文按 FAILED——不许空文冒充成功。
     */
    static LarkFetch classifyLarkFetch(String stdout) {
        if (stdout == null || stdout.isBlank()) return new LarkFetch("FAILED", "", "lark-cli 无任何输出");
        JsonObject o;
        try {
            o = JsonParser.parseString(stdout).getAsJsonObject();
        } catch (Exception e) {
            return new LarkFetch("FAILED", "", "lark-cli 输出不是 JSON: " + briefish(stdout));
        }
        if (o.has("ok") && o.get("ok").isJsonPrimitive() && o.get("ok").getAsBoolean()) {
            if (o.has("data") && o.get("data").isJsonObject()
                    && o.getAsJsonObject("data").has("document") && o.getAsJsonObject("data").get("document").isJsonObject()) {
                JsonObject doc = o.getAsJsonObject("data").getAsJsonObject("document");
                if (doc.has("content") && doc.get("content").isJsonPrimitive() && !doc.get("content").getAsString().isBlank()) {
                    return new LarkFetch("OK", doc.get("content").getAsString(), "");
                }
            }
            return new LarkFetch("FAILED", "", "lark-cli 返回 ok=true 但没有文档正文");
        }
        String type = "", msg;
        if (o.has("error") && o.get("error").isJsonObject()) {
            JsonObject err = o.getAsJsonObject("error");
            type = err.has("type") && err.get("type").isJsonPrimitive() ? err.get("type").getAsString() : "";
            msg = err.has("message") && err.get("message").isJsonPrimitive() ? err.get("message").getAsString() : "";
        } else {
            msg = briefish(stdout);
        }
        if ("authentication".equals(type)) return new LarkFetch("NEED_LOGIN", "", LARK_LOGIN_HINT + "（原始: " + briefish(msg) + "）");
        return new LarkFetch("FAILED", "", "lark-cli 读取失败: " + briefish(type + " " + msg));
    }

    private static String briefish(String s) {
        if (s == null) return "";
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() > 180 ? t.substring(0, 180) + "…" : t;
    }

    /** 飞书文档链接 → Markdown（R2 原语）。CLI=cmd.exe /c lark-cli.cmd docs +fetch …；超时 120s 杀树 */
    public static Fetched fetchFeishuDocToMarkdown(String url) throws IOException {
        if (url == null || url.isBlank()) throw new IOException("飞书文档链接为空");
        // 纵深防御：即使上游强制 type=feishu_doc 绕过 detectSourceType，本原语也只认真飞书域名——
        // 任意 URL 不喂给 lark-cli。域名/字符校验纯本地先行，SSRF 闸（含 DNS）断后：畸形输入零网络即失败
        // 12-02-story：story 专用拦截必须先于域名闸——isFeishuDocUrl 已把 project.feishu.cn 排除在外，
        // 顺序反了这里永远轮不到，用户只能看到泛化域名拒绝而非可执行的「改按 meego_story 解析」提示
        if (MeegleCli.parseStoryRef(url) != null) {
            throw new IOException("这是飞书项目工作项链接，应按「需求story」(meego_story) 类型解析（project.feishu.cn/<空间>/<工作项类型>/detail/<id>），lark-cli 读不了工作项: " + url);
        }
        if (!isFeishuDocUrl(url.strip().toLowerCase())) {
            throw new IOException("仅支持飞书文档链接（https，feishu.cn / larksuite.com 及其子域）: " + url);
        }
        URI u;
        try { u = new URI(url.strip()); } catch (URISyntaxException e) { throw new IOException("飞书文档链接非法: " + url); }
        // 只保留 scheme://host/path：文档 token 在 path，query/fragment 全剥——顺带清空 cmd 元字符风险面。
        // % 也不放行：getPath/getHost 已做过百分号解码，合法链接不会残留字面 %；而 cmd.exe 会对参数做
        // %VAR% 环境变量展开（%25 双重编码即可穿过 URI 校验还原出 %OS% 等），字符级掐死才可靠
        String clean = u.getScheme() + "://" + u.getHost() + (u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath());
        if (!clean.matches("[A-Za-z0-9:/._~+\\-]+")) {
            throw new IOException("飞书文档链接含 CLI 参数不支持的字符（防 cmd.exe 参数注入，已拒绝）: " + url);
        }
        assertSafeUrl(url);
        List<String> cmd = new ArrayList<>();
        String cli = resolveNpmCmd("lark-cli");
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            cmd.add("cmd.exe"); cmd.add("/c"); cmd.add(cli);
        } else {
            cmd.add(cli);
        }
        cmd.add("docs"); cmd.add("+fetch"); cmd.add("--doc"); cmd.add(clean);
        cmd.add("--as"); cmd.add("user"); cmd.add("--doc-format"); cmd.add("markdown");
        Process p = new ProcessBuilder(cmd).start();
        StringBuilder so = new StringBuilder(), se = new StringBuilder();
        // 读流线程=BlockingIoThreads（12-01 教训：管道长驻读禁用虚拟线程）
        Thread r1 = BlockingIoThreads.start("lark-fetch-out", () -> drain(p.getInputStream(), so));
        Thread r2 = BlockingIoThreads.start("lark-fetch-err", () -> drain(p.getErrorStream(), se));
        try {
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                TerminalSession.killDescendants(p);
                p.destroyForcibly();
                throw new IOException("lark-cli 读取超时（120s）：文档过大或网络异常，可稍后点「重新解析」重试");
            }
            r1.join(3000); r2.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            TerminalSession.killDescendants(p);
            p.destroyForcibly();
            throw new IOException("lark-cli 读取被中断，可点「重新解析」重试");
        }
        // lark-cli 失败时错误 JSON 走 stderr、stdout 留空（12-02 假链接实测 exit=1）——按流回退判定
        LarkFetch r = classifyLarkFetch(so.toString().isBlank() ? se.toString() : so.toString());
        switch (r.kind()) {
            case "OK" -> {
                String md = r.content().strip();
                java.util.regex.Matcher tm = java.util.regex.Pattern.compile("(?im)^<title>([^<]+)</title>").matcher(md);
                String title = tm.find() ? tm.group(1).strip() : firstHeadingOr(md, url);
                return new Fetched(header("来源飞书文档", url) + chunk(md + "\n"), title, url);
            }
            case "NEED_LOGIN" -> throw new IOException(r.errorBrief());
            default -> {
                String brief = r.errorBrief().isBlank()
                        ? "lark-cli exit=" + p.exitValue() + " stderr: " + briefish(se.toString()) : r.errorBrief();
                throw new IOException(brief);
            }
        }
    }

    /** npm 全局 CLI 在 Windows 只有 .cmd 壳：扫 PATH 取绝对路径（TerminalSession.resolveCommand 同思路） */
    private static String resolveNpmCmd(String name) {
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                if (dir.isBlank()) continue;
                String ext = System.getProperty("os.name", "").toLowerCase().contains("win") ? ".cmd" : "";
                java.io.File f = new java.io.File(dir, name + ext);
                if (f.exists()) return f.getAbsolutePath();
            }
        }
        return name;
    }

    private static void drain(InputStream in, StringBuilder sink) {
        try (InputStream s = in) {
            byte[] all = s.readAllBytes();
            synchronized (sink) { sink.append(new String(all, StandardCharsets.UTF_8)); }
        } catch (IOException ignored) {}
    }

    // ===== 站点抓取原语（11-03-kb-site-crawl） =====

    public static final int MAX_DECODE_CHARS = 100_000;   // 单页解码字符上限，超出=截断=致命
    private static final int CRAWL_MAX_REDIRECTS = 5;

    /**
     * 抓取一个页面用于站点导入：md 直链优先 → HTML 回退转 Markdown；
     * 两处都过软 404 守卫（11-27：GitBook 对不认的 .md 路由返回 200+兜底壳，
     * 探测命中视为无直链，回退后仍是壳则该页判失败，不让 404 文案入库）。
     * 与单页解析的区别：重定向 ≤5 且必须由 redirectOk 判定同源/同域（跨源不跟随=单页失败）；
     * 响应超 5MB / 解码超 100k 字符 / SSRF 违规 = {@link SiteCrawler.FatalCrawlError}（终止整个导入，截断不冒充完整）。
     */
    public static SiteCrawler.FetchedPage fetchPage(String url, java.util.function.Predicate<String> redirectOk) throws Exception {
        assertSafeUrlChecked(url);
        String mdUrl = mdProbeUrl(url);
        if (mdUrl != null) {
            try {
                Body b = httpGetCrawl(mdUrl, redirectOk);
                String text = new String(b.bytes(), StandardCharsets.UTF_8);
                if (adoptMdProbe(text)) {   // 软 404 壳不采信，回退抓原 URL（11-27）
                    if (text.length() > MAX_DECODE_CHARS) throw new SiteCrawler.FatalCrawlError("单页解码超出 " + MAX_DECODE_CHARS + " 字符上限（截断不允许）");
                    return new SiteCrawler.FetchedPage(b.finalUrl(), text.strip());
                }
            } catch (SiteCrawler.FatalCrawlError f) { throw f; }
            catch (Exception ignore) { /* 无 md 直链 → 回退原地址 */ }
        }
        Body resp = httpGetCrawl(url, redirectOk);
        String ctype = resp.contentType();
        if (ctype.contains("pdf") || ctype.contains("octet-stream") || ctype.contains("image/") || ctype.contains("zip")) {
            throw new IOException("非文档资源(content-type=" + ctype + ")，跳过");   // 单页失败级别
        }
        String text = new String(resp.bytes(), StandardCharsets.UTF_8);
        if (text.length() > MAX_DECODE_CHARS) throw new SiteCrawler.FatalCrawlError("单页解码超出 " + MAX_DECODE_CHARS + " 字符上限（截断不允许）");
        if (ctype.contains("markdown") || !looksLikeHtml(text)) {
            if (looksLikeSoftNotFound(text)) throw new IOException(softNotFoundHint(resp.finalUrl()));   // 软 404 守卫（11-27）
            return new SiteCrawler.FetchedPage(resp.finalUrl(), text.strip());
        }
        String pageMd = cleanHtmlToMarkdown(text, resp.finalUrl());
        if (looksLikeSoftNotFound(pageMd)) throw new IOException(softNotFoundHint(resp.finalUrl()));   // 软 404 守卫（11-27）
        return new SiteCrawler.FetchedPage(resp.finalUrl(), pageMd);
    }

    private static void assertSafeUrlChecked(String url) {
        try { assertSafeUrl(url); }
        catch (IllegalArgumentException e) { throw new SiteCrawler.FatalCrawlError("安全策略拒绝: " + e.getMessage()); }
    }

    private static Body httpGetCrawl(String url, java.util.function.Predicate<String> redirectOk) throws Exception {
        String current = url;
        for (int hop = 0; hop <= CRAWL_MAX_REDIRECTS; hop++) {
            assertSafeUrlChecked(current);
            HttpRequest req = HttpRequest.newBuilder(new URI(current))
                    .timeout(READ_TIMEOUT)
                    .header("User-Agent", "Mozilla/5.0 (compatible; SupplierKbCrawler/1.0)")
                    .header("Accept", "text/markdown,text/html;q=0.9,text/plain;q=0.8,*/*;q=0.5")
                    .GET().build();
            try {
                HttpResponse<InputStream> resp = CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int code = resp.statusCode();
                if (code >= 300 && code < 400) {
                    closeQuietly(resp.body());
                    String loc = resp.headers().firstValue("location").orElse(null);
                    if (loc == null || loc.isBlank()) throw new IOException("3xx 无 Location: " + current);
                    String target = new URI(current).resolve(loc).toString();
                    if (!redirectOk.test(target)) throw new IOException("跨站/越出范围的重定向不跟随: " + target);
                    current = target;
                    continue;
                }
                if (code != 200) { closeQuietly(resp.body()); throw new IOException("HTTP " + code + ": " + current); }
                byte[] bytes;
                try { bytes = readCapped(resp.body(), MAX_FETCH_BYTES); }
                catch (IOException cap) {
                    if (cap.getMessage() != null && cap.getMessage().contains("上限")) {
                        throw new SiteCrawler.FatalCrawlError("响应超出 " + MAX_FETCH_BYTES / 1024 / 1024 + "MB 上限被截断（不允许当完整导入）");
                    }
                    throw cap;
                }
                return new Body(bytes, resp.headers().firstValue("content-type").orElse(""), current);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("抓取被中断: " + current, e);
            }
        }
        throw new IOException("重定向超过 " + CRAWL_MAX_REDIRECTS + " 跳: " + url);   // 循环重定向=单页失败
    }

    // ===== PDF =====

    /** 本地 PDF 路径 → 校验 → 按页提取（layout≈sortByPosition）→ 分块 Markdown */
    public static String pdfToMarkdown(Path file) throws IOException {
        long size = Files.size(file);
        if (size > MAX_PDF_BYTES) throw new IOException("PDF 超过上限 " + (MAX_PDF_BYTES / 1024 / 1024) + "MB: " + size);
        byte[] head = new byte[5];
        try (InputStream in = Files.newInputStream(file)) {
            if (in.read(head) < 5) throw new IOException("文件过小，非 PDF");
        }
        if (!new String(head, StandardCharsets.US_ASCII).startsWith("%PDF-")) {
            throw new IOException("文件头校验失败（非 PDF）");
        }
        return pdfBytesToMarkdown(Files.readAllBytes(file), file.toString());
    }

    public static String pdfBytesToMarkdown(byte[] pdf, String sourceLabel) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            int pages = doc.getNumberOfPages();
            if (pages > MAX_PDF_PAGES) throw new IOException("PDF 页数 " + pages + " 超过上限 " + MAX_PDF_PAGES);
            sb.append(header("来源PDF", sourceLabel + "（共 " + pages + " 页）"));
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);   // 按坐标排序≈layout，保留排版阅读顺序
            int pagesWithText = 0;
            for (int p = 1; p <= pages; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text = stripper.getText(doc).strip();
                if (!text.isEmpty()) pagesWithText++;
                sb.append("## [PDF 第 ").append(p).append(" 页]\n\n");
                if (text.isEmpty()) {
                    sb.append("> （此页无可提取文字，疑似扫描件/图片页——OCR 不在当前支持范围）\n\n");
                } else {
                    sb.append(text).append("\n\n");
                }
            }
            if (pagesWithText == 0) {
                throw new IOException("PDF 全部 " + pages + " 页均无可提取文字（整本扫描件，需 OCR——不在当前支持范围）");
            }
        } catch (IOException e) { throw e; }
        catch (Exception e) { throw new IOException("PDF 解析失败: " + e.getMessage(), e); }
        return chunk(sb.toString());
    }

    // ===== 分块 =====

    /**
     * 约 6000 字符分块：切点优先 标题 > 空行 > 强制行边界；每块插入
     * "## ▍分块 N（原文第 X 行起）" 定位标题。返回分块后的 Markdown。
     */
    public static String chunk(String markdown) {
        String[] lines = markdown.split("\n", -1);
        // 末尾空行不额外续行，避免 rejoin 产生多余尾部换行
        int end = lines.length;
        if (end > 0 && lines[end - 1].isEmpty()) end--;
        StringBuilder out = new StringBuilder();
        int cur = 0;
        int chunkNo = 1;
        for (int i = 0; i < end; i++) {
            String line = lines[i];
            boolean boundary = line.startsWith("#") || line.isBlank();
            boolean mustCut = cur >= CHUNK_CHARS && (boundary || cur >= CHUNK_CHARS * 1.3);
            if (mustCut) {
                chunkNo++;
                out.append("\n## ▍分块 ").append(chunkNo).append("（原文第 ").append(i + 1).append(" 行起）\n\n");
                cur = 0;
            }
            out.append(line).append('\n');
            cur += line.length() + 1;
        }
        // 发生分块时，给第 1 块也补定位标题（保持块编号连续可引用）
        if (chunkNo > 1) {
            int idx = out.indexOf("## ▍分块 2");
            if (idx >= 0) out.insert(idx, "## ▍分块 1（原文第 1 行起）\n\n");
        }
        return out.toString();
    }

    // ===== HTTP 工具 =====

    private record Body(byte[] bytes, String contentType, String finalUrl) {}

    private static Body httpGet(String url, int maxBytes, Duration timeout) throws IOException {
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            assertSafeUrl(current);
            HttpRequest req;
            try {
                req = HttpRequest.newBuilder(new URI(current))
                        .timeout(timeout)
                        .header("User-Agent", "Mozilla/5.0 (compatible; SupplierKbBot/1.0)")
                        .header("Accept", "text/markdown,text/html;q=0.9,text/plain;q=0.8,*/*;q=0.5")
                        .GET().build();
            } catch (URISyntaxException | IllegalArgumentException e) {
                throw new IOException("URL 非法: " + current + "（" + e.getMessage() + "）", e);
            }
            try {
                HttpResponse<InputStream> resp = CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int code = resp.statusCode();
                if (code >= 300 && code < 400) {
                    String loc = resp.headers().firstValue("location").orElse(null);
                    closeQuietly(resp.body());
                    if (loc == null || loc.isBlank()) throw new IOException("3xx 无 Location: " + current);
                    try {
                        current = new URI(current).resolve(loc).toString();
                    } catch (URISyntaxException e) {
                        throw new IOException("非法重定向 Location: " + loc, e);
                    }
                    continue;
                }
                if (code != 200) {
                    closeQuietly(resp.body());
                    throw new IOException("HTTP " + code + ": " + current);
                }
                byte[] bytes = readCapped(resp.body(), maxBytes);
                String ctype = resp.headers().firstValue("content-type").orElse("");
                return new Body(bytes, ctype, current);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("抓取被中断: " + current, e);
            }
        }
        throw new IOException("重定向超过 " + MAX_REDIRECTS + " 跳: " + url);
    }

    private static byte[] readCapped(InputStream in, int maxBytes) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n, total = 0;
            while ((n = stream.read(tmp)) > 0) {
                total += n;
                if (total > maxBytes) throw new IOException("响应超过上限 " + (maxBytes / 1024 / 1024) + "MB");
                buf.write(tmp, 0, n);
            }
            return buf.toByteArray();
        }
    }

    private static void closeQuietly(InputStream in) { try { in.close(); } catch (Exception ignored) {} }

    // ===== 小工具 =====

    public static String header(String kind, String source) {
        return "> " + kind + ": " + source + "（解析于 " + LocalDateTime.now().toString().substring(0, 19) + "）\n\n";
    }

    private static boolean looksLikeHtml(String text) {
        String head = text.stripLeading().substring(0, Math.min(200, text.stripLeading().length())).toLowerCase();
        return head.startsWith("<!doctype html") || head.startsWith("<html") || head.contains("<html ");
    }

    private static String firstHeadingOr(String md, String fallback) {
        for (String line : md.split("\n", 20)) {
            if (line.startsWith("#")) return line.replaceFirst("^#+\\s*", "").strip();
        }
        return fallback;
    }
}
