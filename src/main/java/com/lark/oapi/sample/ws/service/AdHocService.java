package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.AdHocChat;
import com.lark.oapi.sample.ws.model.entity.AdHocTask;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import com.lark.oapi.sample.ws.model.entity.SupplierKbEntry;
import com.lark.oapi.sample.ws.model.entity.SupplierWikiRevision;
import com.lark.oapi.sample.ws.repository.AdHocChatRepository;
import com.lark.oapi.sample.ws.repository.AdHocTaskRepository;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SupplierWikiRevisionRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 临时需求编排（11-17-adhoc-requirement-module）：侧边栏「临时需求」模块的两段流水线 + 对话待命。
 * <p>
 * 创建一个任务 → 传入关联文档（多行来源）→ 虚拟线程串行推进两段：
 * <ol>
 *   <li><b>INGEST 入库解析</b>：来源逐条进知识库并解析至 DONE（复用 {@link SupplierKbService}
 *       add/reparse 管线，含 URL/PDF/本地 HTML/md；按 type+source 去重 → 重试幂等）。</li>
 *   <li><b>WIKI 编译</b>：复用 {@link SupplierWikiService#build} 编译 LLM Wiki 直至 READY。</li>
 * </ol>
 * 然后 status=READY 待命——用户在页面对话框直接吩咐临时小改，每轮经
 * {@link ClaudeCodeService#chat} 打到<b>绑定实例主会话</b>（与飞书私聊天然同 sessionID/同队列，
 * 本服务绝不使用 lane），消息头部注入该任务 Wiki 的可定位入口（版本+页面清单+路径，不塞全文）。
 * <p>
 * <b>解耦红线</b>：任务本体是独立实体 {@link AdHocTask}（表 ad_hoc_task），不写 supplier_job* 任何表、
 * 不依赖 QuickProbe/SupplierJobService 的编排与 phase 记账；对 {@link SupplierWikiService} 的复用通过
 * 一个<b>从不落库的 transient SupplierJob 适配器</b>（{@link #wikiJob}）完成——该服务现有签名以 job 为
 * 上下文载体，本模块无 job 行，也不为此改它一行。Wiki 状态读取走 {@link SupplierWikiRevisionRepository}
 * 轻量单行读（对齐 {@code feishuPointer} 的"热路径不做指纹重算"纪律）。
 * <p>
 * 段状态落库：status=当前段（INGEST/WIKI）+ error（空=推进中，非空=停在该段失败，可「重试本段」）；
 * READY 为终态。等待原语（轮询间隔/超时/睡眠器/流水线启动器）可注入，便于单测快进。
 * 重启恢复：编排线程不跨进程存活——启动时把未 READY 且无错误标记的任务置"重启中断，请重试本段"。
 */
@Service
public class AdHocService {

    private static final Logger log = LoggerFactory.getLogger(AdHocService.class);

    /** 两段流水线的段标识（顺序即执行顺序；READY 为终态=对话待命） */
    public static final String STAGE_INGEST = "INGEST";
    public static final String STAGE_WIKI = "WIKI";
    public static final String STATUS_READY = "READY";
    /**
     * 草稿态（11-24-adhoc-manual-stages MS1）：创建后的静止态——不启动任何阶段、不抓任何页、不编任何 Wiki。
     * 材料解析由「解析 / 抓取所选材料」显式触发（{@link #parseMaterials}），
     * Wiki 编译由「编译 LLM Wiki」显式触发（{@link #buildWiki}，推进期间 status=WIKI，成功后 READY）。
     */
    public static final String STATUS_DRAFT = "DRAFT";
    static final List<String> STAGES = List.of(STAGE_INGEST, STAGE_WIKI);

    /** 文档来源清单上限：单任务定位（非批量工具），超限直接拒绝 */
    static final int MAX_SOURCE_LINES = 50;
    /** 单条来源行长度上限（URL/本地路径都远小于此值） */
    static final int MAX_SOURCE_LINE_CHARS = 2000;
    /** Wiki 页面清单注入上限（A3：注入入口不注入全文；超出部分指向 index.md） */
    static final int MAX_HEADER_PAGES = 60;
    /** 注入头部总长上限（防御性截断，页面摘要再长也吃不爆上下文） */
    static final int MAX_HEADER_CHARS = 8000;

    // ===== 卡点待确认（11-17-adhoc-blocker-notify） =====

    /** 对话行第 4 态：agent 命中卡点、停下等用户拍板（PENDING/DONE/FAILED 之外；前端渲染琥珀色气泡） */
    public static final String CHAT_BLOCKED = "BLOCKED";
    /** 待确认问题原文的落库/展示上限：卡片与飞书私聊都用截断后的同一份文本 */
    static final int MAX_QUESTION_CHARS = 1500;
    /**
     * 命中卡点时视为"本轮可能已经动过手"的工具名。
     * 提示词纪律无法硬拦 agent（见 {@link #ASK_DISCIPLINE} 的已知局限），只能事后把它调用过的写类工具
     * 摆到用户面前。Bash 读写两用（可能只是 ls/mvn test），仍计入并在文案里说明"未必真的落盘"——
     * 宁可多提醒一次，也不让用户以为它老实等着。
     */
    static final Set<String> WRITE_TOOLS = Set.of("Write", "Edit", "MultiEdit", "NotebookEdit", "Bash");

    private final AdHocTaskRepository taskRepo;
    private final AdHocChatRepository chatRepo;
    private final BotInstanceRepository instanceRepo;
    private final SupplierKbService kbService;
    private final SupplierWikiService wikiService;
    private final SupplierWikiRevisionRepository wikiRevisions;
    private final ClaudeCodeService claudeCodeService;
    private final FeishuBotService feishuBotService;

    /** 编排中的任务（防重复启动/重复重试；进程内即可——重启后由 recoverInterrupted 兜底） */
    private final Set<Long> orchestrating = ConcurrentHashMap.newKeySet();

    /** 轮询间隔（毫秒）——测试可注入 */
    long pollIntervalMs = 3000;
    /**
     * 单段等待绝对上限（毫秒）：180 分钟。此前 60 分钟把"慢但在推进"的大 Wiki 编译误杀成
     * 失败（异步编译线程不受此限、实际会成功，用户重试后秒就绪）。现改为存活感知等待
     * （{@link #waitUntilAlive}），本值仅作"绝不放行永不推进死循环"的硬兜底——测试可注入。
     */
    long stepTimeoutMs = 180 * 60 * 1000L;
    /**
     * 存活等待的停滞阈值（毫秒）：进度心跳连续静止这么久才判"卡死"。默认 40 分钟——远大于
     * 单源/单批的正常耗时（约 1~2.5 分钟），只有真挂死（模型/进程无响应）才触发——测试可注入。
     */
    long wikiStallMs = 40 * 60 * 1000L;

    /** 睡眠器（抽出来便于单测快进） */
    interface Sleeper { void sleep(long millis) throws InterruptedException; }
    Sleeper sleeper = Thread::sleep;

    /** 异步任务启动器（流水线 / 对话轮次）：生产 = 具名虚拟线程；测试注入同步执行便于确定性断言 */
    java.util.function.BiConsumer<String, Runnable> starter =
            (name, task) -> Thread.ofVirtual().name(name).start(task);

    public AdHocService(AdHocTaskRepository taskRepo,
                        AdHocChatRepository chatRepo,
                        BotInstanceRepository instanceRepo,
                        SupplierKbService kbService,
                        SupplierWikiService wikiService,
                        SupplierWikiRevisionRepository wikiRevisions,
                        ClaudeCodeService claudeCodeService,
                        FeishuBotService feishuBotService) {
        this.taskRepo = taskRepo;
        this.chatRepo = chatRepo;
        this.instanceRepo = instanceRepo;
        this.kbService = kbService;
        this.wikiService = wikiService;
        this.wikiRevisions = wikiRevisions;
        this.claudeCodeService = claudeCodeService;
        this.feishuBotService = feishuBotService;
    }

    // ===== 启动恢复 =====

    /**
     * 重启清扫（11-24-adhoc-manual-stages MS6：<b>只收尾不推进</b>）：
     * <ul>
     *   <li>停在旧流水线段（INGEST/WIKI）且无错误标记的任务 → 标注"上次执行因服务重启中断，需手动继续"，
     *       <b>保持停在原阶段</b>——绝不自动续跑（不许半夜自己爬起来跑模型）；</li>
     *   <li>DRAFT / READY 是静止态，不属于中断，不碰；</li>
     *   <li>中断的解析/抓取条目由 {@link SupplierKbService#resumeStalled} 对 adhoc-* 命名空间同样只收尾
     *       （落 FAILED"需手动重试"），不留僵尸 RUNNING；</li>
     *   <li>PENDING 的对话行永远等不到回写（轮次线程已随进程消失）→ 落终态，前端停止转圈。</li>
     * </ul>
     */
    @PostConstruct
    public void recoverInterrupted() {
        try {
            for (AdHocTask t : taskRepo.findAll()) {
                if (t.isArchived()) continue;   // 已归档任务不参与重启清扫（用户已显式收尾）
                if (STATUS_READY.equals(t.getStatus()) || STATUS_DRAFT.equals(t.getStatus())
                        || !t.getError().isBlank()) continue;
                t.setError("上次执行因服务重启中断，已停在原阶段（" + t.getStatus() + "）——请手动继续：解析材料 / 编译 LLM Wiki");
                taskRepo.save(t);
                log.warn("[AdHoc] 任务 {} 因重启中断，段={}，只收尾不推进，等待用户手动继续", t.getId(), t.getStatus());
            }
        } catch (Exception e) {
            log.warn("[AdHoc] 重启恢复扫描失败（不影响启动）: {}", e.getMessage());
        }
        // 对话轮次同理：PENDING 的 agent 行永远等不到回写（轮次线程已随进程消失）→ 落终态，前端停止转圈
        try {
            for (AdHocChat c : chatRepo.findByStatus("PENDING")) {
                c.setStatus("FAILED");
                c.setText("服务重启中断了本轮对话，请重新发送");
                chatRepo.save(c);
                log.warn("[AdHoc] 对话行 {} 因重启中断，已置 FAILED", c.getId());
            }
        } catch (Exception e) {
            log.warn("[AdHoc] 对话中断清扫失败（不影响启动）: {}", e.getMessage());
        }
    }

    // ===== 创建 =====

    /**
     * 创建临时需求任务（11-24-adhoc-manual-stages MS1：<b>创建 = 空任务</b>）。
     * <p>
     * 只要 任务名（可空自动命名）+ 绑定实例；<b>文档来源可以不填</b>——创建后任务停在 {@value #STATUS_DRAFT}，
     * 不启动任何阶段、不发任何网络请求、不解析、不编译 Wiki（用户 2026-11-24 原话：
     * 「新建一个临时需求的时候，不要一开始就要我传入文档，可以新建之后，再在里面新加文档」）。
     *
     * @param name       任务名（留空自动生成"临时需求-&lt;时间戳&gt;"兜底）
     * @param instanceId 绑定实例（Wiki 编译与后续对话都在这台实例的主会话上）
     * @param docSources 兼容保留（可空）：老调用方给了多行来源 → <b>只登记为 STAGED 条目</b>
     *                   （{@link SupplierKbService#stage}，不自动跑），绝不静默丢数据、也绝不自动启动
     */
    public AdHocTask create(String name, Long instanceId, String docSources) {
        return create(name, instanceId, docSources, false);
    }

    /**
     * @param siteCrawl 「URL 按同站点递归抓取」的<b>任务级默认值</b>（手动模式下 BFS 的实际选择发生在
     *                  点「解析 / 抓取所选材料」时，执行时可覆盖）；持久化在任务行，详情页解析开关默认勾选它。
     */
    public AdHocTask create(String name, Long instanceId, String docSources, boolean siteCrawl) {
        if (instanceId == null) throw new IllegalArgumentException("请绑定执行实例");
        BotInstance inst = instanceRepo.findById(instanceId)
                .orElseThrow(() -> new IllegalArgumentException("执行实例不存在: " + instanceId));
        if (!inst.isEnabled()) throw new IllegalArgumentException("执行实例已停用，请选择可用实例");

        List<String> lines = sourceLines(docSources);
        if (lines.size() > MAX_SOURCE_LINES) {
            throw new IllegalArgumentException("关联文档过多（单次 ≤" + MAX_SOURCE_LINES + " 条），请精简后重试");
        }
        // 来源行预检（只留零成本的本地检查）：类型可识别 + 本地文件存在 + 长度上限。
        // Office 损坏/加密、大小超限等**解析类失败不再在创建时预检**——手动模式下它们属于"执行时失败"，
        // 必须落在条目行上如实展示并可单条重试（MS8），而不是把整个创建/登记动作炸掉。
        for (String value : lines) {
            if (value.length() > MAX_SOURCE_LINE_CHARS) {
                throw new IllegalArgumentException("单条文档来源过长（≤" + MAX_SOURCE_LINE_CHARS + " 字符）");
            }
            String type = detectType(value);
            if (!"url".equals(type) && !"feishu_doc".equals(type) && !"meego_story".equals(type) && !Files.isRegularFile(Paths.get(value))) {
                // 12-02：飞书链接值不是本地文件，走 URL 语义免存在性检查
                throw new IllegalArgumentException("文档来源文件不存在: " + value);
            }
        }

        AdHocTask t = new AdHocTask();
        t.setName(name == null || name.isBlank()
                ? "临时需求-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                : name.strip());
        t.setDocSources(String.join("\n", lines));
        t.setInstanceId(instanceId);
        t.setSiteCrawl(siteCrawl);
        t.setStatus(STATUS_DRAFT);   // 手动模式：创建后停在这里，等待用户显式动作
        t.setWikiStatus("EMPTY");
        t.setError("");
        taskRepo.save(t);
        t.setKbCode("adhoc-" + t.getId());   // 专属命名空间：不与其他任务共库，删除可整库清理
        taskRepo.save(t);
        // 12-23-adhoc-archive：新任务强制该实例开启全新 session（销毁旧主会话 + 清空持久化 session id），
        // 不沿用旧任务/旧会话上下文；同时把实例当前主会话归属记到新任务。异常只 warn，不阻断创建。
        // 先记归属再重置会话：旧任务在重置窗口内的在途轮次回写会因归属已切换而被跳过，且按 id 重载只写该列。
        String dir = firstNonBlank(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
        String model = inst.getClaudeModel() == null ? "" : inst.getClaudeModel();
        try {
            updateActiveAdHocTask(instanceId, t.getId());
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 记录实例会话归属失败（不阻断创建）: {}", t.getId(), ex.getMessage());
        }
        try {
            claudeCodeService.newSession(instanceId, dir, model);
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 强制新 session 失败（不阻断创建）: {}", t.getId(), ex.getMessage());
        }
        // 兼容通道：老调用方带了 docSources → 逐条登记为 STAGED（只登记，零抓取/零解析/零编译）
        for (String value : lines) {
            kbService.stage(t.getKbCode(), detectType(value), value, null);
        }
        log.info("[AdHoc] 临时需求任务已创建（手动模式，未启动任何阶段）: id={}, kb={}, 登记材料{}条, 实例={}, 站点递归默认={}",
                t.getId(), t.getKbCode(), lines.size(), instanceId, siteCrawl);
        return t;
    }

    /** 多行来源原文 → 规范化行清单（去空行/去首尾空白/去重，保持顺序） */
    static List<String> sourceLines(String docSources) {
        Set<String> lines = new LinkedHashSet<>();
        if (docSources != null) {
            for (String raw : docSources.split("\n")) {
                String v = raw == null ? "" : raw.strip();
                if (!v.isEmpty()) lines.add(v);
            }
        }
        return List.copyOf(lines);
    }

    /**
     * 来源行类型识别：统一走 {@link DocParser#detectSourceType}（三入口同一判定，O3）。
     * http(s) → url；扩展名 → pdf / html / md / docx / pptx / xlsx；.doc → 标记类型（入库时按 magic bytes 定真实格式）；其余拒绝。
     */
    static String detectType(String line) {
        return DocParser.detectSourceType(line);
    }

    // ===== 重试 / 删除 =====

    /** 重试本段（幂等：入库按 type+source 去重、Wiki READY 即跳过）——从 status 记录的失败段续跑 */
    public void retryStage(Long taskId) {
        AdHocTask t = requireActive(taskId);
        if (orchestrating.contains(taskId)) throw new IllegalArgumentException("流水线正在推进中，请等待当前段结束");
        if (t.getError().isBlank()) throw new IllegalArgumentException("任务未处于失败/中断状态，无需重试");
        String stage = STAGES.contains(t.getStatus()) ? t.getStatus() : STAGE_INGEST;
        t.setError("");
        taskRepo.save(t);
        startPipeline(taskId, stage);
    }

    /**
     * 删除任务：清掉本模块全部记录（任务行 + 对话流水 + 专属命名空间下的 KB 条目及其产物文件，
     * kbService.delete 自带墓碑/站点页行清理）。KB 命名空间 "adhoc-&lt;id&gt;" 为本任务专属，
     * 整库清理不会误删其他任务共用的库（AC5）；Wiki 版本行/目录是不可变历史，沿用现有语义保留。
     */
    @Transactional
    public void delete(Long taskId) {
        AdHocTask t = require(taskId);
        orchestrating.remove(taskId);   // 编排线程后续读写落空自然终止
        chatRepo.deleteByTaskId(taskId);
        for (SupplierKbEntry e : kbService.list(t.getKbCode())) {
            try {
                kbService.delete(e.getId());
            } catch (RuntimeException ex) {
                log.warn("[AdHoc] KB 条目 {} 清理失败（继续删除任务）: {}", e.getId(), ex.getMessage());
            }
        }
        taskRepo.delete(t);
        try {
            clearActiveAdHocTaskIfMatches(t.getInstanceId(), taskId);
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 删除后清理实例会话归属失败（忽略）: {}", taskId, ex.getMessage());
        }
        log.info("[AdHoc] 任务已删除: id={}, kb={}", taskId, t.getKbCode());
    }

    public AdHocTask require(Long taskId) {
        return taskRepo.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("临时需求任务不存在: " + taskId));
    }

    /** 修改动作统一门禁（12-23-adhoc-archive）：已归档任务只读，必须先「读取存档」恢复 */
    private AdHocTask requireActive(Long taskId) {
        return requireActive(taskId, "该临时需求已归档，请先读取存档后再继续");
    }

    private AdHocTask requireActive(Long taskId, String archivedMessage) {
        AdHocTask t = require(taskId);
        if (t.isArchived()) throw new IllegalArgumentException(archivedMessage);
        return t;
    }

    // ===== 12-23-adhoc-archive：归档 / 读取存档 =====

    /**
     * 归档任务（12-23-adhoc-archive）：记录任务 session id 与实例快照，任务从主列表移除、进入存档列表。
     * 流水线推进中 / 有 PENDING 对话行时拒绝，避免把"正在进行"的任务冻成快照。
     */
    public void archive(Long taskId) {
        AdHocTask t = require(taskId);
        if (t.isArchived()) throw new IllegalArgumentException("该临时需求已经归档");
        if (orchestrating.contains(taskId)) {
            throw new IllegalArgumentException("流水线正在推进中，请等待完成后再归档");
        }
        List<AdHocChat> chats = chatRepo.findByTaskIdOrderByIdAsc(taskId);
        if (chats != null) {
            for (AdHocChat c : chats) {
                if ("PENDING".equals(c.getStatus())) {
                    throw new IllegalArgumentException("对话正在进行中，请等待本轮完成后再归档");
                }
            }
        }

        BotInstance inst = t.getInstanceId() == null ? null
                : instanceRepo.findById(t.getInstanceId()).orElse(null);
        String dir = inst == null ? "" : firstNonBlank(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
        String sessionId = t.getSessionId();
        // 实例主会话归属当前任务（或尚未记录归属）时，用当前存活终端 / 持久化最新 session id 修正
        if (inst != null && (inst.getActiveAdHocTaskId() == null
                || inst.getActiveAdHocTaskId().equals(taskId))) {
            String live = null;
            TerminalSession ts = claudeCodeService.getSession(inst.getId());
            if (ts != null && ts.getClaudeSessionId() != null && !ts.getClaudeSessionId().isBlank()) {
                live = ts.getClaudeSessionId();
            }
            if (live == null) {
                String persisted = inst.getLastClaudeSessionId();
                String lastDir = inst.getLastClaudeSessionDir();
                if (persisted != null && !persisted.isBlank()
                        && (lastDir == null || lastDir.isBlank() || lastDir.equals(dir))) {
                    live = persisted;
                }
            }
            if (live != null) sessionId = live;
        }
        if (sessionId == null) sessionId = "";

        t.setSessionId(sessionId);
        t.setArchived(true);
        t.setArchivedAt(LocalDateTime.now());
        t.setArchivedInstanceId(t.getInstanceId());
        t.setArchivedInstanceName(inst == null || inst.getName() == null ? "" : inst.getName());
        t.setArchivedSessionDir(dir);
        taskRepo.save(t);
        log.info("[AdHoc] 任务 {} 已归档: name={}, instance={}({}), sessionId={}, dir={}",
                taskId, t.getName(), t.getArchivedInstanceId(), t.getArchivedInstanceName(), sessionId, dir);
    }

    /** 读取存档失败的可读分类（SESSION_EMPTY / SESSION_MISSING / SESSION_RESUME_FAILED） */
    public static class SessionUnavailableException extends IllegalArgumentException {
        public final String code;

        public SessionUnavailableException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /**
     * 读取存档（12-23-adhoc-archive）：校验磁盘 session 文件存在 → 严格恢复（--resume 失败即报错，不回退新会话）
     * → 成功后把任务重新置为未归档并绑定到目标实例。
     */
    public AdHocTask restore(Long taskId, Long targetInstanceId) {
        AdHocTask t = require(taskId);
        if (!t.isArchived()) throw new IllegalArgumentException("该临时需求尚未归档");
        if (targetInstanceId == null) throw new IllegalArgumentException("请选择要读取存档的实例");
        BotInstance inst = instanceRepo.findById(targetInstanceId)
                .orElseThrow(() -> new IllegalArgumentException("目标实例不存在: " + targetInstanceId));
        if (!inst.isEnabled()) throw new IllegalArgumentException("目标实例已停用，请选择可用实例");
        Long previousInstanceId = t.getInstanceId();

        String dir = firstNonBlank(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
        String model = inst.getClaudeModel() == null ? "" : inst.getClaudeModel();
        String sessionId = t.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            throw new SessionUnavailableException("SESSION_EMPTY",
                    "读取不了存档：该需求归档前没有记录 session（未产生过对话）");
        }
        if (!claudeCodeService.sessionFileExists(dir, sessionId)) {
            throw new SessionUnavailableException("SESSION_MISSING",
                    "读取不了存档：磁盘中已找不到该 session 文件（sessionId=" + sessionId
                            + "，实例工作目录=" + dir + "），可能已被清理或实例工作目录不一致");
        }
        try {
            claudeCodeService.restoreSession(targetInstanceId, dir, model, sessionId);
        } catch (IOException e) {
            throw new SessionUnavailableException("SESSION_RESUME_FAILED",
                    "读取不了存档：该 session 无法恢复（" + e.getMessage() + "）");
        }

        t.setArchived(false);
        t.setArchivedAt(null);
        t.setArchivedInstanceId(null);
        t.setArchivedInstanceName("");
        t.setArchivedSessionDir("");
        t.setInstanceId(targetInstanceId);
        t.setSessionId(sessionId);
        taskRepo.save(t);
        try {
            updateActiveAdHocTask(targetInstanceId, taskId);
            if (previousInstanceId != null && !previousInstanceId.equals(targetInstanceId)) {
                // 任务已迁到目标实例：原实例若仍把主会话归属记在本任务，清掉（避免误拒原实例上的其它未归档任务）
                clearActiveAdHocTaskIfMatches(previousInstanceId, taskId);
            }
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 读取存档后更新实例会话归属失败（不影响恢复）: {}", taskId, ex.getMessage());
        }
        log.info("[AdHoc] 任务 {} 已读取存档: targetInstance={}({}), sessionId={}", taskId,
                targetInstanceId, inst.getName(), sessionId);
        return t;
    }

    /** 只更新实例的 active_adhoc_task_id 列（按 id 重载，避免旧快照回写 lastClaudeSessionId 等其它列） */
    private void updateActiveAdHocTask(Long instanceId, Long taskId) {
        if (instanceId == null) return;
        instanceRepo.findById(instanceId).ifPresent(fresh -> {
            fresh.setActiveAdHocTaskId(taskId);
            instanceRepo.save(fresh);
        });
    }

    /** 仅当实例当前主会话归属就是 taskId 时清空该列（不改其它字段；归其它任务时保持不动） */
    private void clearActiveAdHocTaskIfMatches(Long instanceId, Long taskId) {
        if (instanceId == null) return;
        instanceRepo.findById(instanceId).ifPresent(fresh -> {
            if (taskId.equals(fresh.getActiveAdHocTaskId())) {
                fresh.setActiveAdHocTaskId(null);
                instanceRepo.save(fresh);
            }
        });
    }

    private void startPipeline(Long taskId, String fromStage) {
        startPipeline(taskId, fromStage, false);
    }

    /**
     * @param forceWikiRebuild true = 追加材料触发的重编译（S3）：WIKI 段见到 READY 版本也要重建一版
     *                         （旧版没吃进新材料；{@code SupplierWikiService.build} 每次产生新版本行）
     */
    private void startPipeline(Long taskId, String fromStage, boolean forceWikiRebuild) {
        // 原子占位：add 返回 false = 该任务已有流水线在跑（并发重试竞态）——拒绝而不是双跑
        if (!orchestrating.add(taskId)) {
            throw new IllegalArgumentException("流水线正在推进中，请等待当前段结束");
        }
        try {
            starter.accept("ad-hoc-pipeline-" + taskId, () -> {
                try {
                    runPipeline(taskId, fromStage, forceWikiRebuild);
                } finally {
                    orchestrating.remove(taskId);
                }
            });
        } catch (RuntimeException ex) {
            orchestrating.remove(taskId);
            // 连编排线程都起不来：把段落成 FAILED，否则页面停在"推进中"永远转圈
            markFailed(taskId, "流水线启动失败：" + ex.getMessage());
            throw ex;
        }
    }

    // ===== 追加材料（11-23-adhoc-append-sources S1/S2 → 11-24-adhoc-manual-stages MS2 改为"只登记"） =====

    /**
     * 向已建任务追加材料（手动模式 MS2：<b>材料是数据，不是动作</b>）：
     * 文档来源（多行）只<b>登记</b>为 STAGED 条目——零网络抓取、零解析、零编译；
     * 聊天记录 / 笔记双框是"内容即材料"（无抓取/解析可言），经 {@link SupplierKbService#appendText} 立即 DONE。
     * <p>
     * 幂等（AC6 沿用）：文档来源按 type+source 去重；chat/note 按内容指纹去重——重复项跳过、不产生重复条目。
     * <b>追加后绝不自动重编译</b>（用户诉求第 3 条）：只把"材料变更尚未编译进 Wiki"的脏计数透给页面横幅
     * （{@link #pendingMaterials} / {@link #pendingRemovalCount}），等用户自己点「解析」→「编译 LLM Wiki」。
     * <p>
     * BFS 整站递归的选择<b>不在这里</b>（MS3）：加一个 URL ≠ 要爬全站——site 模式在点
     * 「解析 / 抓取所选材料」时决定（{@link #parseMaterials}），本方法不再有 siteCrawl 参数。
     *
     * @return {added:[…], duplicated:[…], restored:[…], wikiRebuildQueued:false}
     *         （wikiRebuildQueued 字段保留兼容老前端，恒为 false——手动模式下追加永不排队重编译）
     */
    public JsonObject appendSources(Long taskId, String docSources, String chat, String chatTitle,
                                    String noteTitle, String noteSummary, String noteRaw) {
        AdHocTask t = requireActive(taskId);
        if (orchestrating.contains(taskId)) {
            throw new IllegalArgumentException("Wiki 正在编译中，请等待编译结束后再追加材料");
        }
        boolean docsGiven = docSources != null && !docSources.isBlank();
        boolean chatGiven = chat != null && !chat.isBlank();
        boolean noteGiven = (noteSummary != null && !noteSummary.isBlank()) || (noteRaw != null && !noteRaw.isBlank());
        if (!docsGiven && !chatGiven && !noteGiven) {
            boolean noteAttempted = noteSummary != null || noteRaw != null;
            throw new IllegalArgumentException(noteAttempted
                    ? "笔记「主要内容」与「原文」不能都为空——至少填写一项"
                    : "没有可追加的内容：请填写文档来源、聊天记录或笔记（主要内容/原文）至少一项");
        }

        // 文档来源预检：只留零成本本地检查（类型可识别 + 本地文件存在 + 长度上限）。
        // Office 损坏/大小超限等解析类失败延迟到「解析」时落在条目行上（MS8），不在登记时炸掉整个追加。
        List<String> lines = docsGiven ? sourceLines(docSources) : List.of();
        if (lines.size() > MAX_SOURCE_LINES) {
            throw new IllegalArgumentException("单次追加来源过多（≤" + MAX_SOURCE_LINES + " 条），请精简后重试");
        }
        for (String value : lines) {
            if (value.length() > MAX_SOURCE_LINE_CHARS) {
                throw new IllegalArgumentException("单条文档来源过长（≤" + MAX_SOURCE_LINE_CHARS + " 字符）");
            }
            String type = detectType(value);
            if (!"url".equals(type) && !"feishu_doc".equals(type) && !"meego_story".equals(type) && !Files.isRegularFile(Paths.get(value))) {
                // 12-02：飞书链接值不是本地文件，走 URL 语义免存在性检查
                throw new IllegalArgumentException("文档来源文件不存在: " + value);
            }
        }

        String kbCode = t.getKbCode();
        JsonArray added = new JsonArray();
        JsonArray duplicated = new JsonArray();
        JsonArray restored = new JsonArray();
        for (String value : lines) {
            String type = detectType(value);
            if (kbService.exists(kbCode, type, value.trim())) {
                duplicated.add(value);
                continue;
            }
            // KD4：删过又贴回来——先记墓碑命中（stage 会顺带清墓碑），成功后计入 restored 供页面提示"已恢复该来源"
            boolean wasRemoved = kbService.removedBefore(kbCode, type, value.trim());
            kbService.stage(kbCode, type, value, null);   // 只登记 STAGED：不抓取、不解析、不编译（MS2）
            added.add(value);
            if (wasRemoved) restored.add(value);
        }
        if (chatGiven) {
            SupplierKbService.Appended r = kbService.appendText(kbCode, "chat", chatTitle, chat, null, null);
            (r.created() ? added : duplicated).add("聊天记录：" + title(r.entry()));
            if (r.created() && r.restored()) restored.add("聊天记录：" + title(r.entry()));
        }
        if (noteGiven) {
            SupplierKbService.Appended r = kbService.appendText(kbCode, "note", noteTitle, null, noteSummary, noteRaw);
            (r.created() ? added : duplicated).add("笔记：" + title(r.entry()));
            if (r.created() && r.restored()) restored.add("笔记：" + title(r.entry()));
        }

        // 追加的文档来源并入任务行（纯留痕；手动模式下不再有任何"重跑 INGEST"的自动路径）
        if (!lines.isEmpty()) {
            t.setDocSources(String.join("\n", sourceLines(t.getDocSources() + "\n" + String.join("\n", lines))));
            taskRepo.save(t);
        }

        if (added.size() > 0) {
            log.info("[AdHoc] 任务 {} 追加材料 {} 项已登记（去重跳过 {} 项）——未触发任何解析/编译，等待用户显式动作",
                    taskId, added.size(), duplicated.size());
        } else {
            log.info("[AdHoc] 任务 {} 追加材料全部命中去重（{} 项）", taskId, duplicated.size());
        }
        JsonObject out = new JsonObject();
        out.add("added", added);
        out.add("duplicated", duplicated);
        out.add("restored", restored);
        out.addProperty("wikiRebuildQueued", false);   // 手动模式：永不自动排队重编译（MS5 只提示不动手）
        return out;
    }

    // ===== 手动动作①：解析 / 抓取所选材料（11-24-adhoc-manual-stages MS3） =====

    /**
     * 显式解析/抓取（用户点「解析 / 抓取所选材料」才会进到这里）：
     * <ul>
     *   <li>{@code entryIds} 给出 → 只动这些条目（多选/单条重试同一入口；重试语义=其他条目与 Wiki build
     *       的调用次数必须为 0）；缺省/为空 → 全部「未执行 STAGED + 失败 FAILED」条目（全选按钮的默认面）。</li>
     *   <li>{@code site} 非 null → 执行时决定 URL 材料的抓取模式（MS3：BFS 整站递归的选择从"添加时"挪到这里）：
     *       true=同站点递归（≤200 页，{@link SiteCrawler} 语义一行未改）；false=单页。
     *       null（单条「重试」按钮）→ 保持条目上已存的模式，不静默改语义。</li>
     *   <li>进行中（PENDING/PARSING）条目跳过；chat/note 无需解析跳过——都在返回体里如实列出，不静默。</li>
     *   <li>此前被"跳过失败项编译"归档（contextStage=archive）的条目一旦重试，先恢复通用阶段——
     *       重试成功的材料必须回到下一版 Wiki 的取材范围（MS8.4 的账不能变成永久黑洞）。</li>
     * </ul>
     * 解析本体复用 {@link SupplierKbService#reparse}（异步；进度/失败原因落条目行）——本方法零等待、
     * 零 Wiki 编译调用、不改任务 status。
     *
     * @return {started:[entryId…], skipped:[{id,title,reason}…]}
     */
    public JsonObject parseMaterials(Long taskId, List<Long> entryIds, Boolean site) {
        AdHocTask t = requireActive(taskId);
        if (orchestrating.contains(taskId)) {
            throw new IllegalArgumentException("Wiki 正在编译中，请等待编译结束后再解析材料");
        }
        List<SupplierKbEntry> entries = kbService.list(t.getKbCode());
        boolean explicit = entryIds != null && !entryIds.isEmpty();
        List<SupplierKbEntry> selected = new ArrayList<>();
        if (explicit) {
            for (Long id : entryIds) {
                SupplierKbEntry hit = null;
                for (SupplierKbEntry e : entries) if (e.getId() != null && e.getId().equals(id)) { hit = e; break; }
                if (hit == null) throw new IllegalArgumentException("材料不属于本任务或已删除: " + id);
                selected.add(hit);
            }
        } else {
            for (SupplierKbEntry e : entries) {
                String st = e.getStatus() == null ? "" : e.getStatus();
                if ("STAGED".equals(st) || "FAILED".equals(st)) selected.add(e);
            }
        }
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("没有可解析的材料：请先添加材料，或勾选「未执行 / 失败」的条目");
        }
        JsonArray started = new JsonArray();
        JsonArray skipped = new JsonArray();
        for (SupplierKbEntry e : selected) {
            String st = e.getStatus() == null ? "" : e.getStatus();
            if ("PENDING".equals(st) || "PARSING".equals(st)) {
                skipped.add(skipRow(e, "解析/抓取进行中，无需重复触发"));
                continue;
            }
            if (!DocParser.PARSABLE_TYPES.contains(e.getType())) {
                skipped.add(skipRow(e, "聊天记录/笔记内容即材料，无需解析"));
                continue;
            }
            if (site != null && "url".equals(e.getType())) kbService.setSiteMode(e.getId(), site);
            // 跳过账恢复：被归档的失败材料重试 → 回到通用取材阶段（下一次完整编译就会带上它）
            if ("archive".equals(e.getContextStage())) kbService.setContextStage(e.getId(), "all");
            kbService.reparse(e.getId());
            started.add(e.getId());
        }
        if (started.size() == 0 && skipped.size() > 0) {
            throw new IllegalArgumentException("所选材料都不需要解析：" + skipped.get(0).getAsJsonObject().get("reason").getAsString());
        }
        log.info("[AdHoc] 任务 {} 手动解析已触发: {} 条（跳过 {} 条，站点递归={}）——本动作不含任何 Wiki 编译",
                taskId, started.size(), skipped.size(), site);
        JsonObject out = new JsonObject();
        out.add("started", started);
        out.add("skipped", skipped);
        return out;
    }

    private static JsonObject skipRow(SupplierKbEntry e, String reason) {
        JsonObject o = new JsonObject();
        o.addProperty("id", e.getId());
        o.addProperty("title", e.getTitle() == null ? "" : e.getTitle());
        o.addProperty("reason", reason);
        return o;
    }

    // ===== 手动动作②：编译 LLM Wiki（11-24-adhoc-manual-stages MS4/MS8.4） =====

    /**
     * 编译被拦（MS4/MS8.4）：携带结构化点名清单——controller 原样透出，前端据此把"是哪几条没就绪"
     * 铺在拦截卡上；{@link #kind} 决定是否允许"显式勾选跳过"（只有全部未就绪项都是 FAILED 才给跳过，
     * 未执行/进行中的材料**没有**跳过选项——那等于偷偷编一个缺页 Wiki）。
     */
    public static class BuildBlockedException extends IllegalArgumentException {
        public final String kind;           // NOT_PARSED（未执行/进行中，不可跳过）| HAS_FAILED（失败项，可显式跳过）
        public final JsonArray blocked;     // [{id,title,status,error}…] 点名清单

        BuildBlockedException(String message, String kind, JsonArray blocked) {
            super(message);
            this.kind = kind;
            this.blocked = blocked;
        }
    }

    /**
     * 显式编译（用户点「编译 LLM Wiki」才会进到这里）——门槛复用"全部 DONE 才取材"的既有执行底座
     * （{@link SupplierWikiSources#snapshot}），并在入口先按条目状态<b>点名拦截</b>：
     * <ul>
     *   <li>存在 STAGED（未执行）/ PENDING / PARSING（进行中）材料 → 拒绝并逐条点名（MS4：不许偷偷
     *       只用已解析的那部分——那会得到一个看着正常但缺页的 Wiki），<b>无跳过选项</b>；</li>
     *   <li>存在 FAILED 材料 → 默认拒绝并点名+铺原始失败原因（MS8.4 默认路径必须走"拦"）；
     *       仅当用户<b>显式勾选</b> {@code skipFailed=true} 才跳过：失败条目临时移出取材范围
     *       （contextStage=archive，重试时恢复），且"本版缺 N 项材料"<b>永久记录</b>在任务行
     *       {@code wiki_missing}（版本 meta 级账本）——页面横幅与对话注入头都会如实带出；</li>
     *   <li>全部 DONE → 复用既有 WIKI 段机制强制重建一版（{@link #runWikiStage}：卡点判定/失败重建
     *       语义逐字保留），编译推进期间 status=WIKI，成功后 READY。</li>
     * </ul>
     */
    public void buildWiki(Long taskId, boolean skipFailed) {
        AdHocTask t = requireActive(taskId);
        if (orchestrating.contains(taskId)) {
            throw new IllegalArgumentException("Wiki 正在编译中，请等待当前编译结束");
        }
        List<SupplierKbEntry> entries = kbService.list(t.getKbCode());
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("请先添加并解析材料，再编译 Wiki");
        }
        List<SupplierKbEntry> notParsed = new ArrayList<>();   // STAGED：还没执行过
        List<SupplierKbEntry> busy = new ArrayList<>();        // PENDING/PARSING：执行中
        List<SupplierKbEntry> failed = new ArrayList<>();      // FAILED：抓取/解析失败
        for (SupplierKbEntry e : entries) {
            switch (e.getStatus() == null ? "" : e.getStatus()) {
                case "DONE" -> { }
                case "STAGED", "RAW" -> notParsed.add(e);
                case "FAILED" -> failed.add(e);
                default -> busy.add(e);
            }
        }
        if (!notParsed.isEmpty() || !busy.isEmpty()) {
            JsonArray blocked = new JsonArray();
            StringBuilder names = new StringBuilder();
            for (SupplierKbEntry e : notParsed) { blocked.add(blockRow(e, "未执行")); names.append('「').append(title(e)).append("」（未执行，请先解析）"); }
            for (SupplierKbEntry e : busy) { blocked.add(blockRow(e, "进行中")); names.append('「').append(title(e)).append("」（解析进行中，请等待完成）"); }
            throw new BuildBlockedException("不能编译 Wiki：还有 " + (notParsed.size() + busy.size())
                    + " 项材料未解析完成——" + names + "。请先点「解析 / 抓取所选材料」并等待全部就绪；"
                    + "未解析的材料不允许被静默跳过（缺页 Wiki 看着正常，比红着更危险）。",
                    "NOT_PARSED", blocked);
        }
        if (!failed.isEmpty()) {
            JsonArray blocked = new JsonArray();
            StringBuilder names = new StringBuilder();
            for (SupplierKbEntry e : failed) {
                blocked.add(blockRow(e, failKindLabel(e)));
                names.append('「').append(title(e)).append("」（").append(failKindLabel(e))
                        .append("：").append(e.getError() == null || e.getError().isBlank() ? "无原因文本" : e.getError()).append("）");
            }
            if (!skipFailed) {
                throw new BuildBlockedException("不能编译 Wiki：有 " + failed.size() + " 项材料失败——" + names
                        + "。默认拦住不给跳过：请先逐条「重试」；确要跳过必须显式勾选「跳过失败项编译」，"
                        + "Wiki 版本将永久记录本版缺 " + failed.size() + " 项材料。",
                        "HAS_FAILED", blocked);
            }
            // 显式跳过（MS8.4）：失败条目临时移出取材范围（snapshot 只收非 archive 的 DONE 条目），
            // 重试时由 parseMaterials 恢复；"本版缺 N 项"落任务行永久记录，revision 号在 build 启动后回填。
            for (SupplierKbEntry e : failed) kbService.setContextStage(e.getId(), "archive");
            t.setWikiMissing(missingJson(failed));
            taskRepo.save(t);
            log.warn("[AdHoc] 任务 {} 用户显式勾选跳过 {} 项失败材料编译——本版缺项已永久记录: {}",
                    taskId, failed.size(), t.getWikiMissing());
        } else if (!t.getWikiMissing().isBlank()) {
            t.setWikiMissing("");   // 完整编译（无跳过）→ 清掉上一版的缺项账
            taskRepo.save(t);
        }
        startPipeline(taskId, STAGE_WIKI, true);   // 复用既有 WIKI 段机制：强制重建一版 + 卡点判定
        log.info("[AdHoc] 任务 {} 用户显式触发 Wiki 编译（跳过失败项={}）", taskId, skipFailed && !failed.isEmpty());
    }

    private static JsonObject blockRow(SupplierKbEntry e, String label) {
        JsonObject o = new JsonObject();
        o.addProperty("id", e.getId());
        o.addProperty("title", title(e));
        o.addProperty("status", e.getStatus() == null ? "" : e.getStatus());
        o.addProperty("label", label);
        o.addProperty("error", e.getError() == null ? "" : e.getError());
        return o;
    }

    /** MS8.1：抓取失败与解析失败分开——URL 材料（单页抓取/站点爬取）算"抓取失败"，本地文件算"解析失败" */
    static String failKindLabel(SupplierKbEntry e) {
        return "url".equals(e.getType()) ? "抓取失败" : "解析失败";
    }

    /** 「本版缺 N 项材料」记录（revision 在 triggerWikiBuild 拿到新版本行后回填） */
    private static String missingJson(List<SupplierKbEntry> failed) {
        JsonObject o = new JsonObject();
        o.addProperty("count", failed.size());
        JsonArray titles = new JsonArray();
        for (SupplierKbEntry e : failed) titles.add(title(e));
        o.add("titles", titles);
        return o.toString();
    }

    // ===== 流水线（同步执行体；生产由 startPipeline 放到虚拟线程） =====

    void runPipeline(Long taskId, String fromStage) {
        runPipeline(taskId, fromStage, false);
    }

    void runPipeline(Long taskId, String fromStage, boolean forceWikiRebuild) {
        AdHocTask task = taskRepo.findById(taskId).orElse(null);
        if (task == null) return;
        try {
            for (int i = STAGES.indexOf(fromStage); i < STAGES.size(); i++) {
                String stage = STAGES.get(i);
                setStage(taskId, stage);
                log.info("[AdHoc] 任务 {} 进入段 {}", taskId, stage);
                if (STAGE_INGEST.equals(stage)) runIngestStage(task);
                else if (STAGE_WIKI.equals(stage)) runWikiStage(task, forceWikiRebuild);
                else throw new IllegalStateException("未知段: " + stage);
            }
            taskRepo.findById(taskId).ifPresent(t -> {
                t.setStatus(STATUS_READY);
                t.setWikiStatus("READY");
                t.setError("");
                taskRepo.save(t);
            });
            log.info("[AdHoc] 任务 {} Wiki 就绪，进入对话待命", taskId);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            markFailed(taskId, "流水线等待被中断（服务可能正在重启），请重试本段");
        } catch (Exception e) {
            markFailed(taskId, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            log.warn("[AdHoc] 任务 {} 流水线失败于段 {}: {}", taskId, currentStatus(taskId), e.getMessage());
        } catch (Throwable t) {
            // Error（OOM/StackOverflow 等）也要落 FAILED：任何出口都不得把任务留在"推进中"永远转圈
            markFailed(taskId, "流水线异常终止: " + t);
            log.error("[AdHoc] 任务 {} 流水线异常终止于段 {}", taskId, currentStatus(taskId), t);
        }
    }

    /** ① 入库解析：来源逐条进知识库（幂等）→ 触发解析 → 等全部材料 DONE */
    private void runIngestStage(AdHocTask task) throws InterruptedException {
        String kbCode = task.getKbCode();
        List<String> lines = sourceLines(task.getDocSources());
        if (lines.isEmpty()) throw new IllegalStateException("任务没有配置文档来源");

        // 1) 逐条入库（已存在同 type+source 则跳过——重试幂等，不产生重复条目）
        Set<String> existing = new HashSet<>();
        for (SupplierKbEntry e : kbService.list(kbCode)) {
            existing.add(e.getType() + "\u0000" + (e.getSource() == null ? "" : e.getSource()));
        }
        for (String value : lines) {
            String type = detectType(value);
            if (existing.contains(type + "\u0000" + value)) continue;
            // KD4 复活护栏：用户显式删除过的来源留了墓碑——「重试本段」重跑 INGEST 不得把它自动带回
            // （否则"删错了想恢复/删对了不想再要"都会被下一次重试悄悄推翻）。恢复只能由用户在
            // 「继续补充材料」里显式再贴一次（appendSources 会清墓碑并提示"已恢复该来源"）。
            if (kbService.removedBefore(kbCode, type, value.trim())) {
                log.info("[AdHoc] 任务 {} INGEST 跳过已删除来源（墓碑，需用户显式重新追加才恢复）: {}", task.getId(), value);
                continue;
            }
            // 站点开关（任务行持久化）只作用于 URL 行；未勾选走 4 参老调用，单页语义一字不变（AC2）。
            // 勾选时 meta.site=true 落在条目上——重试本段/重启后 reparse 仍走站点抓取，不会静默降级。
            if (task.isSiteCrawl() && "url".equals(type)) kbService.add(kbCode, type, value, null, true);
            else kbService.add(kbCode, type, value, null);
        }

        // 2) 触发解析（RAW=刚入库原文引用 / FAILED=上次解析失败；url/pdf/html/office 走异步解析，md、doc 入库即 DONE）
        for (SupplierKbEntry e : kbService.list(kbCode)) {
            if (("RAW".equals(e.getStatus()) || "FAILED".equals(e.getStatus()))
                    && DocParser.PARSABLE_TYPES.contains(e.getType())) {
                kbService.reparse(e.getId());
            }
        }

        // 3) 等待全部材料离开过渡态（DONE=就绪；FAILED=段失败并给出原因）
        waitUntil(task.getId(), () -> {
            List<SupplierKbEntry> entries = kbService.list(kbCode);
            List<String> failed = new ArrayList<>();
            List<String> busy = new ArrayList<>();
            for (SupplierKbEntry e : entries) {
                switch (e.getStatus() == null ? "" : e.getStatus()) {
                    case "DONE" -> { }
                    case "FAILED" -> failed.add(title(e) + "（" + e.getError() + "）");
                    default -> busy.add(title(e) + "[" + e.getStatus() + "]");
                }
            }
            if (!failed.isEmpty()) return "文档解析失败：" + String.join("；", failed) + "——修复后重试本段";
            if (!busy.isEmpty()) return null;   // 继续等
            return entries.isEmpty() ? "知识库没有可解析的材料" : "";
        }, "文档解析等待超时（" + (stepTimeoutMs / 60000) + " 分钟）——未完成材料请重试本段");
    }

    /**
     * ② 编译 Wiki 至 READY：EMPTY → build；BUILDING → 等待；FAILED → 本次调用内自动重建一次
     * （对齐 QuickProbe/Wiki 惯例——否则重启把 BUILDING 置 FAILED 后「重试本段」会永远撞旧 FAILED 行），
     * 重建仍 FAILED 才置段失败；READY → 完成。状态读取走版本行轻量单读，不做来源指纹重算。
     * <p>
     * <b>READY 不等于成功</b>（11-17-adhoc-blocker-notify 决策 5）：编译产物里检出 {@code 【卡点】}
     * 说明这版 Wiki 是残缺的（旧行为会把它当成功产物置 READY，后续对话/改代码都基于残缺知识——这是缺陷）。
     * 此时本段置 FAILED、问题原文进阶段卡与页面待确认卡、并推飞书；用户在对话框答复后点「重试本段」，
     * 靠 {@code blocked_revision} 认出"这一版已经提过卡点"→ 触发重新编译（build 每次都产生新版本行），
     * 而不是拿同一版再次拒绝（否则续跑变成死路）。
     */
    private void runWikiStage(AdHocTask task) throws InterruptedException {
        runWikiStage(task, false);
    }

    /**
     * @param forceRebuild true = 追加材料触发（S3）：当前 READY 版本还没吃进新材料，先强制重建一版再走
     *                     卡点判定（build 每次产生新版本行；只强制一次，新版本 READY 后按既有语义收尾）
     */
    private void runWikiStage(AdHocTask task, boolean forceRebuild) throws InterruptedException {
        final boolean[] rebuilt = { false };
        final boolean[] forcePending = { forceRebuild };
        final Long[] rejectedRevision = { task.getBlockedRevision() };   // 上次因卡点被拒的版本（跨重试持久）
        waitUntilAlive(task.getId(), () -> {
            SupplierWikiRevision latest = wikiRevisions.findFirstByKbCodeOrderByIdDesc(task.getKbCode()).orElse(null);
            String status = latest == null ? "EMPTY" : (latest.getStatus() == null ? "EMPTY" : latest.getStatus());
            updateWikiStatus(task.getId(), status);
            switch (status) {
                case "READY":
                    if (forcePending[0]) {
                        // 追加材料后的强制重编译：这一版 READY 是追加前的旧版本——重建一版把新材料吃进去
                        forcePending[0] = false;
                        log.info("[AdHoc] 任务 {} 追加材料触发 Wiki 重编译（旧版本 #{}）", task.getId(), latest.getId());
                        return triggerWikiBuild(task);
                    }
                    String blocker = wikiStandblockQuestion(latest);
                    if (blocker == null) return "";
                    if (latest.getId() != null && latest.getId().equals(rejectedRevision[0])) {
                        // 用户已答复并重试本段：这一版的拒绝已消费 → 重新编译一版，而不是原地再拒一次
                        rejectedRevision[0] = null;
                        clearBlockedRevision(task.getId());
                        return triggerWikiBuild(task);
                    }
                    rejectedRevision[0] = latest.getId();
                    markWikiBlocked(task.getId(), latest.getId(), blocker);
                    return "Wiki 编译产物里留着待确认问题，本段不置 READY（残缺 Wiki 不当成功产物）：\n" + blocker
                            + "\n——在对话框答复后点「重试本段」重新编译";
                case "BUILDING":
                    return null;
                case "FAILED":
                    if (rebuilt[0]) return "Wiki 编译失败：" + (latest.getError() == null || latest.getError().isBlank() ? "未知原因" : latest.getError());
                    rebuilt[0] = true;
                    forcePending[0] = false;   // 这次重建同样会吃进新材料，强制重建已兑现
                    return triggerWikiBuild(task);
                default:   // EMPTY
                    forcePending[0] = false;   // 首版本来就会包含新材料，强制重建已兑现
                    return triggerWikiBuild(task);
            }
        // 12-04-wiki：存活感知等待——心跳=最新 revision 行进度指纹（编译线程 phase()/逐源
        // completedSources/save 都会动它）。只要编译在推进就顺延，慢不再被误杀；
        // 静止满 wikiStallMs 才判卡死；stepTimeoutMs 仅作死循环硬兜底。
        }, () -> {
            SupplierWikiRevision latest = wikiRevisions.findFirstByKbCodeOrderByIdDesc(task.getKbCode()).orElse(null);
            if (latest == null) return "none";
            return latest.getId() + "|" + latest.getUpdatedAt() + "|" + latest.getCompletedSources()
                    + "|" + latest.getPhase() + "|" + latest.getStatus();
        },
        "Wiki 编译疑似卡死（" + (wikiStallMs / 60000) + " 分钟无进度心跳）——重试本段将凭抽取缓存从断点续跑",
        "Wiki 编译等待超过绝对上限（" + (stepTimeoutMs / 60000) + " 分钟），请重试本段");
    }

    /** Wiki 段卡点：记下被拒版本（重试据此重新编译）+ 走与对话轮同一套"待确认卡 + 飞书推送"落库 */
    private void markWikiBlocked(Long taskId, Long revisionId, String question) {
        try {
            taskRepo.findById(taskId).ifPresent(t -> {
                t.setBlockedRevision(revisionId);
                taskRepo.save(t);
            });
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 记录被拒 Wiki 版本失败: {}", taskId, ex.getMessage());
        }
        markStandblock(taskId, question);
    }

    /** 被拒版本的拒绝已消费（用户答复后重试 → 重新编译）：清掉锚点，让新一版能重新被判定 */
    private void clearBlockedRevision(Long taskId) {
        try {
            taskRepo.findById(taskId).ifPresent(t -> {
                if (t.getBlockedRevision() != null) {
                    t.setBlockedRevision(null);
                    taskRepo.save(t);
                }
            });
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 清除被拒 Wiki 版本失败: {}", taskId, ex.getMessage());
        }
    }

    /** 触发一次 Wiki 编译：null=已启动（或已有并发编译），转入等待；非 null=启动失败，作为段失败原因抛出 */
    private String triggerWikiBuild(AdHocTask task) {
        try {
            var row = wikiService.build(wikiJob(task));
            attachMissingRevision(task.getId(), row == null ? null : row.getId());
            return null;
        } catch (IllegalArgumentException ex) {
            String msg = ex.getMessage() == null ? "" : ex.getMessage();
            if (msg.contains("正在编译")) return null;   // 并发编译——等待即可
            return "Wiki 编译启动失败：" + msg;
        }
    }

    /**
     * 把「本版缺 N 项材料」记录挂到刚启动的版本行上（MS8.4 永久账本）：wikiMissing 非空即回填/刷新
     * revision——同一次编译里的自动重建（FAILED 重建 / 卡点重编译）缺项集合不变，账本跟着最新版本走。
     */
    private void attachMissingRevision(Long taskId, Long revisionId) {
        if (revisionId == null) return;
        try {
            taskRepo.findById(taskId).ifPresent(t -> {
                String m = t.getWikiMissing();
                if (m.isBlank()) return;
                try {
                    JsonObject o = JsonParser.parseString(m).getAsJsonObject();
                    o.addProperty("revision", revisionId);
                    t.setWikiMissing(o.toString());
                    taskRepo.save(t);
                } catch (RuntimeException ignore) {
                    // 记录损坏不阻断编译（横幅降级为不显示缺项账）
                }
            });
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 缺项账本回填版本失败: {}", taskId, ex.getMessage());
        }
    }

    /**
     * transient SupplierJob 适配器（<b>从不落库</b>）：{@link SupplierWikiService} 现有签名以 job 为上下文
     * 载体（实际只读 knowledgeMode/instanceId/supplierCode/supplierName/docsJson 五个字段，编译与版本行
     * 全部按 kbCode 归属），本模块用一次性对象满足签名，避免改它一行、也避免往 supplier_job 表塞行。
     */
    SupplierJob wikiJob(AdHocTask task) {
        SupplierJob adapter = new SupplierJob();
        adapter.setSupplierCode(task.getKbCode());
        adapter.setSupplierName(task.getName());
        adapter.setKnowledgeMode("WIKI");
        adapter.setInstanceId(task.getInstanceId());
        adapter.setDocsJson("[]");   // 来源已由 INGEST 段入库，编译前无需再同步
        return adapter;
    }

    // ===== 等待原语（sleeper/超时可注入，单测快进） =====

    /** 等待探针：null=继续等；空串=成功；其余=段失败原因 */
    private interface WaitProbe { String check(); }

    /** 进度心跳探针：返回一个"进度指纹"字符串；两次取值不同即视为工作仍在推进 */
    private interface Heartbeat { String sample(); }

    /**
     * 轮询等待，每轮先确认任务还存在——用户删除运行中任务后，流水线在下一个轮询点（≤pollInterval）
     * 自行终止，不再触发后续 Wiki 编译等实例侧开销。
     */
    private void waitUntil(Long taskId, WaitProbe probe, String timeoutHint) throws InterruptedException {
        long elapsed = 0;
        while (true) {
            if (taskRepo.findById(taskId).isEmpty()) throw new IllegalStateException("任务已删除，流水线终止");
            String result = probe.check();
            if (result != null) {
                if (result.isBlank()) return;
                throw new IllegalStateException(result);
            }
            if (elapsed >= stepTimeoutMs) throw new IllegalStateException(timeoutHint);
            sleeper.sleep(pollIntervalMs);
            elapsed += pollIntervalMs;
        }
    }

    /**
     * 存活感知等待（12-04-wiki）：不再用固定墙钟判超时，而是——
     * <ul>
     *   <li>probe 给出终局（空串成功 / 非空失败）→ 立即返回/抛出（语义同 {@link #waitUntil}）；</li>
     *   <li>heartbeat 指纹每轮变化 → 重置停滞计时，"慢但活着"的编译永不误杀；</li>
     *   <li>指纹连续静止 ≥ {@code wikiStallMs} → 抛 stallHint（真卡死）；</li>
     *   <li>总时长 ≥ {@code stepTimeoutMs}（绝对上限兜底）→ 抛 hardHint；</li>
     *   <li>任务被删除 → 立即终止（沿用既有语义）。</li>
     * </ul>
     * 单测快进：sleeper/pollIntervalMs/wikiStallMs/stepTimeoutMs 全可注入，elapsed 按 poll 累加非真实睡眠。
     */
    private void waitUntilAlive(Long taskId, WaitProbe probe, Heartbeat heartbeat,
                                String stallHint, String hardHint) throws InterruptedException {
        long elapsed = 0, sinceProgress = 0;
        String last = null;
        boolean stallWarned = false;
        while (true) {
            if (taskRepo.findById(taskId).isEmpty()) throw new IllegalStateException("任务已删除，流水线终止");
            String result = probe.check();
            if (result != null) {
                if (result.isBlank()) return;
                throw new IllegalStateException(result);
            }
            String hb = heartbeat.sample();
            if (!hb.equals(last)) { last = hb; sinceProgress = 0; stallWarned = false; }   // 有推进 → 顺延
            else sinceProgress += pollIntervalMs;
            if (sinceProgress >= wikiStallMs) throw new IllegalStateException(stallHint);
            if (elapsed >= stepTimeoutMs) throw new IllegalStateException(hardHint);
            // 接近停滞阈值时点名一次（不刷屏）：让用户知道系统看见的仍是活的编译而非死等
            if (!stallWarned && sinceProgress >= wikiStallMs * 3 / 4) {
                stallWarned = true;
                log.warn("[AdHoc] 任务 {} 等待已静止 {} 分钟（阈值 {} 分钟将判卡死）——若编译仍在推进会自动顺延",
                        taskId, sinceProgress / 60000, wikiStallMs / 60000);
            }
            sleeper.sleep(pollIntervalMs);
            elapsed += pollIntervalMs;
        }
    }

    // ===== 段状态读写 =====

    private String currentStatus(Long taskId) {
        return taskRepo.findById(taskId).map(AdHocTask::getStatus).orElse("");
    }

    private void setStage(Long taskId, String stage) {
        taskRepo.findById(taskId).ifPresent(t -> {
            t.setStatus(stage);
            t.setError("");
            taskRepo.save(t);
        });
    }

    private void updateWikiStatus(Long taskId, String wikiStatus) {
        taskRepo.findById(taskId).ifPresent(t -> {
            if (!wikiStatus.equals(t.getWikiStatus())) {
                t.setWikiStatus(wikiStatus);
                taskRepo.save(t);
            }
        });
    }

    private void markFailed(Long taskId, String message) {
        try {
            taskRepo.findById(taskId).ifPresent(t -> {
                String m = message == null || message.isBlank() ? "未知错误" : message;
                t.setError(m.length() > 3900 ? m.substring(0, 3900) + "…" : m);
                taskRepo.save(t);
            });
        } catch (Exception e) {
            log.warn("[AdHoc] 任务 {} 失败状态落库失败: {}", taskId, e.getMessage());
        }
    }

    /** 纯函数便于单测：由 status+error 推导某段的展示状态（DONE/RUNNING/FAILED/PENDING） */
    static String stepStatus(String status, String error, String stageKey) {
        if (STATUS_READY.equals(status)) return "DONE";
        int cur = STAGES.indexOf(status == null ? "" : status);
        int idx = STAGES.indexOf(stageKey);
        if (cur < 0 || idx < 0) return "PENDING";
        if (idx < cur) return "DONE";
        if (idx > cur) return "PENDING";
        return error == null || error.isBlank() ? "RUNNING" : "FAILED";
    }

    // ===== 对话待命（A3）：Wiki 入口注入 + 实例主会话 =====

    /** Wiki 页面清单项（注入用摘要，不含正文） */
    public record PageBrief(String id, String title, String summary) {}

    /** 轻量 Wiki 快照：一行版本记录 + manifest 页面清单（零文件 IO，热路径每轮对话可读） */
    public record WikiSnapshot(String status, Long revision, int sourceCount, String directory,
                               String phase, String error, List<PageBrief> pages) {
        static final WikiSnapshot EMPTY = new WikiSnapshot("EMPTY", null, 0, "", "", "", List.of());
    }

    /**
     * 尚未编译进当前 Wiki 版本的材料变更（MS5 脏计数，S3 诚实提示）：count=条数，titles=条目标题。
     * 判定锚点 = 最新一条 READY 版本行的创建时间（build 在该时刻取来源快照）——之后<b>新增（createdAt）
     * 或重新解析/人工校正（updatedAt）</b>的条目这一版都没吃到。Wiki 从未 READY 时返回 {@link #NONE}
     * （"尚未就绪"话术已覆盖该情形）。
     */
    public record PendingMaterials(int count, List<String> titles) {
        public static final PendingMaterials NONE = new PendingMaterials(0, List.of());
    }

    /** 轻量单行读 + KB 列表比对（零文件 IO / 零指纹重算，热路径纪律同 wikiSnapshot） */
    PendingMaterials pendingMaterials(String kbCode) {
        try {
            SupplierWikiRevision ready = wikiRevisions.findFirstByKbCodeAndStatusOrderByIdDesc(kbCode, "READY").orElse(null);
            if (ready == null || ready.getCreatedAt() == null) return PendingMaterials.NONE;
            List<String> titles = new ArrayList<>();
            for (SupplierKbEntry e : kbService.list(kbCode)) {
                boolean addedAfter = e.getCreatedAt() != null && e.getCreatedAt().isAfter(ready.getCreatedAt());
                boolean changedAfter = e.getUpdatedAt() != null && e.getUpdatedAt().isAfter(ready.getCreatedAt());
                if (addedAfter || changedAfter) titles.add(title(e));
            }
            return titles.isEmpty() ? PendingMaterials.NONE : new PendingMaterials(titles.size(), List.copyOf(titles));
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 新增材料盘点失败（不阻断对话）: kb={}, {}", kbCode, ex.getMessage());
            return PendingMaterials.NONE;
        }
    }

    /**
     * 已删除、但删除动作发生在"当前 Wiki 版本快照时刻之后"的来源数（KD3 修正版：只提示不自动重编译）。
     * <p>
     * 判定锚点与 {@link #pendingMaterials} 对称——最新一条 READY 版本行的创建时间。此时刻之后写入的墓碑
     * 对应的内容仍留在当前 Wiki 里（那一版没吃到"删除"），需要用户显式点「编译 LLM Wiki」重出一版才生效。
     * Wiki 从未 READY 时返回 0（"尚未就绪"话术已覆盖）。用户重新显式追加会清墓碑，计数自然回落。
     */
    long pendingRemovalCount(String kbCode) {
        try {
            SupplierWikiRevision ready = wikiRevisions.findFirstByKbCodeAndStatusOrderByIdDesc(kbCode, "READY").orElse(null);
            if (ready == null || ready.getCreatedAt() == null) return 0;
            return kbService.removedCountSince(kbCode, ready.getCreatedAt());
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 已移除材料盘点失败（不阻断）: kb={}, {}", kbCode, ex.getMessage());
            return 0;
        }
    }

    /** 轻量单行读 + KB 列表比对（零文件 IO / 零指纹重算，热路径纪律同 wikiSnapshot） */
    MaterialFacts materialFacts(String kbCode) {
        try {
            int staged = 0, parsing = 0, done = 0, failed = 0;
            for (SupplierKbEntry e : kbService.list(kbCode)) {
                switch (e.getStatus() == null ? "" : e.getStatus()) {
                    case "DONE" -> done++;
                    case "FAILED" -> failed++;
                    case "STAGED", "RAW", "" -> staged++;
                    default -> parsing++;
                }
            }
            return new MaterialFacts(staged, parsing, done, failed);
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 材料状态盘点失败（不阻断对话）: kb={}, {}", kbCode, ex.getMessage());
            return MaterialFacts.EMPTY;
        }
    }

    WikiSnapshot wikiSnapshot(String kbCode) {
        SupplierWikiRevision latest = wikiRevisions.findFirstByKbCodeOrderByIdDesc(kbCode).orElse(null);
        if (latest == null) return WikiSnapshot.EMPTY;
        String status = latest.getStatus() == null ? "EMPTY" : latest.getStatus();
        return new WikiSnapshot(status, latest.getId(), latest.getSourceCount(),
                latest.getDirectory() == null ? "" : latest.getDirectory(),
                latest.getPhase() == null ? "" : latest.getPhase(),
                latest.getError() == null ? "" : latest.getError(),
                "READY".equals(status) ? parsePageBriefs(latest.getManifestJson()) : List.of());
    }

    /** 纯函数便于单测：manifestJson → 页面清单摘要（id/title/summary）；解析失败按空清单（注入降级为无清单） */
    static List<PageBrief> parsePageBriefs(String manifestJson) {
        List<PageBrief> briefs = new ArrayList<>();
        try {
            JsonObject manifest = JsonParser.parseString(manifestJson == null || manifestJson.isBlank() ? "{}" : manifestJson).getAsJsonObject();
            if (!manifest.has("pages") || !manifest.get("pages").isJsonArray()) return briefs;
            for (var el : manifest.getAsJsonArray("pages")) {
                if (!el.isJsonObject()) continue;
                JsonObject p = el.getAsJsonObject();
                briefs.add(new PageBrief(text(p, "id"), text(p, "title"), text(p, "summary")));
            }
        } catch (RuntimeException ignore) {
            // manifest 异常不阻断对话：降级为无页面清单
        }
        return briefs;
    }

    /**
     * 材料状态事实快照（MS7 注入头如实描述用）：staged=已登记未解析（未执行），parsing=解析/抓取进行中，
     * done=已解析，failed=抓取/解析失败。让模型不许声称读过没有的东西。
     */
    public record MaterialFacts(int staged, int parsing, int done, int failed) {
        public static final MaterialFacts EMPTY = new MaterialFacts(0, 0, 0, 0);
        public int total() { return staged + parsing + done + failed; }
    }

    /**
     * 纯函数便于单测（A3 注入面）：拼「任务 LLM Wiki 可定位入口」头部——版本 + 索引/页面/原文路径 +
     * 页面清单（id/标题/摘要，≤{@value #MAX_HEADER_PAGES} 页，总长 ≤{@value #MAX_HEADER_CHARS} 字符）。
     * <b>只注入入口不注入全文</b>：几十页正文会吃光上下文，agent 按路径 Read 即可。
     * 措辞遵守 WORDING_RULE 纪律（本段自身无禁词；纪律句由 {@link #buildChatPrompt} 尾部统一拼接）。
     * <p>
     * Wiki 未就绪（DRAFT 手动模式，或版本行 EMPTY/BUILDING/FAILED）时<b>不注入入口段</b>，
     * 只给"当前阶段 + 材料事实"的如实说明——对话本身任何阶段都允许（见 {@link #ask}）。
     */
    static String wikiHeaderBlock(String taskName, String taskStatus, WikiSnapshot wiki) {
        return wikiHeaderBlock(taskName, taskStatus, wiki, PendingMaterials.NONE, MaterialFacts.EMPTY);
    }

    /** 兼容既有调用/测试的两参形态（无材料事实） */
    static String wikiHeaderBlock(String taskName, String taskStatus, WikiSnapshot wiki, PendingMaterials pending) {
        return wikiHeaderBlock(taskName, taskStatus, wiki, pending, MaterialFacts.EMPTY);
    }

    /**
     * 带「材料变更尚未编译进当前 Wiki 版本」诚实提示 + 材料事实的版本（MS5/MS7）：
     * pending 非空时提示紧跟任务名行注入（放在最前面，防御性截断也切不掉它）——否则用户会以为
     * 模型已经读过他刚登记/刚重新解析的材料。facts 非空时如实写明"已登记未解析 N 条 / 已解析 M 条"。
     */
    static String wikiHeaderBlock(String taskName, String taskStatus, WikiSnapshot wiki,
                                  PendingMaterials pending, MaterialFacts facts) {
        StringBuilder sb = new StringBuilder();
        sb.append("【临时需求任务】").append(taskName == null || taskName.isBlank() ? "(未命名)" : taskName).append('\n');
        String hint = pendingHint(pending);
        if (!hint.isEmpty()) sb.append(hint).append('\n');
        String status = wiki == null ? "EMPTY" : wiki.status();
        if (wiki != null && "READY".equals(status)) {
            sb.append("【任务 LLM Wiki】版本 #").append(wiki.revision()).append("（").append(wiki.sourceCount()).append(" 个来源）已就绪。\n");
            if (facts != null && facts.staged() > 0) {
                sb.append("另有 ").append(facts.staged()).append(" 条材料已登记但未解析，不在任何 Wiki 版本里；已解析 ").append(facts.done()).append(" 条。\n");
            }
            String dir = wiki.directory();
            sb.append("索引先读：").append(dir).append("/wiki/index.md；页面正文 ").append(dir).append("/wiki/<页面ID>.md；原文 ").append(dir).append("/raw/<来源ID>.md（均允许 Read）。\n");
            if (!wiki.pages().isEmpty()) {
                sb.append("页面清单（按需 Read，禁止凭记忆猜测）：\n");
                int shown = 0;
                for (PageBrief p : wiki.pages()) {
                    if (shown >= MAX_HEADER_PAGES) {
                        sb.append("- ……其余 ").append(wiki.pages().size() - shown).append(" 页见 index.md\n");
                        break;
                    }
                    String summary = p.summary() == null ? "" : p.summary().strip();
                    if (summary.length() > 160) summary = summary.substring(0, 160) + "…";
                    sb.append("- ").append(p.id()).append('｜').append(p.title()).append(summary.isEmpty() ? "" : "：" + summary).append('\n');
                    shown++;
                }
            }
            sb.append("规则：回答本任务接口/字段/流程问题前先读相关页面并引用页面 ID；Wiki 未覆盖的内容明说，不得猜测；只做用户本轮吩咐的事，不要重跑或中断其他任务。");
        } else {
            // 未就绪（手动模式 DRAFT / 版本行 EMPTY/BUILDING/FAILED）：不注入入口段，只给如实的阶段说明
            // + 材料事实 + 指路——对话本身不设阶段门禁（见 ask），别让用户在编译期"什么都不能说"
            sb.append("该任务 Wiki 尚未就绪（当前阶段：").append(stageHint(taskStatus, wiki)).append("）。");
            if (facts != null && facts.total() > 0) {
                sb.append("材料状态：已解析 ").append(facts.done()).append(" 条");
                if (facts.staged() > 0) sb.append("，已登记但未解析 ").append(facts.staged()).append(" 条（模型没有读过它们）");
                if (facts.parsing() > 0) sb.append("，解析/抓取进行中 ").append(facts.parsing()).append(" 条");
                if (facts.failed() > 0) sb.append("，抓取/解析失败 ").append(facts.failed()).append(" 条");
                sb.append("。");
            }
            sb.append("本任务为手动模式：材料需用户点「解析 / 抓取所选材料」才会解析，Wiki 需用户点「编译 LLM Wiki」才会编译。");
            sb.append("如需引用文档请直接给路径；本轮不要声称读过 Wiki，也不要猜测其内容。");
        }
        String header = sb.toString();
        if (header.length() > MAX_HEADER_CHARS) header = header.substring(0, MAX_HEADER_CHARS) + "\n……（清单超长已截断，完整页面索引见 index.md）";
        return header;
    }

    /** 纯函数便于单测：材料变更提示行（MS5 脏提示 + S3 诚实上下文；最多列 5 个标题，每个 ≤40 字符） */
    static String pendingHint(PendingMaterials pending) {
        if (pending == null || pending.count() <= 0) return "";
        StringBuilder sb = new StringBuilder("⚠️ 本任务有 ").append(pending.count())
                .append(" 项材料变更（新增/重新解析）尚未编译进当前 Wiki 版本，涉及：");
        int shown = 0;
        for (String t : pending.titles()) {
            if (shown >= 5) { sb.append("……等"); break; }
            if (shown > 0) sb.append('、');
            sb.append(t != null && t.length() > 40 ? t.substring(0, 40) + "…" : t);
            shown++;
        }
        sb.append("。需用户点「编译 LLM Wiki」才会生效，本版 Wiki 落后于材料。回答涉及这些材料的问题前，先按知识库索引 Read 其来源/产物原文；不得声称当前 Wiki 已覆盖它们，也不得猜测其内容。");
        return sb.toString();
    }

    /** 纯函数便于单测：Wiki 未就绪时的"当前阶段"说明（任务段 + 版本状态/编译阶段/失败原因） */
    static String stageHint(String taskStatus, WikiSnapshot wiki) {
        String stage = STAGE_INGEST.equals(taskStatus) ? "入库解析中（旧自动流水线遗留段）"
                : STAGE_WIKI.equals(taskStatus) ? "编译 Wiki 中"
                : STATUS_READY.equals(taskStatus) ? "对话待命"
                : STATUS_DRAFT.equals(taskStatus) ? "草稿（手动模式：材料待解析 / Wiki 待编译）"
                : taskStatus == null || taskStatus.isBlank() ? "未知" : taskStatus;
        String ws = wiki == null ? "EMPTY" : wiki.status();
        if ("BUILDING".equals(ws)) {
            return stage + " · Wiki 正在编译" + (wiki.phase().isBlank() ? "" : "（" + wiki.phase() + "）");
        }
        if ("FAILED".equals(ws)) {
            return stage + " · Wiki 上次编译失败：" + (wiki.error().isBlank() ? "未知原因" : wiki.error());
        }
        return stage + " · Wiki 尚未编译";
    }

    /**
     * 对话轮提问纪律（11-17-adhoc-blocker-notify 决策 2）：与 {@link SupplierJobService#WORDING_RULE} 并列的
     * 独立常量（便于单测直接断言文案）。核心是"先问再改"：需要用户拍板的事一律先输出一行 {@code 【卡点】}
     * + 具体问题，然后本轮不改任何代码、不写任何文件；用户下一句自然进同一主会话即视为答复
     * （本服务不新建 lane、不 steer、不打断、不新造注入机制）。
     * <p>
     * 卡点标记沿用全项目唯一协议 {@link SupplierJobService#STANDBLOCK}（{@code (?m)^\s*【卡点】}），
     * 不另造词、不拷正则。
     * <p>
     * <b>已知局限（如实写明，不吹成硬保证）</b>：这是提示词级约束，<b>无法硬拦</b> agent "先改完再问"。
     * 缓解有两处：①本纪律把顺序写死——"输出【卡点】之前不得调用任何写文件/改配置的工具"；
     * ②页面展示本轮工具动作流水（{@link #chatProgressListener} 把当前工具实时回写进 agent 行），
     * 并在命中卡点时用 {@link #writeActionBanner} 把本轮出现过的写类工具动作明写在回复里，
     * 让用户看得见它到底动没动。要真硬保证得在工具层拦截（TerminalSession/CLI 侧禁写），超出本任务范围。
     */
    static final String ASK_DISCIPLINE = """

            【提问纪律 · 需要用户拍板的事先问，别猜着改】
            命中下列任一情况，本轮必须先提问、后动手：
            1. 要改配置文件，或需要新增/修改配置项；
            2. 业务参数取值无法从材料中确定（例：多酒店查价的酒店数量上限、超时秒数、分页大小、金额精度）；
            3. 改动会影响线上行为或线上数据（含数据订正、开关默认值、对外接口字段）；
            4. 同一句吩咐存在两种以上合理解释，且选哪种会导致不同结果；
            5. 要动的文件不在本任务 Wiki 覆盖范围内，或 Wiki 与真实代码/文档冲突。
            做法（顺序不得颠倒）：
            - 在输出中另起一行、以【卡点】开头写清要用户拍板的具体问题（可给 A/B/C 选项），然后结束本轮；
            - 输出【卡点】之前不得调用任何写文件、改配置、提交类的工具；命中上述情况时本轮不改任何代码、不写任何文件；
            - 用户会在本对话直接回一句作为答复，收到后按答复继续，不要另起会话、不要重做已完成的部分。
            不必问的：纯实现细节（变量命名、局部写法、日志文案、内部函数拆分）——自行决定并在回复里说明即可。
            注意：【卡点】必须是此刻真正在向用户提出的问题；转述规则、举例说明时不要使用该标记行。
            """;

    /**
     * 纯函数便于单测（A3 注入面）：每轮对话消息 = Wiki 入口头部 + 用户原文 + 提问纪律 + 措辞纪律。
     * 对话轮不走 ACTION_SPEC，须自带 {@link SupplierJobService#WORDING_RULE}（对齐 buildAskMessage 的
     * 注入面纪律，见 SupplierPromptWordingTest——本注入面不得遗漏）。
     * 提问纪律 {@link #ASK_DISCIPLINE} 排在措辞纪律<b>之前</b>：WORDING_RULE 是所有注入面统一的收尾句，
     * 既有断言（prompt 以 WORDING_RULE 结尾）与 agent 的阅读顺序都依赖它留在最后。
     */
    static String buildChatPrompt(String wikiHeader, String question) {
        return wikiHeader + "\n\n【用户吩咐】\n" + question.strip() + "\n"
                + ASK_DISCIPLINE + SupplierJobService.WORDING_RULE;
    }

    // ===== 卡点判定 / 问题原文 / 通知文案（纯函数，便于单测） =====

    /**
     * 纯函数便于单测：终局文本是否命中卡点。
     * 直接复用 {@link SupplierJobService#STANDBLOCK}（全项目一套协议），本类不再拷一份正则。
     */
    static boolean isStandblock(String text) {
        return text != null && SupplierJobService.STANDBLOCK.matcher(text).find();
    }

    /**
     * 纯函数便于单测：从命中文本里取出问题原文（自 {@code 【卡点】} 标记行起到文本末尾，含标记本身）。
     * 未命中返回 null；超长截断到 {@value #MAX_QUESTION_CHARS} 字符（卡片与飞书私聊共用同一份）。
     */
    static String extractStandblockQuestion(String text) {
        if (text == null) return null;
        var m = SupplierJobService.STANDBLOCK.matcher(text);
        if (!m.find()) return null;
        String question = text.substring(m.start()).strip();
        return question.length() > MAX_QUESTION_CHARS ? question.substring(0, MAX_QUESTION_CHARS) + "…" : question;
    }

    /**
     * 纯函数便于单测：Wiki 版本行里是否藏着卡点（决策 5——编译产物含【卡点】时该段不得置 READY）。
     * <p>
     * 只能看 AdHoc 侧读得到的东西：manifestJson（解码后逐字段扫 pages 的 title/summary/content 与 warnings）、
     * phase、error。<b>必须解码 JSON 再扫</b>——manifest 里的换行是转义的 {@code \n} 字面量，
     * 直接对原始 JSON 串用 {@code (?m)^} 多行正则永远匹配不到。
     * <p>
     * 已知覆盖不到的情形（如实说明）：模型把【卡点】写在 JSON <b>外面</b>时，
     * {@code SupplierWikiContract.json} 会判定"非完整 JSON"→ 该来源抽取失败被跳过 → 版本行照样 READY，
     * 只留下 warnings 里的资料缺口，卡点原文只进了 stderr。要捞回这段原文必须改 SupplierWikiService
     * 的编译链（本任务硬约束：只动 AdHoc 这条链），故此处不假装能检出。
     *
     * @return 问题原文；未检出返回 null
     */
    static String wikiStandblockQuestion(SupplierWikiRevision row) {
        if (row == null) return null;
        String direct = extractStandblockQuestion(row.getError());
        if (direct == null) direct = extractStandblockQuestion(row.getPhase());
        if (direct != null) return direct;
        try {
            JsonObject manifest = JsonParser.parseString(
                    row.getManifestJson() == null || row.getManifestJson().isBlank() ? "{}" : row.getManifestJson()).getAsJsonObject();
            if (manifest.has("pages") && manifest.get("pages").isJsonArray()) {
                for (var el : manifest.getAsJsonArray("pages")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject p = el.getAsJsonObject();
                    for (String field : List.of("content", "summary", "title")) {
                        String hit = extractStandblockQuestion(text(p, field));
                        if (hit != null) return hit;
                    }
                }
            }
            if (manifest.has("warnings") && manifest.get("warnings").isJsonArray()) {
                for (var el : manifest.getAsJsonArray("warnings")) {
                    if (!el.isJsonPrimitive()) continue;
                    String hit = extractStandblockQuestion(el.getAsString());
                    if (hit != null) return hit;
                }
            }
        } catch (RuntimeException ignore) {
            // manifest 解析不出来 = 检不出卡点；此时版本行本身的 status/error 已由既有逻辑处理
        }
        return null;
    }

    /**
     * 纯函数便于单测：本轮工具动作 → 写操作警示条（没有写类工具返回空串）。
     * 存在理由见 {@link #ASK_DISCIPLINE} 的"已知局限"：提示词拦不住，就让用户看见它动过什么。
     */
    static String writeActionBanner(List<String> toolNames) {
        List<String> hits = new ArrayList<>();
        for (String n : toolNames == null ? List.<String>of() : toolNames) {
            if (n == null) continue;
            String name = n.strip();
            if (WRITE_TOOLS.contains(name) && !hits.contains(name)) hits.add(name);
        }
        if (hits.isEmpty()) return "";
        return "\n\n> ⚠️ 本轮在提问之前已出现可写工具动作：" + String.join("、", hits)
                + "（Bash 读写两用，未必真的落盘）。提问纪律要求先问再改，请人工复核这些动作有没有改动文件/配置，再决定怎么答复。";
    }

    /** 纯函数便于单测：卡点飞书私聊文案（决策 4 指定格式，逐字对齐） */
    static String standblockNotice(String taskName, String question) {
        return "【临时需求·待确认】" + (taskName == null || taskName.isBlank() ? "(未命名)" : taskName)
                + "\n" + question.strip() + "\n\n直接在本对话回复即可，我会继续。";
    }

    /**
     * 命中卡点后的双写（决策 3+4）：
     * <ol>
     *   <li>先把问题原文落 {@code pending_question} —— <b>页面待确认卡是权威事实源</b>，落库成功即用户一定能看到；</li>
     *   <li>再推飞书私聊提醒（{@link FeishuBotService#notifyUserChecked}：与 notifyUser 同一条投递路径，
     *       区别只是把失败原因返回来），成功记 {@code notified_at}，失败把原因记进 {@code notify_error}；</li>
     *   <li>推送失败绝不影响第 1 步：卡片照旧显示，只多一行"飞书通知失败：&lt;原因&gt;"——不静默。</li>
     * </ol>
     * 取舍说明：没有改 {@code notifyUser} 的 void 签名（两个既有调用方 EmployeeService/E2EOrchestrator 的
     * "尽力而为、不阻塞"行为一字未变，AC5），而是新增返回结果的姊妹方法，失败原因由本模块自己落库。
     */
    void markStandblock(Long taskId, String question) {
        AdHocTask t = taskRepo.findById(taskId).orElse(null);
        if (t == null || question == null || question.isBlank()) return;
        t.setPendingQuestion(question);
        t.setNotifyError("");
        t.setNotifiedAt(null);
        try {
            taskRepo.save(t);
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 待确认问题落库失败: {}", taskId, ex.getMessage());
        }

        FeishuBotService.NotifyResult result;
        try {
            BotInstance inst = t.getInstanceId() == null ? null : instanceRepo.findById(t.getInstanceId()).orElse(null);
            result = feishuBotService.notifyUserChecked(t.getInstanceId(),
                    inst == null ? null : inst.getAuthorizedOpenId(), standblockNotice(t.getName(), question));
        } catch (RuntimeException ex) {
            result = new FeishuBotService.NotifyResult(false,
                    "推送异常: " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
        if (result == null) result = new FeishuBotService.NotifyResult(false, "推送无结果（通道未返回）");
        try {
            if (result.ok()) {
                t.setNotifiedAt(LocalDateTime.now());
                t.setNotifyError("");
            } else {
                t.setNotifyError(truncate(result.reason(), 900));
            }
            taskRepo.save(t);
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 通知结果落库失败: {}", taskId, ex.getMessage());
        }
        if (result.ok()) log.info("[AdHoc] 任务 {} 命中卡点，已落待确认并推送飞书私聊，等用户在对话框答复", taskId);
        else log.warn("[AdHoc] 任务 {} 命中卡点，飞书通知失败（页面待确认卡仍为权威事实源）: {}", taskId, result.reason());
    }

    /** 用户在对话框发下一句即视为答复：清空待确认（卡片收起），本轮在同一主会话自然续接上下文 */
    private void clearStandblock(AdHocTask t) {
        if (t.getPendingQuestion().isBlank() && t.getNotifyError().isBlank()) return;
        t.setPendingQuestion("");
        t.setNotifyError("");
        // notified_at 保留为"最近一次成功推送时间"的审计痕迹（卡片只在 pendingQuestion 非空时渲染）
        try {
            taskRepo.save(t);
        } catch (RuntimeException ex) {
            log.warn("[AdHoc] 任务 {} 清除待确认失败: {}", t.getId(), ex.getMessage());
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    // ===== 12-02-story：需求进展评论（实例写摘要 + 后端代发 meegle story 评论） =====

    /** kb 有已入库的 meego_story 时，往对话注入头追加评论契约；无目标则空串零打扰 */
    String storyCommentContract(String kbCode) {
        java.util.List<MeegleCli.StoryRef> refs = kbService.storyRefs(kbCode);
        if (refs.isEmpty()) return "";
        String ids = refs.stream().map(MeegleCli.StoryRef::workItemId).reduce((a, b) -> a + "、" + b).orElse("");
        return "\n【进展评论契约】本任务知识库绑定了需求 story（" + ids
                + "）。每当你完成一个有实质动作的动作（改代码/跑验证/排查出结论等），在回复的最末尾追加一个进展评论块，"
                + "格式为分点列表、每点一句话概括；必须写清本轮完成的动作和校验情况（背景可一句带过），例：\n"
                + MeegleCli.BLOCK_MARK + "\n- 背景：…\n- 我做了什么：…\n- 校验通过的办法：…\n"
                + "本轮只是答疑或没有实质动作时，块下写单行「无」。系统会把该块完整代发进 story 评论区并从用户可见回复中剥离；"
                + "块本身不要出现在正文其它位置，且一轮只出现一个块。\n";
    }

    /** 同一任务的评论投递互斥锁（轮次重叠时队列 read-modify-write 防丢发/重发）；按任务隔离，跨任务不互阻 */
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.locks.ReentrantLock> storyLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 代发一条进展评论到所有 story 目标：先补发历史积压（时序保持），再发本条。
     * 登录卡点 → 入 AdHocTask.pendingStoryComments 持久队列，后续任一轮成功时自动补发。
     * 返回给用户看的行（空串=什么都没发生）。
     */
    private String deliverStoryComment(AdHocTask t, String block) {
        java.util.List<MeegleCli.StoryRef> targets = kbService.storyRefs(t.getKbCode());
        if (targets.isEmpty()) return "";
        // 同一任务的轮次可能重叠（用户连发两句，上一轮还在发评论时下一轮已终局）：队列是
        // read-modify-write，不互斥会丢发/重发。ReentrantLock 而非 synchronized——虚拟线程阻塞不钉载体
        java.util.concurrent.locks.ReentrantLock lock =
                storyLocks.computeIfAbsent(t.getId(), k -> new java.util.concurrent.locks.ReentrantLock());
        lock.lock();
        try {
            AdHocTask live = taskRepo.findById(t.getId()).orElse(t);   // 队列以 DB 现值为准，不用 ask() 时的旧快照
            java.util.List<String> queue = readCommentQueue(live);
            queue.add(block);
            if (!MeegleCli.authOk()) {
                writeCommentQueue(live, queue);
                log.warn("[AdHoc] 任务 {} meegle 未登录，进展评论进入待发队列（现 {} 条）", t.getId(), queue.size());
                return MeegleCli.LOGIN_HINT;
            }
            java.util.List<String> remaining = new ArrayList<>(queue);
            int sent = 0;
            boolean loginGate = false;
            String fail = "";
            for (String content : queue) {
                boolean curLogin = false;
                boolean curOk = true;
                for (MeegleCli.StoryRef ref : targets) {
                    MeegleCli.Outcome o = MeegleCli.addComment(ref, content);
                    if ("NEED_LOGIN".equals(o.kind())) { curLogin = true; break; }
                    if (!"OK".equals(o.kind())) {
                        curOk = false;   // R7：内容级失败不入队列重试（重试无意义），记事件后丢弃
                        fail = o.brief();
                        log.warn("[AdHoc] 任务 {} story {} 评论发送失败: {}", t.getId(), ref.workItemId(), o.brief());
                    }
                }
                if (curLogin) { loginGate = true; break; }   // 本条与后续留在队列
                remaining.remove(content);
                if (curOk) sent++;
            }
            writeCommentQueue(live, remaining);
            if (loginGate) {
                log.warn("[AdHoc] 任务 {} 发送中途 meegle 登录失效，剩余 {} 条转入待发队列", t.getId(), remaining.size());
                return MeegleCli.LOGIN_HINT;
            }
            String okNote = sent > 0 ? "📌 已发进展评论到需求 story（" + targets.stream().map(MeegleCli.StoryRef::workItemId)
                    .reduce((a, b) -> a + "、" + b).orElse("") + "）" : "";
            if (fail.isEmpty()) return okNote;
            // R7「本轮提示一次」：块已被剥掉而评论没进 story，不能静默——用户必须看得见失败
            String warn = "⚠ 进展评论发送失败（内容级错误，已丢弃不重试）: " + fail;
            return okNote.isEmpty() ? warn : okNote + "\n" + warn;
        } finally {
            lock.unlock();
        }
    }

    java.util.List<String> readCommentQueue(AdHocTask t) {
        String raw = t.getPendingStoryComments();
        java.util.List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        try {
            for (JsonElement el : JsonParser.parseString(raw).getAsJsonArray()) {
                if (el.isJsonObject() && el.getAsJsonObject().has("content")) out.add(el.getAsJsonObject().get("content").getAsString());
            }
        } catch (Exception e) {
            log.warn("[AdHoc] 任务 {} 待发评论队列解析失败（按空处理）: {}", t.getId(), e.getMessage());
        }
        return out;
    }

    void writeCommentQueue(AdHocTask t, java.util.List<String> items) {
        JsonArray arr = new JsonArray();
        for (String c : items) {
            JsonObject o = new JsonObject();
            o.addProperty("at", java.time.LocalDateTime.now().toString());
            o.addProperty("content", c);
            arr.add(o);
        }
        // 写前回读（markStandblock 同款惯例）：t 可能是 ask() 开始时的快照，整实体 save 会把轮次
        // 期间流水线等其它路径写入的列回退——回读后只更新队列列，并同步手中快照
        t.setPendingStoryComments(arr.toString());
        AdHocTask live = taskRepo.findById(t.getId()).orElse(null);
        if (live == null) return;   // 任务已被删除：不复活行（markStandblock 同款取舍）
        live.setPendingStoryComments(arr.toString());
        try {
            taskRepo.save(live);
        } catch (Exception e) {
            log.warn("[AdHoc] 任务 {} 待发评论队列持久化失败: {}", t.getId(), e.getMessage());
        }
    }

    /**
     * 用户在页面对话框吩咐一句：落库 user 行 + 预占 agent PENDING 行，随后经
     * {@link ClaudeCodeService#chat} 发到<b>绑定实例主会话</b>——与飞书私聊同一 TerminalSession/
     * 同一 sessionID/同一公平队列（架构既成事实，本服务不使用 lane、不 steer、不打断）：
     * 实例空闲立即回答；真有一轮在跑则照旧排队，忙完即答。
     * <p>
     * <b>任何任务阶段都可对话</b>（设计变更 2026-11-17）：Wiki 编译要几分钟、失败还会停在 WIKI 段，
     * 这期间把对话框门禁掉正是"被卡住"。未就绪时不注入 Wiki 入口段，改注入一行阶段说明
     * （见 {@link #wikiHeaderBlock}）；Wiki 编译走的是 lane 会话，与主会话对话互不阻塞。
     * <p>
     * <b>卡点待确认</b>（11-17-adhoc-blocker-notify）：本轮终局文本命中 {@link SupplierJobService#STANDBLOCK}
     * → agent 行置 {@value #CHAT_BLOCKED}（保留问题原文）、任务行记 pendingQuestion、并推一条飞书私聊。
     * 用户回一句（就是本方法的下一次调用）即视为答复：清 pendingQuestion、卡片收起、同一主会话续跑——
     * 不新建 lane、不 steer、不打断、不新造任何注入机制。
     */
    public void ask(Long taskId, String question) {
        AdHocTask t = requireActive(taskId);
        if (question == null || question.isBlank()) throw new IllegalArgumentException("内容不能为空");
        if (t.getInstanceId() == null) throw new IllegalArgumentException("任务未绑定执行实例，无法对话");
        BotInstance inst = instanceRepo.findById(t.getInstanceId())
                .orElseThrow(() -> new IllegalArgumentException("绑定实例不存在"));
        if (!inst.isEnabled()) throw new IllegalArgumentException("绑定实例已停用，无法对话");
        Long ownerId = inst.getActiveAdHocTaskId();
        if (ownerId != null && !ownerId.equals(taskId)) {
            throw new IllegalArgumentException("该实例当前主会话属于另一个临时需求（#" + ownerId
                    + "），请先归档它，或归档本需求后通过「读取存档」恢复");
        }

        // 用户发下一句即视为对上一个卡点的答复：待确认卡收起，本轮在同一主会话自然续接上下文
        clearStandblock(t);

        String prompt = buildChatPrompt(
                wikiHeaderBlock(t.getName(), t.getStatus(), wikiSnapshot(t.getKbCode()),
                        pendingMaterials(t.getKbCode()), materialFacts(t.getKbCode()))
                        + storyCommentContract(t.getKbCode()),
                question);

        AdHocChat u = new AdHocChat();
        u.setTaskId(taskId); u.setRole("user"); u.setText(question.strip());
        chatRepo.save(u);
        AdHocChat a = new AdHocChat();
        a.setTaskId(taskId); a.setRole("agent"); a.setStatus("PENDING"); a.setText("");
        chatRepo.save(a);

        // 目录/模型与飞书私聊同源同归一（null→""）：两侧传给 chat() 的配置必须逐字相同，
        // 否则 ClaudeCodeService.getOrCreate 会判定"配置变更"而重建实例主会话（=打断飞书那边的上下文）
        String dir = firstNonBlank(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
        String model = inst.getClaudeModel() == null ? "" : inst.getClaudeModel();
        ChatProgress progress = chatProgressListener(a, inst.getId());
        try {
            starter.accept("ad-hoc-chat-" + taskId, () -> {
                try {
                    String reply = claudeCodeService.chat(inst.getId(), "ad-hoc-task-" + taskId, prompt,
                            dir, model, progress);
                    // 每轮结束（成功）回写该任务最近一次 session id；必须在保存 agent 终态之前
                    rememberTaskSession(taskId, inst.getId());
                    boolean bad = reply == null || reply.startsWith("❌");
                    String blocker = bad ? null : extractStandblockQuestion(reply);
                    a.setStatus(bad ? "FAILED" : blocker != null ? CHAT_BLOCKED : "DONE");
                    // 命中卡点时把本轮出现过的写类工具动作明写在回复下方（提示词拦不住，只能让用户看见）
                    String display = reply + (blocker != null ? writeActionBanner(progress.toolNames()) : "");
                    // 12-02-story：正常终局轮才提取【需求进展评论】块→剥块→meegle 代发（登录卡点入待发队列）
                    if (!bad && blocker == null) {
                        MeegleCli.BlockExtract x = MeegleCli.extractStoryComment(reply);
                        if (x.block() != null) {
                            display = x.cleaned();
                            String note = deliverStoryComment(t, x.block());
                            if (!note.isEmpty()) display = display + "\n\n" + note;
                        } else if (reply.contains(MeegleCli.BLOCK_MARK)) {
                            display = x.cleaned();   // 显式「无」：只剥块不发送，契约不外泄给用户
                        }
                    }
                    a.setText(bad ? (reply == null ? "（无回复）" : reply) : display);
                    saveQuietly(a);
                    if (blocker != null) markStandblock(taskId, blocker);
                } catch (Exception e) {
                    // 失败轮同样尝试回写 session id（--resume 可能已派生新 id，需记录以便归档/恢复）
                    rememberTaskSession(taskId, inst.getId());
                    a.setText("对话投递失败: " + e.getMessage());
                    a.setStatus("FAILED");
                    saveQuietly(a);
                }
            });
        } catch (RuntimeException ex) {
            // 投递线程都起不来：立刻把预占行落终态，否则前端永远转圈
            a.setText("对话投递失败: " + ex.getMessage());
            a.setStatus("FAILED");
            saveQuietly(a);
            throw ex;
        }
    }

    /**
     * 回写任务最近一次已知 session id（12-23-adhoc-archive，按 id 重载只改该列，不复用 ask 开始时旧快照）。
     * 写前检查实例归属：若该实例当前主会话已归属其它任务（同实例新任务/读取存档切换），跳过回写，
     * 避免把别人的新 session id 记到旧任务上。任何异常只 warn，不影响对话。
     */
    private void rememberTaskSession(Long taskId, Long instanceId) {
        try {
            BotInstance inst = instanceId == null ? null : instanceRepo.findById(instanceId).orElse(null);
            if (inst != null && inst.getActiveAdHocTaskId() != null
                    && !inst.getActiveAdHocTaskId().equals(taskId)) {
                log.info("[AdHoc] 任务 {} 跳过 sessionId 回写：实例 {} 当前主会话已归属任务 {}",
                        taskId, instanceId, inst.getActiveAdHocTaskId());
                return;
            }
            TerminalSession ts = claudeCodeService.getSession(instanceId);
            String sid = ts == null ? null : ts.getClaudeSessionId();
            if (sid == null || sid.isBlank()) return;
            AdHocTask row = taskRepo.findById(taskId).orElse(null);
            if (row == null) return;
            if (sid.equals(row.getSessionId())) return;
            row.setSessionId(sid);
            taskRepo.save(row);
        } catch (Exception e) {
            log.warn("[AdHoc] 任务 {} 记录 sessionId 失败（不影响对话）: {}", taskId, e.getMessage());
        }
    }

    /** 对话行落库失败不得冒泡到 reader 线程/调用方（进度与终态回写尽力而为） */
    private void saveQuietly(AdHocChat row) {
        try {
            chatRepo.save(row);
        } catch (RuntimeException e) {
            log.warn("[AdHoc] 对话行 {} 落库失败: {}", row.getId(), e.getMessage());
        }
    }

    public List<AdHocChat> chatHistory(Long taskId) {
        return chatRepo.findByTaskIdOrderByIdAsc(taskId);
    }

    /**
     * 对话实时进度回写（沿用工作台对话区写法）：轮次阶段摘要节流（≥2 秒一次 save）写进 agent PENDING 行
     * 的 text 字段，前端轮询即可见"在做什么"；轮次结束后由 {@link #ask} 用最终回复覆盖。
     * 回调发生在 TerminalSession reader 线程上，写库失败静默——绝不影响对话主链。
     */
    private ChatProgress chatProgressListener(AdHocChat a, Long instanceId) {
        return new ChatProgress(a, instanceId);
    }

    /**
     * 对话轮进度 + 工具动作留痕。回调发生在 TerminalSession reader 线程上，写库失败静默——绝不影响对话主链。
     * <p>
     * 除既有的"实时进度摘要"外，这里还按发生顺序记下本轮调用过的工具名：命中卡点时
     * {@link #writeActionBanner} 用它告诉用户"提问之前它其实已经动过哪些工具"
     * （提示词级纪律无法硬拦，见 {@link #ASK_DISCIPLINE} 的已知局限）。
     */
    private final class ChatProgress implements TurnListener {
        private final AdHocChat a;
        private final Long instanceId;
        private final long sentAt = System.currentTimeMillis();
        private final List<String> toolNames = java.util.Collections.synchronizedList(new ArrayList<>());
        private volatile long startAt = -1;      // <0 = 尚未开始执行（还在排队）
        private volatile String phase = "QUEUE";
        private volatile String toolName;
        private volatile String toolDetail;
        private volatile int queuedAhead = -1;
        private volatile long lastWrite;

        ChatProgress(AdHocChat a, Long instanceId) {
            this.a = a;
            this.instanceId = instanceId;
        }

        /** 本轮工具名快照（不可变副本，供轮次结束后判定写操作） */
        List<String> toolNames() {
            synchronized (toolNames) { return List.copyOf(toolNames); }
        }

        private void write(boolean force) {
            if (!"PENDING".equals(a.getStatus())) return;   // 已落终态（DONE/BLOCKED/FAILED），进度不再覆盖
            long now = System.currentTimeMillis();
            if (!force && now - lastWrite < 2000) return;
            lastWrite = now;
            long elapsed = startAt >= 0 ? now - startAt : now - sentAt;
            String text = SupplierJobService.chatProgressText(phase, toolName, toolDetail, elapsed, queuedAhead);
            try {
                if (!text.equals(a.getText())) { a.setText(text); chatRepo.save(a); }
            } catch (Exception ignore) { }
        }

        @Override public void onQueued() {
            TerminalSession ts = claudeCodeService.getSession(instanceId);
            // onQueued 时本条已登记 pendingQueue：快照条数 = 自己 + 前面排队的 ≈ 前面还有 N 条
            if (ts != null) queuedAhead = ts.queuedSnapshot().size();
            Thread.ofVirtual().name("ad-hoc-chat-queue-hint").start(() -> {
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                if (startAt < 0) write(true);   // 从发送到开始执行等待超过 5 秒才显示排队提示
            });
        }
        @Override public void onTurnStart() {
            startAt = System.currentTimeMillis();
            phase = "THINKING";
            write(true);
        }
        @Override public void onThinkingDelta(String delta) {
            if (startAt < 0) return;
            phase = "THINKING";
            write(false);
        }
        @Override public void onTextDelta(String delta) {
            if (startAt < 0) return;
            phase = "GENERATING";
            write(false);
        }
        @Override public void onToolStart(ToolStep step) {
            phase = "TOOL";
            toolName = step.name;
            toolDetail = step.detail;
            if (step.name != null) toolNames.add(step.name);
            write(true);   // 工具切换是关键节点，跳过节流立即刷新
        }
        @Override public void onToolEnd(ToolStep step) {
            phase = "THINKING";
            toolName = null;
            toolDetail = null;
            write(false);
        }
        @Override public void onTurnComplete(TurnResult result) { }
        @Override public void onTurnError(String message, boolean aborted) { }
    }

    // ===== 查询（控制器 JSON 数据源） =====

    public boolean isRunning(Long taskId) {
        return orchestrating.contains(taskId);
    }

    /** 列表行 JSON（轻量：不读 Wiki 版本行）。默认只返回未归档任务。 */
    public JsonArray listJson() {
        return listJson(null);
    }

    /**
     * 未归档任务列表（12-23-adhoc-archive）：可选按实例过滤（新建表单选中实例时查询该实例未归档需求）。
     */
    public JsonArray listJson(Long instanceIdFilter) {
        JsonArray arr = new JsonArray();
        for (AdHocTask t : taskRepo.findAllByOrderByIdDesc()) {
            if (t.isArchived()) continue;
            if (instanceIdFilter != null && !instanceIdFilter.equals(t.getInstanceId())) continue;
            JsonObject o = new JsonObject();
            o.addProperty("id", t.getId());
            o.addProperty("name", t.getName());
            o.addProperty("kbCode", t.getKbCode());
            if (t.getInstanceId() != null) o.addProperty("instanceId", t.getInstanceId());
            o.addProperty("status", t.getStatus());
            o.addProperty("wikiStatus", t.getWikiStatus());
            o.addProperty("error", t.getError());
            o.addProperty("running", orchestrating.contains(t.getId()));
            // 列表只给布尔（问题原文在详情里取）：左侧任务行标"⏸ 待你确认"
            o.addProperty("blocked", !t.getPendingQuestion().isBlank());
            o.addProperty("archived", false);
            o.addProperty("sessionId", t.getSessionId());
            o.addProperty("createdAt", String.valueOf(t.getCreatedAt()));
            o.addProperty("updatedAt", String.valueOf(t.getUpdatedAt()));
            arr.add(o);
        }
        return arr;
    }

    /** 存档列表 JSON（12-23-adhoc-archive）：只返回已归档任务，供「读取存档」弹窗展示与选择 */
    public JsonArray listArchivedJson() {
        JsonArray arr = new JsonArray();
        for (AdHocTask t : taskRepo.findAllByOrderByIdDesc()) {
            if (!t.isArchived()) continue;
            JsonObject o = new JsonObject();
            o.addProperty("id", t.getId());
            o.addProperty("taskId", t.getId());
            o.addProperty("name", t.getName());
            Long iid = t.getArchivedInstanceId() != null ? t.getArchivedInstanceId() : t.getInstanceId();
            if (iid != null) o.addProperty("instanceId", iid);
            String iname = t.getArchivedInstanceName();
            if ((iname == null || iname.isBlank()) && iid != null) {
                try {
                    iname = instanceRepo.findById(iid).map(BotInstance::getName).orElse("");
                } catch (RuntimeException ex) {
                    iname = "";
                }
            }
            o.addProperty("instanceName", iname == null ? "" : iname);
            o.addProperty("sessionId", t.getSessionId());
            o.addProperty("workingDir", t.getArchivedSessionDir());
            o.addProperty("status", t.getStatus());
            o.addProperty("wikiStatus", t.getWikiStatus());
            o.addProperty("archivedAt", t.getArchivedAt() == null ? "" : String.valueOf(t.getArchivedAt()));
            o.addProperty("createdAt", String.valueOf(t.getCreatedAt()));
            o.addProperty("updatedAt", String.valueOf(t.getUpdatedAt()));
            int chatCount = 0;
            try {
                List<AdHocChat> chats = chatRepo.findByTaskIdOrderByIdAsc(t.getId());
                chatCount = chats == null ? 0 : chats.size();
            } catch (RuntimeException ex) {
                log.warn("[AdHoc] 任务 {} 统计对话数失败（按 0 处理）: {}", t.getId(), ex.getMessage());
            }
            o.addProperty("chatCount", chatCount);
            arr.add(o);
        }
        return arr;
    }

    /** 详情 JSON：任务 + 两段状态 + Wiki 状态卡（轻量单行读）+ 知识库条目 + 待确认卡数据（前端 3s 轮询的数据源） */
    public JsonObject detail(Long taskId) {
        AdHocTask t = require(taskId);
        JsonObject o = new JsonObject();
        o.addProperty("id", t.getId());
        o.addProperty("name", t.getName());
        o.addProperty("kbCode", t.getKbCode());
        if (t.getInstanceId() != null) o.addProperty("instanceId", t.getInstanceId());
        instanceRepo.findById(t.getInstanceId() == null ? -1L : t.getInstanceId())
                .ifPresent(inst -> o.addProperty("instanceName", inst.getName()));
        o.addProperty("status", t.getStatus());
        o.addProperty("wikiStatus", t.getWikiStatus());
        o.addProperty("error", t.getError());
        o.addProperty("running", orchestrating.contains(taskId));
        o.addProperty("docSources", t.getDocSources());
        o.addProperty("siteCrawl", t.isSiteCrawl());
        o.addProperty("archived", t.isArchived());
        o.addProperty("sessionId", t.getSessionId());
        if (t.isArchived()) {
            o.addProperty("archivedAt", t.getArchivedAt() == null ? "" : String.valueOf(t.getArchivedAt()));
            if (t.getArchivedInstanceId() != null) o.addProperty("archivedInstanceId", t.getArchivedInstanceId());
            o.addProperty("archivedInstanceName", t.getArchivedInstanceName());
            o.addProperty("archivedSessionDir", t.getArchivedSessionDir());
        }
        // 待确认卡（决策 3/4）：问题原文是权威事实源；notifyError 非空时卡片明示"飞书通知失败：<原因>"
        o.addProperty("pendingQuestion", t.getPendingQuestion());
        o.addProperty("notifyError", t.getNotifyError());
        if (t.getNotifiedAt() != null) o.addProperty("notifiedAt", String.valueOf(t.getNotifiedAt()));
        o.addProperty("createdAt", String.valueOf(t.getCreatedAt()));
        o.addProperty("updatedAt", String.valueOf(t.getUpdatedAt()));

        JsonArray steps = new JsonArray();
        boolean manual = STATUS_DRAFT.equals(t.getStatus()) || STATUS_READY.equals(t.getStatus());
        List<SupplierKbEntry> kbEntries = kbService.list(t.getKbCode());
        WikiSnapshot wiki = wikiSnapshot(t.getKbCode());
        for (String stage : STAGES) {
            JsonObject s = new JsonObject();
            s.addProperty("key", stage);
            // 手动模式（DRAFT/READY）下步骤条按事实推导：材料聚合状态 / Wiki 版本行状态；
            // 旧流水线段（INGEST/WIKI+error，含编译推进中）沿用 status+error 推导（存量任务口径不变）
            String st;
            if (manual) st = STAGE_INGEST.equals(stage) ? ingestStepFromEntries(kbEntries) : wikiStepFrom(wiki.status());
            else st = stepStatus(t.getStatus(), t.getError(), stage);
            s.addProperty("status", st);
            steps.add(s);
        }
        o.add("steps", steps);

        JsonObject w = new JsonObject();
        w.addProperty("status", wiki.status());
        if (wiki.revision() != null) w.addProperty("revision", wiki.revision());
        w.addProperty("sourceCount", wiki.sourceCount());
        w.addProperty("pageCount", wiki.pages().size());
        w.addProperty("phase", wiki.phase());
        w.addProperty("error", wiki.error());
        o.add("wiki", w);

        // MS5 脏提示的页面数据源（只提示不动手）：有材料变更未编译进当前 Wiki 版本时，
        // Wiki 卡显示「N 项材料变更尚未编译进 Wiki —— 点『编译 LLM Wiki』生效」
        PendingMaterials pending = pendingMaterials(t.getKbCode());
        o.addProperty("pendingMaterialCount", pending.count());
        JsonArray pendingTitles = new JsonArray();
        pending.titles().forEach(pendingTitles::add);
        o.add("pendingMaterialTitles", pendingTitles);
        // KD3 修正版：删除条目不自动重编译，只把"已移除 N 项、需手动点编译才生效"透给页面横幅
        o.addProperty("pendingRemovalCount", pendingRemovalCount(t.getKbCode()));
        // MS8.4 永久账本：跳过失败项编译的版本缺几项材料（revision 匹配当前展示版本时横幅常驻）
        try {
            String m = t.getWikiMissing();
            if (!m.isBlank()) o.add("wikiMissing", JsonParser.parseString(m).getAsJsonObject());
        } catch (RuntimeException ignore) {
            // 记录损坏：不阻断详情（横幅降级为不显示缺项账）
        }
        // 材料事实计数（MS7/前端按钮态）：未执行 / 进行中 / 已解析 / 失败
        MaterialFacts facts = materialFacts(t.getKbCode());
        JsonObject f = new JsonObject();
        f.addProperty("staged", facts.staged());
        f.addProperty("parsing", facts.parsing());
        f.addProperty("done", facts.done());
        f.addProperty("failed", facts.failed());
        o.add("materialFacts", f);

        JsonArray entries = new JsonArray();
        for (SupplierKbEntry e : kbEntries) {
            JsonObject eo = new JsonObject();
            eo.addProperty("id", e.getId());
            eo.addProperty("title", e.getTitle());
            eo.addProperty("type", e.getType());
            eo.addProperty("status", e.getStatus());
            eo.addProperty("source", e.getSource());
            eo.addProperty("error", e.getError());
            eo.addProperty("mdPath", e.getMdPath() == null ? "" : e.getMdPath());
            // MS8.1：抓取失败与解析失败分开标注（URL=抓取失败，本地文件=解析失败）
            if ("FAILED".equals(e.getStatus())) eo.addProperty("failKind", failKindLabel(e));
            // 站点条目进度透出（SC2）：crawlNow/persistPages 每页边界回写 metaJson 的
            // found/loaded/failed/pending/partial——页面据此显示「共/成功/失败」三个数；
            // attempts/lastFailedAt（MS8.5 重试历史）一并透出；meta 解析失败按普通条目降级（不阻断详情）
            try {
                JsonObject m = JsonParser.parseString(
                        e.getMetaJson() == null || e.getMetaJson().isBlank() ? "{}" : e.getMetaJson()).getAsJsonObject();
                if (m.has("site") && m.get("site").getAsBoolean()) {
                    eo.addProperty("site", true);
                    for (String k : List.of("found", "loaded", "failed", "pending")) {
                        if (m.has(k) && m.get(k).isJsonPrimitive()) eo.add(k, m.get(k));
                    }
                    if (m.has("partial") && m.get("partial").isJsonPrimitive()) eo.add("partial", m.get("partial"));
                }
                for (String k : List.of("attempts", "lastFailedAt")) {
                    if (m.has(k) && m.get(k).isJsonPrimitive()) eo.add(k, m.get(k));
                }
            } catch (RuntimeException ignore) {
                // metaJson 不是合法 JSON：按普通条目展示
            }
            entries.add(eo);
        }
        o.add("kbEntries", entries);
        return o;
    }

    /** 纯函数便于单测：手动模式下「解析材料」步骤的展示状态（由条目事实聚合，不由任务 status 推导） */
    static String ingestStepFromEntries(List<SupplierKbEntry> entries) {
        if (entries == null || entries.isEmpty()) return "PENDING";
        boolean anyFailed = false, anyBusy = false, allDone = true;
        for (SupplierKbEntry e : entries) {
            switch (e.getStatus() == null ? "" : e.getStatus()) {
                case "DONE" -> { }
                case "FAILED" -> { anyFailed = true; allDone = false; }
                case "STAGED", "RAW" -> allDone = false;
                default -> { anyBusy = true; allDone = false; }
            }
        }
        if (anyBusy) return "RUNNING";
        if (anyFailed) return "FAILED";
        return allDone ? "DONE" : "PENDING";
    }

    /** 纯函数便于单测：手动模式下「编译 Wiki」步骤的展示状态（由最新版本行状态推导） */
    static String wikiStepFrom(String wikiStatus) {
        return switch (wikiStatus == null ? "EMPTY" : wikiStatus) {
            case "READY" -> "DONE";
            case "BUILDING" -> "RUNNING";
            case "FAILED" -> "FAILED";
            default -> "PENDING";
        };
    }

    // ===== 小工具 =====

    private static String title(SupplierKbEntry e) {
        return e.getTitle() == null || e.getTitle().isBlank() ? "(未命名条目#" + e.getId() + ")" : e.getTitle();
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v;
        return "";
    }
}
