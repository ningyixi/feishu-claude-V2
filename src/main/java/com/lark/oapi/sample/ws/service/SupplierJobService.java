package com.lark.oapi.sample.ws.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.SupplierJob;
import com.lark.oapi.sample.ws.model.entity.SupplierJobNode;
import com.lark.oapi.sample.ws.model.entity.WorkflowTemplate;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.SupplierJobNodeRepository;
import com.lark.oapi.sample.ws.repository.SupplierJobRepository;
import com.lark.oapi.sample.ws.repository.WorkflowTemplateRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 供应商接入工作台服务 — "游戏向导"的后端。
 * <p>
 * 一个工作(SupplierJob) = 一局游戏存档：创建时选定模式（工作流模板）并把模板节点
 * <b>快照</b>成 SupplierJobNode（此后改模板不影响已有存档）。玩家沿节点推进：
 * <ul>
 *   <li>manual/reminder 节点：玩家线下做事，回来点"完成"（蓝→绿）</li>
 *   <li>agent/agent_check 节点：渲染 prompt（占位符注入存档信息+上游工件）→
 *       发到<b>绑定实例的飞书常驻会话</b>执行（复用 ClaudeCodeService 终端池，上下文连续、可中途换实例）→
 *       产物存 artifact 供浏览器展示/编辑/纠正重跑 → 玩家确认后点"完成"</li>
 * </ul>
 * currentNodeId 始终指向第一个未完成节点，前端据此做"游戏提醒"。
 * <p>
 * 会话路由（11-05）：工作台的一切对话入口——节点执行、卡点答复、对话区、DevChat、
 * 生成提示词——与飞书对话共用绑定实例的<b>同一个主会话</b>（{@link ClaudeCodeService#chat}）：
 * 同 sessionID、同串行队列、同上下文；长任务占用主会话期间，飞书/工作台消息排队属预期行为，
 * 且主会话绝不因单个任务销毁。Wiki 编译、数字员工等<b>工作目录或身份不同</b>的场景
 * 仍走独立 lane（{@link ClaudeCodeService#chatInLane}），不并入主会话。
 */
@Service
public class SupplierJobService {

    private static final Logger log = LoggerFactory.getLogger(SupplierJobService.class);

    private final SupplierJobRepository jobRepo;
    private final SupplierJobNodeRepository nodeRepo;
    private final WorkflowTemplateRepository templateRepo;
    private final BotInstanceRepository instanceRepo;
    private final ClaudeCodeService claudeCodeService;
    private final SupplierKbService kbService;
    private final SupplierReferenceContext referenceContext;
    private final SupplierKnowledgeService knowledgeService;
    private final com.lark.oapi.sample.ws.repository.SupplierJobChatRepository chatRepo;
    private final com.lark.oapi.sample.ws.repository.SupplierNodeChatRepository nodeChatRepo;

    /** Wiki 自动重编译入口（ObjectProvider 延迟解析，不进构造器签名——多处测试直接 new） */
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<SupplierWikiService> wikiProvider;

    /** 删除工作级联取消流程（T7①，11-17-free-node-execution）：延迟解析避免与 SupplierWorkflowService 构造器循环依赖 */
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<SupplierWorkflowService> workflowProvider;

    public SupplierJobService(SupplierJobRepository jobRepo,
                              SupplierJobNodeRepository nodeRepo,
                              WorkflowTemplateRepository templateRepo,
                              BotInstanceRepository instanceRepo,
                              ClaudeCodeService claudeService,
                              SupplierKbService kbService,
                              com.lark.oapi.sample.ws.repository.SupplierJobChatRepository chatRepo,
                              com.lark.oapi.sample.ws.repository.SupplierNodeChatRepository nodeChatRepo) {
        this(jobRepo, nodeRepo, templateRepo, instanceRepo, claudeService, kbService, chatRepo, nodeChatRepo, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SupplierJobService(SupplierJobRepository jobRepo,
                              SupplierJobNodeRepository nodeRepo,
                              WorkflowTemplateRepository templateRepo,
                              BotInstanceRepository instanceRepo,
                              ClaudeCodeService claudeService,
                              SupplierKbService kbService,
                              com.lark.oapi.sample.ws.repository.SupplierJobChatRepository chatRepo,
                              com.lark.oapi.sample.ws.repository.SupplierNodeChatRepository nodeChatRepo, SupplierKnowledgeService knowledgeService) {
        this.jobRepo = jobRepo;
        this.nodeRepo = nodeRepo;
        this.templateRepo = templateRepo;
        this.instanceRepo = instanceRepo;
        this.claudeCodeService = claudeService;
        this.kbService = kbService;
        this.referenceContext = new SupplierReferenceContext(kbService);
        this.knowledgeService = knowledgeService;
        this.chatRepo = chatRepo;
        this.nodeChatRepo = nodeChatRepo;
    }

    // ===== 内置模板种子 =====

    @PostConstruct
    public void seedTemplates() {
        if (!templateRepo.existsByBuiltinTrueAndMode("API")) {
            WorkflowTemplate t = new WorkflowTemplate();
            t.setName("新接 API 供应商（内置路径）");
            t.setMode("API");
            t.setBuiltin(true);
            t.setDescription("从接口文档分析到上线的标准路径，可在工作流编辑器中修改或复制后自定义");
            t.setNodesJson(apiTemplateNodes());
            templateRepo.save(t);
            log.info("[SupplierJob] 已种入内置 API 模式工作流模板");
        }
        if (!templateRepo.existsByBuiltinTrueAndMode("CM")) {
            WorkflowTemplate t = new WorkflowTemplate();
            t.setName("新接 CM 供应商（占位）");
            t.setMode("CM");
            t.setBuiltin(true);
            t.setDescription("CM 模式流程尚未设计，请在工作流编辑器中补充节点");
            t.setNodesJson("[{\"id\":\"n1\",\"title\":\"CM 接入流程待设计\",\"type\":\"reminder\","
                    + "\"description\":\"CM 模式的默认工作流还没开发，先到工作流编辑器里为这个模板设计节点，再开始游戏。\",\"prompt\":\"\"}]");
            templateRepo.save(t);
            log.info("[SupplierJob] 已种入 CM 模式占位模板");
        }
    }

    // ===== 话术归位（2026-11-07 独立需求：提示词/UI 文案"玩家"→"用户"，幂等） =====

    /**
     * 纯函数：文案中"玩家"统一替换为"用户"。不含"玩家"时原样返回（幂等，可重复跑）；
     * 仅做字面替换，不触碰 JSON 结构/转义，替换后 JSON 仍合法。
     */
    static String normalizePlayerWording(String text) {
        return text == null || !text.contains("玩家") ? text : text.replace("玩家", "用户");
    }

    /**
     * 存量数据一次性归位（幂等）：内置/自定义模板 nodesJson 与存档节点快照 prompt/description 三列
     * 里旧种子写入的"玩家"字样替换为"用户"。seedTemplates 仅在模板行不存在时种入，归位结果不会被旧 seed 覆盖。
     * <b>严禁扩大</b>：知识库 md 正文、.deliveries 历史交付快照、toolEvidence/artifact/对话历史行一律不动
     * （历史记录不做全局替换是项目迁移铁律，见 docs/Windows无Docker迁移交接.md）。
     */
    @PostConstruct
    public void normalizePlayerWordingInDb() {
        try {
            int templates = 0;
            for (WorkflowTemplate t : templateRepo.findAll()) {
                String fixed = normalizePlayerWording(t.getNodesJson());
                if (!java.util.Objects.equals(fixed, t.getNodesJson())) {
                    t.setNodesJson(fixed);
                    templateRepo.save(t);
                    templates++;
                }
            }
            int nodes = 0;
            for (SupplierJobNode n : nodeRepo.findAll()) {
                String prompt = normalizePlayerWording(n.getPrompt());
                String desc = normalizePlayerWording(n.getDescription());
                if (!java.util.Objects.equals(prompt, n.getPrompt()) || !java.util.Objects.equals(desc, n.getDescription())) {
                    n.setPrompt(prompt);
                    n.setDescription(desc);
                    nodeRepo.save(n);
                    nodes++;
                }
            }
            log.info("[SupplierJob] 提示词话术归位: WorkflowTemplate 更新 {} 行, SupplierJobNode 更新 {} 行", templates, nodes);
        } catch (Exception e) {
            log.warn("[SupplierJob] 话术归位失败（不影响启动）: {}", e.getMessage());
        }
    }

    /** 旧数据回填（10-29-codegen-prep）：标题含"写代码"的节点补上门禁标记（模板+存档快照） */
    @PostConstruct
    public void backfillCodegenPrep() {
        try {
            for (WorkflowTemplate t : templateRepo.findAll()) {
                JsonArray arr = parseNodes(t.getNodesJson());
                boolean changed = false;
                for (JsonElement el : arr) {
                    if (el.isJsonObject() && isCodegenTitle(str(el.getAsJsonObject(), "title", ""))
                            && !el.getAsJsonObject().has("codegenPrep")) {
                        el.getAsJsonObject().addProperty("codegenPrep", true);
                        changed = true;
                    }
                }
                if (changed) { t.setNodesJson(arr.toString()); templateRepo.save(t); }
            }
            for (SupplierJobNode n : nodeRepo.findAll()) {
                if (!n.isCodegenPrep() && isCodegenTitle(n.getTitle())) {
                    n.setCodegenPrep(true);
                    nodeRepo.save(n);
                }
            }
        } catch (Exception e) {
            log.warn("[SupplierJob] codegenPrep 回填失败（不影响启动）: {}", e.getMessage());
        }
    }

    /** 兼容"让实例写代码/让实例写供应商代码"等标题写法 */
    static boolean isCodegenTitle(String title) {
        return title != null && title.contains("代码") && title.contains("写");
    }

    /** 启动清扫：进程被杀遗留的 RUNNING 节点回到待执行并提示重跑（对齐 hook 孤儿清理，11-04-postman-cli-spec 附带修复） */
    @PostConstruct
    public void sweepOrphanRunningNodes() {
        try {
            for (SupplierJobNode n : nodeRepo.findAll()) {
                if ("RUNNING".equals(n.getStatus())) {
                    n.setStatus("PENDING");
                    n.setNote("服务重启中断了本节点执行（外部操作结果未知，请核对后重新执行）");
                    n.setPendingQuestion(""); n.setProgress(""); n.setThinking("");
                    nodeRepo.save(n);
                    log.warn("[SupplierJob] 孤儿 RUNNING 节点已复位: job={}, node={}", n.getJobId(), n.getNodeId());
                }
            }
        } catch (Exception e) { log.warn("[SupplierJob] 孤儿节点清扫失败: {}", e.getMessage()); }
    }

    // ===== 僵尸占用解除（11-17-unblock-instance-chat S3/S4） =====

    /**
     * S3 解除占用：僵尸 RUNNING 的人工第二出口（R2 死锁三角的 ②runNode 拒重跑 ③无打断入口）——
     * 节点 RUNNING→PENDING，note 追加留痕（含操作时间），随即可重新执行（AC3）；会话有活跃轮次则
     * <b>落库后</b>中止（<b>用户显式点按</b>触发的唯一打断通道；S5 禁止的是"自动"打断）。
     * <p>
     * quick 任务的 phase 记账不由本方法触碰：QuickProbeService.runAgentStage 的轮询探针看到节点
     * 离开 RUNNING 且 note 非空时，会把 quick_error 置为本段失败原因（可从该段重试），记账自洽——
     * 自洽的前提是 {@link #applyNodeReply} 的陈旧回写守卫保住本方法写入的 note，两者不可拆开。
     *
     * @return true=顺带中止了实例的活跃轮次
     */
    public boolean releaseNode(Long jobId, String nodeId) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        SupplierJobNode n = nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                .orElseThrow(() -> new IllegalArgumentException("节点不存在: " + nodeId));
        if (!"RUNNING".equals(n.getStatus())) throw new IllegalArgumentException("节点不在执行中，无需解除占用");
        TerminalSession session = job.getInstanceId() == null ? null : claudeCodeService.getSession(job.getInstanceId());
        boolean aborted = session != null && session.isTurnActive();
        n.setStatus("PENDING");
        n.setPendingQuestion("");
        n.setProgress(""); n.setThinking("");
        n.setNote(appendNote(n.getNote(), LocalDateTime.now() + " 手动解除占用（RUNNING→PENDING"
                + (aborted ? "，已中止实例活跃轮次" : "") + "）"));
        nodeRepo.save(n);
        // 顺序硬约束：先落库再中止。中止会立刻唤醒原派发线程的陈旧回写（applyNodeReply "已停止"），
        // 回写侧以"DB 行仍为 RUNNING"为所有权守卫——先落 PENDING 才能保证守卫必然拦截，
        // 否则两边并发写库顺序不定，留痕会被抹掉、artifact 会被写成"已停止"垃圾。
        if (aborted) session.abortCurrentTurn();
        log.warn("[SupplierJob] 节点解除占用: job={}, node={}, 中止活跃轮次={}", jobId, nodeId, aborted);
        return aborted;
    }

    /** note 追加留痕纯函数：旧内容非空则换行追加，不覆盖历史 */
    static String appendNote(String oldNote, String line) {
        return oldNote == null || oldNote.isBlank() ? line : oldNote.stripTrailing() + "\n" + line;
    }

    /** S4 僵尸巡检阈值（分钟）：RUNNING+无待答+会话空闲持续达到该时长即自动降级；-Dsupplier.zombieNodeMinutes 可覆盖 */
    @org.springframework.beans.factory.annotation.Value("${supplier.zombieNodeMinutes:10}")
    private long zombieNodeMinutes = 10;

    /**
     * S4 僵尸降级判定纯函数（可单测，不测时钟）：四个条件同时成立才降级——
     * RUNNING、无待答问题（pq 空白）、实例会话无活跃轮次、空闲时长 ≥ 阈值。
     * <b>会话活跃时绝不降级</b>（AC4），阈值边界取"≥"。
     */
    static boolean shouldReleaseZombie(String status, String pendingQuestion, boolean turnActive,
                                       long idleMinutes, long thresholdMinutes) {
        if (!"RUNNING".equals(status)) return false;
        if (pendingQuestion != null && !pendingQuestion.isBlank()) return false;
        if (turnActive) return false;
        return idleMinutes >= thresholdMinutes;
    }

    /**
     * S4 僵尸巡检（定时，默认 2 分钟一轮）：answerNode 答复卡点后 pq 被清空但该轮未回写 →
     * 节点永久停 RUNNING（R2 僵尸），答复入口消失且 runNode 拒绝重跑。本巡检把满足
     * {@link #shouldReleaseZombie} 的节点自动打回 PENDING 并 note 留痕「已自动解除僵尸占用」。
     * <p>
     * 空闲锚点 = 节点心跳列 updated_at（progress/thinking 每次变化都刷新），缺失退回 started_at，
     * 都缺失则跳过（无法判定持续时长，宁可不降级）。quick 任务 phase 记账同 releaseNode 说明。
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${supplier.zombieNodeSweepMs:120000}")
    public void sweepZombieRunningNodes() {
        try {
            for (SupplierJobNode n : nodeRepo.findByStatus("RUNNING")) {
                if (!n.getPendingQuestion().isBlank()) continue;   // 卡点待答不是僵尸（等用户答复）
                Long instanceId = jobRepo.findById(n.getJobId()).map(SupplierJob::getInstanceId).orElse(null);
                TerminalSession session = instanceId == null ? null : claudeCodeService.getSession(instanceId);
                boolean turnActive = session != null && session.isTurnActive();
                LocalDateTime anchor = n.getUpdatedAt() != null ? n.getUpdatedAt() : n.getStartedAt();
                if (anchor == null) continue;
                long idleMinutes = java.time.Duration.between(anchor, LocalDateTime.now()).toMinutes();
                if (!shouldReleaseZombie(n.getStatus(), n.getPendingQuestion(), turnActive, idleMinutes, zombieNodeMinutes)) continue;
                n.setStatus("PENDING");
                n.setPendingQuestion(""); n.setProgress(""); n.setThinking("");
                n.setNote(appendNote(n.getNote(), LocalDateTime.now() + " 已自动解除僵尸占用（RUNNING 无待答问题且实例会话空闲超 "
                        + idleMinutes + " 分钟）"));
                nodeRepo.save(n);
                log.warn("[SupplierJob] 僵尸 RUNNING 节点已自动解除: job={}, node={}, 空闲{}分钟", n.getJobId(), n.getNodeId(), idleMinutes);
            }
        } catch (Exception e) {
            log.warn("[SupplierJob] 僵尸节点巡检失败（下轮再试）: {}", e.getMessage());
        }
    }

    // ===== 三期迁移（11-03-supplier-flow-polish-p3，幂等） =====

    static final String N45_TITLE = "开发期沟通 → 提示词重写";
    static final String N45_DESC = "开发中与供应商沟通得到的特殊业务处理、要调整的点——把原始话贴进来，系统结合知识库/历史对话/skill 重写成可直接发给实例的提示词，可无限轮。";
    static final String N9_TITLE = "Review 供应商代码";
    static final String N9_DESC = "填入公司的 review skill（目录路径或名称）作为补充指示执行：实例将用该 skill 对本供应商代码做一轮 review，指出问题与改进项（产物可编辑纠正）。";
    static final String N9_PROMPT = "【供应商接入 · 代码 Review】\n供应商: {supplierName}，类库路径: {libraryPath}\n\n"
            + "请使用用户在补充指示中提供的 review skill（若未提供，先以【卡点】询问用哪个 skill），"
            + "按该 skill 的检查项逐条 review 本供应商对接代码，输出问题清单：\n"
            + "| 严重度 | 文件:行 | 问题 | 依据(skill 条目) | 建议改法 |\n"
            + "只报真问题不凑数；无问题的检查项汇总说明\"已检查通过\"。\n{extra}";
    static final String N8_APPEND = " 另需在 SS.AliyunLoggerConfig 补充该供应商的日志配置。";

    /** 内置 API 模板与存量 ACTIVE 存档回填 n45/n9 与 n8 文案（判存幂等，重复启动安全） */
    @PostConstruct
    public void migrateFlowNodes() {
        try {
            for (WorkflowTemplate t : templateRepo.findAll()) {
                if (!t.isBuiltin() || !"API".equals(t.getMode())) continue;
                JsonArray arr = parseNodes(t.getNodesJson());
                JsonArray migrated = migrateTemplateNodes(arr);
                if (migrated != arr) { t.setNodesJson(migrated.toString()); templateRepo.save(t); }
            }
            for (SupplierJob job : jobRepo.findAll()) {
                if (!"ACTIVE".equals(job.getStatus())) continue;
                if (job.isQuick()) continue;   // 快速建档任务只有 n1/n2 两个节点，不参与工作台节点迁移（11-13）
                migrateJobNodes(job);
            }
        } catch (Exception e) {
            log.warn("[SupplierJob] 三期节点迁移失败（不影响启动）: {}", e.getMessage());
        }
    }

    private static JsonArray migrateTemplateNodes(JsonArray original) {
        java.util.List<JsonElement> items = new java.util.ArrayList<>();
        for (JsonElement el : original) items.add(el);
        java.util.Set<String> ids = new java.util.HashSet<>();
        int n4Index = -1;
        for (int i = 0; i < items.size(); i++) {
            JsonElement el = items.get(i);
            if (!el.isJsonObject()) continue;
            String id = str(el.getAsJsonObject(), "id", "");
            ids.add(id);
            if ("n4".equals(id)) n4Index = i;
        }
        boolean changed = false;
        if (!ids.contains("n45") && n4Index >= 0) {
            JsonObject n45 = new JsonObject();
            n45.addProperty("id", "n45");
            n45.addProperty("type", "agent");
            n45.addProperty("title", N45_TITLE);
            n45.addProperty("description", N45_DESC);
            n45.addProperty("prompt", "");
            n45.addProperty("devChat", true);
            items.add(n4Index + 1, n45);
            changed = true;
        }
        boolean hasN9 = false;
        for (JsonElement el : items) {
            if (el.isJsonObject() && "n9".equals(str(el.getAsJsonObject(), "id", ""))) hasN9 = true;
        }
        if (!hasN9) {
            JsonObject n9 = new JsonObject();
            n9.addProperty("id", "n9");
            n9.addProperty("type", "agent");
            n9.addProperty("title", N9_TITLE);
            n9.addProperty("description", N9_DESC);
            n9.addProperty("prompt", N9_PROMPT);
            items.add(n9);
            changed = true;
        }
        for (JsonElement el : items) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            if (!"n8".equals(str(o, "id", ""))) continue;
            String d = str(o, "description", "");
            if (!d.contains("AliyunLoggerConfig")) { o.addProperty("description", d + N8_APPEND); changed = true; }
        }
        if (!changed) return original;
        JsonArray rebuilt = new JsonArray();
        for (JsonElement el : items) rebuilt.add(el);
        return rebuilt;
    }

    private void migrateJobNodes(SupplierJob job) {
        List<SupplierJobNode> nodes = nodeRepo.findByJobIdOrderBySeqAsc(job.getId());
        if (nodes.isEmpty()) return;
        java.util.Set<String> ids = new java.util.HashSet<>();
        nodes.forEach(n -> ids.add(n.getNodeId()));
        if (!ids.contains("n45")) {
            SupplierJobNode n4 = nodes.stream().filter(n -> "n4".equals(n.getNodeId())).findFirst().orElse(null);
            int target = n4 != null ? n4.getSeq() + 1 : nodes.size();
            for (SupplierJobNode n : nodes) if (n.getSeq() >= target) { n.setSeq(n.getSeq() + 1); nodeRepo.save(n); }
            SupplierJobNode n45 = new SupplierJobNode();
            n45.setJobId(job.getId()); n45.setNodeId("n45"); n45.setSeq(target);
            n45.setType("agent"); n45.setTitle(N45_TITLE); n45.setDescription(N45_DESC);
            n45.setPrompt(""); n45.setDevChat(true); n45.setStatus("PENDING"); n45.setContextStage("auto");
            nodeRepo.save(n45);
            log.info("[SupplierJob] 存档 {} 回填 n45 开发期对话节点", job.getId());
        }
        if (!ids.contains("n9")) {
            int maxSeq = nodes.stream().mapToInt(SupplierJobNode::getSeq).max().orElse(-1) + 1;
            SupplierJobNode n9 = new SupplierJobNode();
            n9.setJobId(job.getId()); n9.setNodeId("n9"); n9.setSeq(maxSeq + 10);   // 放最后（n8 之后）
            n9.setType("agent"); n9.setTitle(N9_TITLE); n9.setDescription(N9_DESC);
            n9.setPrompt(N9_PROMPT); n9.setStatus("PENDING"); n9.setContextStage("auto");
            nodeRepo.save(n9);
            log.info("[SupplierJob] 存档 {} 回填 n9 review 节点", job.getId());
        }
        nodes.stream().filter(n -> "n8".equals(n.getNodeId())).findFirst().ifPresent(n8 -> {
            String d = n8.getDescription() == null ? "" : n8.getDescription();
            if (!d.contains("AliyunLoggerConfig")) {
                n8.setDescription(d + N8_APPEND);
                nodeRepo.save(n8);
            }
        });
    }

    private String apiTemplateNodes() {
        JsonArray nodes = new JsonArray();
        nodes.add(node("n1", "agent", "拉取接口文档 → 接口映射报告",
                "让绑定实例阅读你录入的全部接口文档（链接会抓取、本地路径会读取），产出「业务动作 → 供应商接口」映射报告："
                        + "定时同步城市/国家/酒店/报价、查价、验价、下单、查单、取消各调哪个接口、关键参数是什么。"
                        + "报告出来后可以人工编辑纠正，或填纠正意见让实例重跑。",
                "【供应商接入 · 接口文档分析】\n"
                        + "供应商: {supplierName}（ID: {supplierId}），类库路径: {libraryPath}\n"
                        + "接口文档清单:\n{docs}\n\n"
                        + "请逐个阅读文档（url 用 WebFetch 抓取，本地路径直接 Read；文档不全时如实标注\"文档缺失\"），产出接口映射报告（markdown 表格）：\n"
                        + "| 业务动作 | 接口(方法+路径) | 关键请求参数 | 关键响应字段 | 备注(鉴权/分页/限频) |\n"
                        + "业务动作至少覆盖：同步城市、同步国家、同步酒店(静态信息)、同步房型、同步报价(价格/库存)、查价(RatePlan)、验价(PreBook/CheckRate)、下单(CreateBooking)、查单(GetBooking)、取消(CancelBooking)。\n"
                        + "文档里没有的动作明确标注\"未找到\"。最后给出：鉴权方式、环境(测试/生产)地址、文档可疑或滞后之处。\n"
                        + "{extra}"));
        nodes.add(node("n2", "agent", "接口实测 → 响应示例存档",
                "文档常有滞后，以真实响应为准。让实例基于上一步的映射报告生成查询条件，真实调用供应商各接口，"
                        + "把请求/响应示例存档（显示在下方工件区），作为写代码的依据。",
                "【供应商接入 · 接口实测】\n"
                        + "供应商: {supplierName}（ID: {supplierId}）\n"
                        + "上一步的接口映射报告:\n{artifact:n1}\n\n"
                        + "请对映射报告中的每个接口：\n"
                        + "1. 生成合理的查询条件（小数据量、真实可执行；需要凭证时先从文档/配置中找，找不到就列出\"需要用户提供\"清单并跳过该接口）\n"
                        + "2. 用本机 Postman CLI 真实调用（`postman collection run`；工具清单里有 Postman MCP 时可替代；两者均不可用输出【卡点】），记录：请求(方法+URL+关键头+body) 与 响应(状态码+body 截断到 2000 字)\n"
                        + "3. 对比响应与文档描述的差异，重点标注文档滞后之处（字段名/类型/枚举值不一致等）\n"
                        + "输出 markdown 实测报告，按接口分节。无法调用的接口明确标注原因。\n"
                        + "{extra}"));
        nodes.add(node("n3", "manual", "确认基础信息与前置申请",
                "核对存档信息：供应商 ID/枚举值是否已申请（NuGet 包 Suppliers 枚举）、测试账号/凭证是否到位、类库路径是否正确。"
                        + "缺什么先去申请，齐了再点完成。", ""));
        nodes.add(node("n4", "manual", "让实例写供应商代码",
                "先在「写代码准备」或直接在本待办粘贴三方会议文档飞书链接/上传会议材料，并配置 key/value；"
                        + "再点「生成提示词」复制发给绑定实例（自动聚合知识库/实测档案/skill/spec/会议文档/配置）。代码写完并自查后点完成。", ""));
        nodes.get(3).getAsJsonObject().addProperty("codegenPrep", true);   // n4 写代码前置门禁
        JsonObject n45 = node("n45", "agent", "开发期沟通 → 提示词重写",
                "开发中与供应商沟通得到的特殊业务处理、要调整的点——把原始话贴进来，系统结合知识库/历史对话/skill 重写成可直接发给实例的提示词，可无限轮。",
                "");
        n45.addProperty("devChat", true);
        nodes.add(n45);
        nodes.add(node("n5", "agent_check", "代码依赖扫描 → 配置提醒清单",
                "让实例扫描生成的供应商代码，找出所有需要外部配置的依赖（redis、配置中心开关、账号参数、NuGet 枚举、防火墙/白名单等），"
                        + "产出「上线前必须配置的清单」。",
                "【供应商接入 · 代码依赖检查】\n"
                        + "供应商: {supplierName}，类库路径: {libraryPath}\n\n"
                        + "请扫描该类库目录下的代码（含引用的公共组件调用），列出所有需要代码之外配置的依赖项，输出 markdown 清单：\n"
                        + "| 依赖项 | 代码证据(文件:行为) | 需要配置的位置 | 建议配置内容 |\n"
                        + "重点检查：redis 使用（缓存 key/开关）、配置中心参数（ParamManager/Account 读取的每个配置项）、Suppliers 枚举与 BusinessMiddleman case、"
                        + "HTTP 代理/防火墙白名单、定时任务注册、日志/告警接入。\n"
                        + "{extra}"));
        nodes.add(node("n6", "reminder", "配置中心 / 环境配置",
                "按上一步的清单逐项去配置中心、NuGet、网络白名单等完成配置。全部配完再点完成。", ""));
        nodes.add(node("n7", "manual", "联调验证",
                "用测试账号跑通完整链路：静态同步 → 报价 → 查价 → 验价 → 下单 → 查单 → 取消。"
                        + "验证数据落库与映射正确性。通过后点完成。", ""));
        nodes.add(node("n8", "reminder", "上线准备与归档",
                "预发/生产环境配置核对、监控告警确认、把本次接入踩坑经验反馈给 Skill Hook 沉淀（如果有对应 hook 会自动处理）。"
                        + "另需在 SS.AliyunLoggerConfig 补充该供应商的日志配置。全部就绪后点完成，本局游戏通关 🎉", ""));
        nodes.add(node("n9", "agent", "Review 供应商代码",
                "填入公司的 review skill（目录路径或名称）作为补充指示执行：实例将用该 skill 对本供应商代码做一轮 review，指出问题与改进项（产物可编辑纠正）。",
                "【供应商接入 · 代码 Review】\n"
                        + "供应商: {supplierName}，类库路径: {libraryPath}\n\n"
                        + "请使用用户在补充指示中提供的 review skill（若未提供，先以【卡点】询问用哪个 skill），"
                        + "按该 skill 的检查项逐条 review 本供应商对接代码，输出问题清单：\n"
                        + "| 严重度 | 文件:行 | 问题 | 依据(skill 条目) | 建议改法 |\n"
                        + "只报真问题不凑数；无问题的检查项汇总说明\"已检查通过\"。\n"
                        + "{extra}"));
        return nodes.toString();
    }

    private JsonObject node(String id, String type, String title, String desc, String prompt) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("type", type);
        o.addProperty("title", title);
        o.addProperty("description", desc);
        o.addProperty("prompt", prompt);
        return o;
    }

    // ===== 工作（存档）CRUD =====

    @Transactional
    public SupplierJob createJob(SupplierJob draft) {
        WorkflowTemplate tpl = templateRepo.findById(draft.getTemplateId())
                .orElseThrow(() -> new IllegalArgumentException("工作流模板不存在: " + draft.getTemplateId()));

        SupplierJob job = new SupplierJob();
        job.setName(draft.getName() != null && !draft.getName().isBlank()
                ? draft.getName() : "接入 " + draft.getSupplierName());
        job.setMode(tpl.getMode());
        if (!List.of("TEXT", "WIKI").contains(draft.getKnowledgeMode())) throw new IllegalArgumentException("知识表示必须是 TEXT 或 WIKI");
        job.setKnowledgeMode(draft.getKnowledgeMode());
        job.setTemplateId(tpl.getId());
        job.setSupplierCode(nullSafe(draft.getSupplierCode()));
        job.setSupplierName(nullSafe(draft.getSupplierName()));
        job.setLibraryPath(nullSafe(draft.getLibraryPath()));
        job.setDocsJson(draft.getDocsJson() != null ? draft.getDocsJson() : "[]");
        job.setSkillsJson(draft.getSkillsJson() != null ? draft.getSkillsJson() : "[]");
        job.setInstanceId(draft.getInstanceId());
        job.setStatus("ACTIVE");
        // 创建者标签（数字员工或 admin）——由控制器校验权限后填入 draft
        job.setCreatedByEmployeeId(draft.getCreatedByEmployeeId());
        job.setCreatedByEmployeeName(draft.getCreatedByEmployeeName());
        jobRepo.save(job);

        // 模板节点 → 存档节点快照
        JsonArray nodes = parseNodes(tpl.getNodesJson());
        int seq = 0;
        String firstNodeId = null;
        for (JsonElement el : nodes) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            SupplierJobNode n = new SupplierJobNode();
            n.setJobId(job.getId());
            n.setNodeId(str(o, "id", "n" + (seq + 1)));
            n.setSeq(seq);
            String stage = str(o, "contextStage", "auto");
            if (!List.of("auto", "all", "analysis", "probe", "codegen").contains(stage)) throw new IllegalArgumentException("节点上下文阶段无效");
            n.setContextStage(stage);
            n.setTitle(str(o, "title", "(未命名节点)"));
            n.setType(str(o, "type", "manual"));
            n.setDescription(str(o, "description", ""));
            n.setPrompt(str(o, "prompt", ""));
            n.setCodegenPrep(o.has("codegenPrep") && o.get("codegenPrep").getAsBoolean());
            n.setDevChat(o.has("devChat") && o.get("devChat").getAsBoolean());
            n.setStatus("PENDING");
            nodeRepo.save(n);
            if (firstNodeId == null) firstNodeId = n.getNodeId();
            seq++;
        }
        job.setCurrentNodeId(firstNodeId);
        jobRepo.save(job);
        kbService.syncFromJob(job);   // 旧 docs 引用并入知识库（R1，幂等）
        log.info("[SupplierJob] 存档已创建: id={}, name={}, mode={}, 节点{}个, 实例={}",
                job.getId(), job.getName(), job.getMode(), seq, job.getInstanceId());
        return job;
    }

    @Transactional
    public SupplierJob updateJob(Long id, SupplierJob patch) {
        SupplierJob job = jobRepo.findById(id).orElseThrow(() -> new IllegalArgumentException("工作不存在: " + id));
        if (patch.getName() != null) job.setName(patch.getName());
        if (patch.getSupplierCode() != null) job.setSupplierCode(patch.getSupplierCode());
        if (patch.getSupplierName() != null) job.setSupplierName(patch.getSupplierName());
        if (patch.getLibraryPath() != null) job.setLibraryPath(patch.getLibraryPath());
        if (patch.getDocsJson() != null) job.setDocsJson(patch.getDocsJson());
        if (patch.getSkillsJson() != null) job.setSkillsJson(patch.getSkillsJson());
        if (patch.getInstanceId() != null && !patch.getInstanceId().equals(job.getInstanceId())) {
            log.info("[SupplierJob] 存档 {} 切换执行实例: {} -> {}", id, job.getInstanceId(), patch.getInstanceId());
            job.setInstanceId(patch.getInstanceId());
        }
        SupplierJob saved = jobRepo.save(job);
        if (patch.getDocsJson() != null) kbService.syncFromJob(saved);   // 文档变更同步知识库（幂等）
        return saved;
    }

    @Transactional
    public void deleteJob(Long id) {
        // T7①（11-17-free-node-execution）：先级联取消流程（删流程实例 + run 置 CANCELLED），杜绝 job 删除后
        // 留下 ACTIVE 孤儿 run 让工作器每 2 秒刷"流程节点快照不匹配"。取消失败不阻断删除——
        // 漏网孤儿由 T7② 的"不可恢复 → run 置 FAILED 终态即停"兜底，不会再无限刷日志。
        try {
            SupplierWorkflowService wf = workflowProvider == null ? null : workflowProvider.getIfAvailable();
            if (wf != null) wf.cancelForJobDeletion(id);
        } catch (Exception ex) {
            log.warn("[SupplierJob] 删除工作时级联取消流程失败（继续删除）: job={}, {}", id, ex.getMessage());
        }
        nodeRepo.deleteByJobId(id);
        try { nodeChatRepo.deleteByJobId(id); } catch (Exception ignore) { }
        jobRepo.deleteById(id);
    }

    /** 工作台工作列表：过滤快速建档任务（quick=true 走 /api/quick-probes 工具入口，避免与正式工作混淆） */
    public List<SupplierJob> listJobs() {
        return jobRepo.findAllByQuickFalseOrderByUpdatedAtDesc();
    }

    public Optional<SupplierJob> getJob(Long id) {
        return jobRepo.findById(id);
    }

    public List<SupplierJobNode> getNodes(Long jobId) {
        return nodeRepo.findByJobIdOrderBySeqAsc(jobId);
    }

    // ===== 节点操作 =====

    /**
     * T4（11-17-free-node-execution）codegen 门禁异常：默认仍拦（话术不变），但属于"可经用户显式
     * force 确认跳过"的门禁。控制器据此返回 forceable 标记，前端弹二次确认（写清后果）后带 force=true 重试。
     * 继承 IllegalArgumentException：既有 catch/断言（含工作流审批门禁回滚路径）语义不变。
     */
    public static class CodegenGateException extends IllegalArgumentException {
        public CodegenGateException(String message) { super(message); }
        public CodegenGateException(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * 执行 agent/agent_check 节点：发到绑定实例的常驻会话，产物写 artifact（异步）。
     * 回复含【卡点】→ 保持 RUNNING 且 pendingQuestion 挂起待玩家答复（R7），
     * 答复经 {@link #answerNode} 注入同一会话续跑。
     */
    public List<String> runNode(Long jobId, String nodeId, String extraInstruction) {
        return runNode(jobId, nodeId, extraInstruction, false);
    }

    /**
     * @param force T4：用户在页面二次确认后强制执行——codegen 三连门禁（开发提示词 digest / 会议文档+KV /
     *              实测证据）不满足时不再拦，按现有材料派发；生成的开发提示词缺失/过期时本次不携带（交付记录留痕）。
     * @return T3：{artifact:nX} 缺失产物的上游节点 ID 列表（降级派发已在 prompt 内显式声明；控制器透传给前端提示）
     */
    public List<String> runNode(Long jobId, String nodeId, String extraInstruction, boolean force) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        SupplierJobNode n = nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                .orElseThrow(() -> new IllegalArgumentException("节点不存在: " + nodeId));
        if (!"agent".equals(n.getType()) && !"agent_check".equals(n.getType())) {
            throw new IllegalArgumentException("该节点类型(" + n.getType() + ")不支持实例执行");
        }
        if ("RUNNING".equals(n.getStatus())) {
            throw new IllegalArgumentException("节点正在执行中，请等待完成");
        }
        if (job.getInstanceId() == null) {
            throw new IllegalArgumentException("存档还没绑定执行实例，请先在顶部选择实例");
        }
        if (!instanceRepo.existsById(job.getInstanceId())) throw new IllegalArgumentException("绑定实例不存在");
        kbService.syncFromJob(job);   // 幂等：确保存量文档在知识库中有索引（执行时先查库勿重抓）

        String generated = "";
        String forceNote = "";
        if ("codegen".equals(contextStage(n))) {
            if (force) {
                generated = generatedDevelopmentPrompt(job, codegenPrompt(jobId, true), true);
                forceNote = "已按用户确认强制执行：跳过写代码门禁校验"
                        + (generated.isBlank() ? "，本次未携带公司 Skill 生成的开发提示词" : "");
            } else {
                generated = generatedDevelopmentPrompt(job, codegenPrompt(jobId));
            }
        }
        Rendered rendered = renderWithKnowledge(n.getPrompt(), job, extraInstruction, contextStage(n));
        String prompt = rendered.prompt();
        if (n.getArtifact() != null && !n.getArtifact().isBlank()) {
            prompt += "\n\n## 该节点现有工件\n请在此基础上按补充/纠正指示修改，保留未要求改动的有效内容：\n\n" + n.getArtifact();
        }
        if (!generated.isBlank()) prompt += "\n\n## 公司 Skill 生成的开发提示词\n" + generated;
        if (prompt.length() > 400000) throw new IllegalArgumentException("派发请求超过 400000 字符，请拆分任务");
        String manifest = "准备时间：" + LocalDateTime.now() + "\n知识库：" + kbService.kbCode(job) + "\n阶段：" + contextStage(n) + "\n" + kbService.snapshotDelivery(kbService.kbCode(job), prompt);
        // T3：上游产物缺失不再阻塞——交付记录留痕（prompt 内已含显式"未携带"声明，绝不静默）
        if (!rendered.missingArtifacts().isEmpty()) {
            manifest += "\n上游产物缺失：" + String.join("、", rendered.missingArtifacts()) + "（提示词中已声明本次未携带该上下文）";
            log.info("[SupplierJob] 节点降级派发（上游无产物）: job={}, node={}, 缺失={}", jobId, nodeId, rendered.missingArtifacts());
        }
        if (!forceNote.isEmpty()) manifest += "\n" + forceNote;
        n.setDeliveryManifest(manifest);
        if (knowledgeService != null) n.setKnowledgeRunId(knowledgeService.record(job, nodeId, contextStage(n), rendered.pack(), prompt));
        n.setStatus("RUNNING");
        n.setStartedAt(n.getStartedAt() != null ? n.getStartedAt() : LocalDateTime.now());
        n.setNote("");
        n.setPendingQuestion("");
        nodeRepo.save(n);

        deliverToInstance(job, n, "job-node-" + jobId + "-" + nodeId, prompt);
        return rendered.missingArtifacts();
    }

    /** R7 卡点答复：把玩家回答注入执行该节点的原会话，agent 续跑（回复再卡点则继续挂起） */
    public void answerNode(Long jobId, String nodeId, String answer) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        SupplierJobNode n = nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                .orElseThrow(() -> new IllegalArgumentException("节点不存在: " + nodeId));
        if (!"RUNNING".equals(n.getStatus()) || n.getPendingQuestion().isBlank()) {
            throw new IllegalArgumentException("该节点当前没有待答复的卡点");
        }
        if (answer == null || answer.isBlank()) throw new IllegalArgumentException("答复内容不能为空");
        if (job.getInstanceId() == null) throw new IllegalArgumentException("存档未绑定执行实例");
        var pack = knowledge(job, contextStage(n));
        String context = pack.rendered() + referenceContext.load(job, n.isCodegenPrep());
        String message = "【卡点答复】继续未完成的工作，完成后按动作规范输出：\n\n" + answer.strip() + "\n\n" + context;
        n.setDeliveryManifest(n.getDeliveryManifest() + "\n续跑准备：" + LocalDateTime.now() + "\n"
                + kbService.snapshotDelivery(kbService.kbCode(job), message));
        n.setPendingQuestion("");
        if (knowledgeService != null) n.setKnowledgeRunId(knowledgeService.record(job, nodeId, contextStage(n), pack, message));
        nodeRepo.save(n);
        deliverToInstance(job, n, "job-answer-" + jobId + "-" + nodeId, message);
    }

    /** 发消息到实例主会话（虚拟线程异步）并统一处理回复；与飞书对话同会话同队列（11-05） */
    private void deliverToInstance(SupplierJob job, SupplierJobNode n, String threadName, String message) {
        Long jobId = job.getId();
        String nodeId = n.getNodeId();
        BotInstance inst = instanceRepo.findById(job.getInstanceId())
                .orElseThrow(() -> new IllegalArgumentException("绑定实例不存在: " + job.getInstanceId()));
        Long auditId = n.getKnowledgeRunId();
        var usage = new java.util.concurrent.atomic.AtomicReference<TurnResult>();
        Thread.ofVirtual().name(threadName).start(() -> {
            try {
                String dir = firstNonBlankStr(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
                // 主会话与飞书共用；supplierLane(job) 作为 openId 传入——保留日志标识与排队面板"工作台"标签
                String reply = claudeCodeService.chat(inst.getId(), supplierLane(job),
                        message, dir, inst.getClaudeModel(), progressListener(n, usage));
                if (knowledgeService != null) knowledgeService.finish(auditId, usage.get(), reply);
                applyNodeReply(n, reply);
            } catch (Exception e) {
                if (knowledgeService != null) knowledgeService.finish(auditId, usage.get(), null);
                log.error("[SupplierJob] 节点执行异常: job={}, node={}", jobId, nodeId, e);
                if (!nodeWritebackOwned(jobId, nodeId)) {
                    log.warn("[SupplierJob] 节点已被解除占用/接管，丢弃陈旧异常回写: job={}, node={}", jobId, nodeId);
                    return;
                }
                n.setNote("执行异常: " + e.getMessage());
                n.setStatus("PENDING");
                n.setProgress("");
                nodeRepo.save(n);
            }
        });
    }

    /** 执行进度监听：工具事件写 progress；思考增量节流(≥1.5s)写 thinking 尾部片段，前端轮询即见"在做什么+在想什么" */
    private TurnListener progressListener(SupplierJobNode n) { return progressListener(n, null); }

    private TurnListener progressListener(SupplierJobNode n, java.util.concurrent.atomic.AtomicReference<TurnResult> usage) {
        return new TurnListener() {
            private final StringBuilder think = new StringBuilder();
            private long lastThinkWrite;

            @Override public void onTurnStart() {
                n.setDeliveryManifest(n.getDeliveryManifest() + "\n实例开始处理：" + LocalDateTime.now());
                patchLive(n, f -> f.setDeliveryManifest(n.getDeliveryManifest()));
            }
            @Override public void onThinkingDelta(String delta) {
                if (delta == null || delta.isEmpty()) return;
                think.append(delta);
                if (think.length() > 3000) think.delete(0, think.length() - 3000);
                long now = System.currentTimeMillis();
                if (now - lastThinkWrite < 1500) return;
                lastThinkWrite = now;
                String tail = think.length() > 500 ? think.substring(think.length() - 500) : think.toString();
                patchLive(n, f -> f.setThinking(tail.strip()));
            }
            @Override public void onTextDelta(String delta) { }
            @Override public void onToolStart(ToolStep step) {
                think.setLength(0);   // 新工具动作开新段落，思考缓冲重置
                String raw = "🔧 " + step.name
                        + (step.detail == null || step.detail.isBlank() ? "" : " · " + step.detail.strip());
                final String text = raw.length() > 560 ? raw.substring(0, 560) + "…" : raw;
                patchLive(n, f -> f.setProgress(text));
            }
            @Override public void onToolEnd(ToolStep step) {
                if (step.status == ToolStep.Status.SUCCESS && step.evidenceInput != null && step.evidenceOutput != null
                        && (SupplierProbeEvidence.hasHttpRequest(JsonParser.parseString(step.evidenceInput))
                            || SupplierProbeEvidence.hasHttpRequest(JsonParser.parseString(step.evidenceOutput)))
                        && SupplierProbeEvidence.hasHttpResponse(JsonParser.parseString(step.evidenceOutput))) {
                    String evidence = "\n## 实测工具事件 " + step.name + " @ " + LocalDateTime.now()
                            + "\n请求：\n```json\n" + step.evidenceInput + "\n```\n返回：\n```json\n" + step.evidenceOutput + "\n```\n";
                    synchronized (n) {
                        if (n.getToolEvidence().length() + evidence.length() <= 1000000) n.setToolEvidence(n.getToolEvidence() + evidence);
                    }
                }
            }
            @Override public void onResultAvailable(TurnResult result) { if (usage != null) usage.set(result); }
            @Override public void onTurnComplete(TurnResult result) { }
            @Override public void onTurnError(String message, boolean aborted) { }
        };
    }

    /** 执行中的实时字段写入：仅 RUNNING 态更新，失败绝不影响执行主链 */
    private void patchLive(SupplierJobNode n, java.util.function.Consumer<SupplierJobNode> mut) {
        try {
            nodeRepo.findByJobIdAndNodeId(n.getJobId(), n.getNodeId()).ifPresent(f -> {
                if ("RUNNING".equals(f.getStatus())) {
                    mut.accept(f);
                    nodeRepo.save(f);
                }
            });
        } catch (Exception ignore) { }
    }

    /**
     * 统一处理节点回复：❌→note；行首【卡点】→挂起待答；正常→artifact 落库回 PENDING（等玩家点完成）。
     * <p>
     * 包级可见供单测。<b>陈旧回写守卫（11-17-unblock-instance-chat S3/S4）</b>：n 是派发时的旧实体；
     * 节点被 releaseNode（含中止活跃轮次）/僵尸巡检/删档接管后，DB 行已离开 RUNNING，此时旧轮次的
     * 回写（abort 返回"已停止"）必须整体丢弃——否则会抹掉解除占用留痕、把"已停止"写进 artifact，
     * QuickProbeService 的轮询会把 note 空+artifact 非空的段误判为<b>成功</b>并带垃圾工件续跑下一段。
     */
    void applyNodeReply(SupplierJobNode n, String reply) {
        if (!nodeWritebackOwned(n.getJobId(), n.getNodeId())) {
            log.warn("[SupplierJob] 节点已被解除占用/接管，丢弃陈旧回写: job={}, node={}, 回复{}字",
                    n.getJobId(), n.getNodeId(), reply == null ? 0 : reply.length());
            return;
        }
        if (reply != null && reply.startsWith("❌")) {
            n.setNote("执行失败: " + reply);
            n.setStatus("PENDING");
            log.warn("[SupplierJob] 节点执行失败: job={}, node={}, {}", n.getJobId(), n.getNodeId(), reply);
        } else if (reply != null && STANDBLOCK.matcher(reply).find()) {
            n.setPendingQuestion(reply);
            // 状态保持 RUNNING：等待玩家在工作台答复后注入续跑（R7）
            log.info("[SupplierJob] 节点卡点待答: job={}, node={}", n.getJobId(), n.getNodeId());
        } else {
            n.setArtifact(reply != null ? reply : "");
            n.setPendingQuestion("");
            n.setLastRunAt(LocalDateTime.now());
            n.setStatus("PENDING");
            log.info("[SupplierJob] 节点执行完成: job={}, node={}, 产物{}字（等待用户确认）",
                    n.getJobId(), n.getNodeId(), n.getArtifact().length());
        }
        if (!"RUNNING".equals(n.getStatus())) { n.setProgress(""); n.setThinking(""); }   // 只有卡点挂起态保留最后进度
        nodeRepo.save(n);
    }

    /**
     * 回写所有权守卫：DB 行仍为 RUNNING = 本轮（正常完成/❌失败/【卡点】）回写仍拥有该节点；
     * 已被解除占用、巡检降级或删档（行不存在）→ false，陈旧回写整体丢弃。
     * 读库失败时放行回写（宁可覆盖也不丢真实产物——解除留痕可再补，artifact 丢了要重跑整轮）。
     */
    private boolean nodeWritebackOwned(Long jobId, String nodeId) {
        try {
            return nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                    .map(f -> "RUNNING".equals(f.getStatus())).orElse(false);
        } catch (Exception e) {
            log.warn("[SupplierJob] 回写守卫读库失败，按仍持有处理: job={}, node={}, {}", jobId, nodeId, e.getMessage());
            return true;
        }
    }

    /** 玩家确认节点完成：蓝→绿，推进当前节点。带写代码门禁的节点必须先交齐会议文档+KV配置 */
    @Transactional
    public void completeNode(Long jobId, String nodeId) { completeNode(jobId, nodeId, false); }

    /** meetingMaterialsUploaded=true：工作流待办已上传会议材料，会议文档视为已交（三通道断连修复） */
    @Transactional
    public void completeNode(Long jobId, String nodeId, boolean meetingMaterialsUploaded) { completeNode(jobId, nodeId, meetingMaterialsUploaded, false); }

    /**
     * @param force T4（11-17-free-node-execution）：用户已在页面二次确认——跳过 codegen 三连门禁
     *              （会议文档+KV / 开发提示词 digest / Postman 实测证据）强制标记完成。默认 false 仍拦，话术不变。
     */
    @Transactional
    public void completeNode(Long jobId, String nodeId, boolean meetingMaterialsUploaded, boolean force) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        SupplierJobNode n = nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                .orElseThrow(() -> new IllegalArgumentException("节点不存在: " + nodeId));
        if ("RUNNING".equals(n.getStatus())) throw new IllegalArgumentException("节点尚在执行，不能标记完成");
        if (n.isCodegenPrep() && !force) {
            boolean docDone = !job.getMeetingDocUrl().isBlank() || meetingMaterialsUploaded;
            boolean kvDone = configsComplete(job.getConfigJson());
            if (!docDone || !kvDone) throw new CodegenGateException(prepMissingMessage(docDone, kvDone));
        }
        if (!force && "codegen".equals(contextStage(n))) generatedDevelopmentPrompt(job, codegenPrompt(jobId));
        if (!force && isProbeNode(n) && (n.getToolEvidence().isBlank() || n.getArtifact().isBlank())) {
            throw new CodegenGateException("缺少成功的 Postman 实测工具记录（MCP 或 postman CLI 执行均可），请运行实测节点；文字报告与自由 curl 不能代替真实请求/返回");
        }
        if (force) log.info("[SupplierJob] 节点按用户确认强制完成（跳过写代码门禁）: job={}, node={}", jobId, nodeId);
        kbService.archiveArtifact(job, nodeId, n.getTitle(), n.getArtifact()
                + (n.getToolEvidence().isBlank() ? "" : "\n\n# 实测执行证据\n" + n.getToolEvidence()));
        n.setStatus("DONE");
        n.setDoneAt(LocalDateTime.now());
        nodeRepo.save(n);

        // 推进当前节点 = 第一个 PENDING
        nodeRepo.findFirstByJobIdAndStatusOrderBySeqAsc(jobId, "PENDING").ifPresentOrElse(
                next -> job.setCurrentNodeId(next.getNodeId()),
                () -> {
                    job.setCurrentNodeId(null);
                    job.setStatus("COMPLETED");
                    log.info("[SupplierJob] 🎉 存档通关: id={}, name={}", jobId, job.getName());
                });
        jobRepo.save(job);
        scheduleWikiRecompile(job);
    }

    /** 工件归档进 KB 弄脏 Wiki 来源后自动重编译（镜像 dispatch 的门槛条件）；事务提交后执行，best-effort */
    private void scheduleWikiRecompile(SupplierJob job) {
        Runnable run = () -> {
            try {
                SupplierWikiService wiki = wikiProvider == null ? null : wikiProvider.getIfAvailable();
                if (wiki == null || !"WIKI".equals(job.getKnowledgeMode())) return;
                String status = String.valueOf(wiki.status(job).get("status"));
                if ("READY".equals(status) || "BUILDING".equals(status)) return;
                wiki.build(job);
                log.info("[SupplierJob] 工件更新触发 Wiki 自动重编译: job={}, 原状态={}", job.getId(), status);
            } catch (Exception e) { log.warn("[SupplierJob] Wiki 自动重编译未启动 job={}: {}", job.getId(), e.getMessage()); }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive())
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() { run.run(); }
                });
        else run.run();
    }

    static boolean isProbeNode(SupplierJobNode node) {
        return "probe".equals(node.getContextStage()) || (node.getTitle() != null && (node.getTitle().contains("实测") || node.getTitle().contains("Postman")));
    }

    // ===== 写代码前置准备（10-29-codegen-prep） =====

    /** 三方会议文档必须是飞书云文档 https 链接（feishu.cn / larksuite.com 及其子域） */
    static boolean isFeishuDocUrl(String url) {
        try {
            java.net.URI u = new java.net.URI(url == null ? "" : url.trim());
            String host = u.getHost();
            return "https".equalsIgnoreCase(u.getScheme()) && host != null
                    && (host.equals("feishu.cn") || host.endsWith(".feishu.cn")
                        || host.equals("larksuite.com") || host.endsWith(".larksuite.com"));
        } catch (Exception e) {
            return false;
        }
    }

    /** 门禁达成判定：会议文档链接非空 且 至少一组 key/value 都完整的配置 */
    static boolean prepComplete(String meetingDocUrl, String configJson) {
        return meetingDocUrl != null && !meetingDocUrl.isBlank() && configsComplete(configJson);
    }

    /** KV 成对校验：至少一组 key/value 都完整的配置（门禁拆分与待办实时状态共用） */
    static boolean configsComplete(String configJson) {
        try {
            JsonArray arr = JsonParser.parseString(configJson == null || configJson.isBlank() ? "[]" : configJson).getAsJsonArray();
            for (JsonElement el : arr) {
                if (el.isJsonObject()) {
                    JsonObject o = el.getAsJsonObject();
                    String k = str(o, "key", "").trim();
                    String v = str(o, "value", "").trim();
                    if (!k.isEmpty() && !v.isEmpty()) return true;
                }
            }
        } catch (Exception ignore) { }
        return false;
    }

    /** 自由文本里出现的飞书云文档链接；要求域名后即结束或接非域名字符，防止 sub.feishu.cn.evil.com 截断误判 */
    private static final Pattern FEISHU_URL_IN_TEXT = Pattern.compile(
            "https://[A-Za-z0-9.-]+\\.(?:feishu\\.cn|larksuite\\.com)(?:/[^\\s\"'<>【】（）\\[\\]]*)?");

    /** 从待办答复等自由文本提取第一个合法飞书云文档链接；复用 isFeishuDocUrl 完整校验防伪装域；无则 null */
    static String extractFeishuDocUrl(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher m = FEISHU_URL_IN_TEXT.matcher(text);
        while (m.find()) {
            if (m.end() < text.length()) {
                char next = text.charAt(m.end());
                if (Character.isLetterOrDigit(next) || next == '.' || next == '-' || next == '_') continue;   // 主机名未结束=伪装域前缀
            }
            String url = m.group();
            int cut = url.length();
            for (int i = "https://".length(); i < url.length(); i++) if (url.charAt(i) > 127) { cut = i; break; }   // 链接后紧跟的中文标点/文字不入 URL
            url = url.substring(0, cut);
            if (isFeishuDocUrl(url)) return url;
        }
        return null;
    }

    /** 门禁失败话术：只列缺失项及各自提交通道，避免"文档+配置"混说导致用户误判 */
    static String prepMissingMessage(boolean docDone, boolean kvDone) {
        StringBuilder sb = new StringBuilder("【写代码准备】未完成：");
        if (!docDone) sb.append("☐ 未收到三方会议文档：在待办答复框粘贴飞书云文档链接、或上传会议材料文件，或在节点卡「写代码准备」提交");
        if (!docDone && !kvDone) sb.append("；");
        if (!kvDone) sb.append("☐ 未填配置 key/value：在节点卡「写代码准备」保存至少一组完整的 key/value");
        return sb.toString();
    }

    public boolean prepReady(SupplierJob job) {
        return prepComplete(job.getMeetingDocUrl(), job.getConfigJson())
                && !job.getSpecDocPath().isBlank() && !job.getPromptSkillPath().isBlank()
                && !formatSkills(job.getSkillsJson()).isBlank();
    }

    /** 保存写代码准备信息（部分更新：null 字段不动；configs 传数组 JSON 字符串或 null） */
    @Transactional
    public SupplierJob savePrep(Long jobId, String meetingDocUrl, String specDocPath, String configsJson) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        if (meetingDocUrl != null) {
            String m = meetingDocUrl.trim();
            if (!m.isEmpty() && !isFeishuDocUrl(m)) {
                throw new IllegalArgumentException("三方会议文档必须是飞书云文档链接（https，域名 feishu.cn / larksuite.com）");
            }
            job.setMeetingDocUrl(m);
        }
        if (specDocPath != null) job.setSpecDocPath(specDocPath.trim());
        if (configsJson != null) {
            JsonArray arr;
            try {
                arr = JsonParser.parseString(configsJson).getAsJsonArray();
            } catch (Exception e) {
                throw new IllegalArgumentException("配置格式非法（需 key/value 数组）");
            }
            for (JsonElement el : arr) {
                JsonObject o = el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
                String k = str(o, "key", "").trim();
                String v = str(o, "value", "").trim();
                if (!k.isEmpty() != !v.isEmpty()) throw new IllegalArgumentException("配置项 key 和 value 需成对填写: " + (k.isEmpty() ? v : k));
            }
            job.setConfigJson(arr.toString());
        }
        SupplierJob saved = jobRepo.save(job);
        log.info("[SupplierJob] 写代码准备已保存: job={}, 会议文档={}, 配置{}组, spec={}",
                jobId, saved.getMeetingDocUrl().isBlank() ? "无" : "有",
                JsonParser.parseString(saved.getConfigJson()).getAsJsonArray().size(),
                saved.getSpecDocPath().isBlank() ? "无" : "有");
        return saved;
    }

    public void savePromptSkill(Long jobId, String path) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        job.setPromptSkillPath(path.trim());
        jobRepo.save(job);
    }

    /** 生成发给实例的写代码提示词（聚合六类参考资料，用户一键复制粘贴到飞书） */
    public String generateCodegenPrompt(Long jobId) {
        String original = codegenPrompt(jobId);
        SupplierJob job = jobRepo.findById(jobId).orElseThrow();
        if (job.getInstanceId() == null) throw new IllegalArgumentException("请先绑定执行实例");
        BotInstance inst = instanceRepo.findById(job.getInstanceId()).orElseThrow(() -> new IllegalArgumentException("执行实例不存在"));
        var pack = knowledgeService == null ? null : knowledge(job, "codegen");
        if (pack != null && !original.contains(pack.rendered())) throw new IllegalArgumentException("生成前材料发生变化，请重试");
        String context = original + SupplierTrellisContext.prepare(job, original);
        String suffix = "\n\n## 工作台强制附带的原始上下文与任务\n" + context;
        int budget = CODEGEN_PROMPT_MAX_CHARS - suffix.length();
        if (budget <= 0) {
            throw new IllegalArgumentException("工作台强制附带的原始上下文与任务共 " + suffix.length()
                    + " 字符，已达到或超过提示词上限 " + CODEGEN_PROMPT_MAX_CHARS
                    + " 字符，无法在不截断必需上下文的前提下生成提示词；请精简知识库参考材料后重试");
        }
        String workingDir = firstNonBlankStr(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
        // 11-05：生成任务同样并入实例主会话（旧一次性 prompt lane 废弃）；主会话与飞书共享，不做任何 lane 清理
        String meta = "按下方公司提示词生成 Skill 执行提示词生成任务。只输出用于下一步供应商开发的最终提示词，保留所有必需材料、来源与 Trellis 流程；本轮不要修改代码，不要调用供应商接口。"
                + "【字数硬上限】你输出的最终提示词正文不得超过 " + budget + " 个字符；工作台还会在正文后强制附带 " + suffix.length()
                + " 个字符的原始上下文与任务，因此完整提示词合计不得超过 " + CODEGEN_PROMPT_MAX_CHARS + " 个字符。"
                + "请合并/精简重复的 skill 模板与说明文字，但必须保留所有必需材料、关键约束、Trellis 流程、实测结论与交付要求。"
                + WORDING_RULE + "\n" + context;   // 元指令尾部拼措辞纪律：约束生成轮自身输出的用词
        String result = measuredChat(job, "prompt-generation", "codegen", pack, supplierLane(job), inst, meta, workingDir);
        if (result == null || result.isBlank() || result.startsWith("❌") || hasStandblockOutsideFences(result)) {
            throw new IllegalArgumentException("提示词 Skill 执行未完成：" + result);
        }
        // 超预算：同一实例主会话自动再压缩一次；有效则采用，否则保留原文走硬截断兜底
        if (result.length() > budget) {
            String compressMeta = "你上一轮输出的提示词共 " + result.length() + " 个字符，超过正文预算 " + budget + " 个字符。"
                    + "请压缩为不超过 " + budget + " 个字符的最终提示词正文（加上工作台强制附带的 " + suffix.length()
                    + " 个字符原始上下文后合计不得超过 " + CODEGEN_PROMPT_MAX_CHARS + " 个字符）；"
                    + "合并/精简重复的 skill 模板与说明文字，保留必需材料、关键约束、Trellis 流程、实测结论与交付要求。"
                    + "只输出压缩后的提示词正文，不要输出解释。" + WORDING_RULE;
            try {
                String compressed = measuredChat(job, "prompt-generation", "codegen", pack, supplierLane(job), inst, compressMeta, workingDir);
                if (compressed != null && !compressed.isBlank() && !compressed.startsWith("❌") && !hasStandblockOutsideFences(compressed)) {
                    result = compressed;
                }
            } catch (RuntimeException ex) {
                log.warn("[SupplierJob] 提示词压缩轮失败，保留原文并走硬截断兜底: job={}, {}", jobId, ex.getMessage());
            }
        }
        // 硬性保证最终提示词（含强制附加上下文）≤ 20000 字符
        result = truncateCodegenResult(result, budget);
        String finalPrompt = result + suffix;
        kbService.archiveArtifact(job, "generated-prompt", "公司 Skill 生成的对接提示词", finalPrompt);
        job.setGeneratedPromptDigest(SupplierReferenceContext.digest(original));
        jobRepo.save(job);
        return finalPrompt;
    }

    /** 生成提示词最终长度硬上限（含强制附带的原始上下文与任务） */
    static final int CODEGEN_PROMPT_MAX_CHARS = 20000;
    /** 超预算兜底截断标记（计入预算内） */
    static final String CODEGEN_TRUNCATION_MARKER = "\n\n…（已按 " + CODEGEN_PROMPT_MAX_CHARS + " 字符上限截断）";

    /**
     * 按正文预算截断结果并附明确截断标记，返回长度必 ≤ budget（不拆分 UTF-16 代理对）。
     * 极端情况下预算连完整标记都放不下时退化为更短标记，仍保证不超限。
     */
    static String truncateCodegenResult(String result, int budget) {
        if (result == null || result.length() <= budget) return result;
        if (budget <= 0) return "";
        String marker = CODEGEN_TRUNCATION_MARKER;
        int keep = budget - marker.length();
        if (keep < 0) {
            String compact = "…（截断）";
            if (compact.length() <= budget) return cutAt(result, budget - compact.length()) + compact;
            return cutAt(result, budget);
        }
        return cutAt(result, keep) + marker;
    }

    private static String cutAt(String s, int max) {
        if (max <= 0) return "";
        if (s.length() <= max) return s;
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    private String generatedDevelopmentPrompt(SupplierJob job, String currentContext) {
        return generatedDevelopmentPrompt(job, currentContext, false);
    }

    /** force=true（T4）：门禁不满足时返回空串（本次派发不携带生成的开发提示词），不抛异常 */
    private String generatedDevelopmentPrompt(SupplierJob job, String currentContext, boolean force) {
        if (!SupplierReferenceContext.digest(currentContext).equals(job.getGeneratedPromptDigest())) {
            if (force) return "";
            throw new CodegenGateException("请先用公司 Skill 生成开发提示词；材料变更后需要重新生成");
        }
        var entry = kbService.list(kbService.kbCode(job)).stream()
                .filter(e -> ("job:" + job.getId() + "/node:generated-prompt").equals(e.getSource()) && "DONE".equals(e.getStatus()))
                .findFirst();
        if (entry.isEmpty()) {
            if (force) return "";
            throw new CodegenGateException("生成的开发提示词已缺失，请重新生成");
        }
        try { return kbService.readMd(entry.get().getId()); }
        catch (java.io.IOException ex) {
            if (force) return "";
            throw new CodegenGateException("无法读取开发提示词，请重新生成", ex);
        }
    }

    public String codegenPrompt(Long jobId) { return codegenPrompt(jobId, false); }

    /**
     * force=true（T4）：跳过"会议文档+完整配置"与"带真实工具证据的实测节点"两道门禁，
     * 按现有材料直接组装（缺失项由 buildCodegenPrompt 在提示词中如实标注"未提交/尚无实测档案"）。
     */
    public String codegenPrompt(Long jobId, boolean force) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        if (!force && !prepComplete(job.getMeetingDocUrl(), job.getConfigJson())) throw new CodegenGateException("请先保存会议文档和完整配置");
        String kbIndex = knowledge(job, "codegen").rendered() + referenceContext.load(job, true);
        String skills = formatSkills(job.getSkillsJson());
        List<SupplierJobNode> probes = nodeRepo.findByJobIdOrderBySeqAsc(jobId).stream()
                .filter(x -> isProbeNode(x) && "DONE".equals(x.getStatus()) && !x.getToolEvidence().isBlank()).toList();
        if (probes.isEmpty() && !force) throw new CodegenGateException("请先完成带真实 Postman 工具证据（MCP 或 CLI）的实测节点");
        String n2 = probes.isEmpty() ? "" : ("WIKI".equals(job.getKnowledgeMode())
                ? "实测结论已编译进本版本 Wiki；完整请求/响应按 Wiki 中的来源 ID 阅读。已校验实测节点：" + probes.stream().map(SupplierJobNode::getNodeId).toList()
                : probes.stream().map(x -> x.getArtifact() + "\n\n" + x.getToolEvidence()).collect(java.util.stream.Collectors.joining("\n\n")));
        String prompt = buildCodegenPrompt(job.getSupplierName(), job.getSupplierCode(), job.getLibraryPath(),
                kbIndex, skills, job.getMeetingDocUrl(), job.getSpecDocPath(), job.getConfigJson(), n2);
        if (prompt.length() > 240000) throw new IllegalArgumentException("开发上下文超过 240000 字符，请按使用阶段整理知识库或拆分任务");
        return prompt;
    }

    /** 纯函数便于单测：提示词组装 */
    static String buildCodegenPrompt(String supplierName, String supplierCode, String libraryPath,
                                     String kbIndex, String skills, String meetingDocUrl,
                                     String specDocPath, String configsJson, String n2Artifact) {
        StringBuilder p = new StringBuilder();
        p.append("【供应商接入 · 写代码】\n")
         .append("请为供应商 ").append(supplierName).append("（ID: ").append(supplierCode)
         .append("）编写供应商对接代码，类库目录: ").append(libraryPath).append("。\n")
         // 措辞纪律进头部区（参考资料之前）：生成的开发提示词必须自带纪律，实例后续长会话（写码/注释/提交）继承约束
         .append(WORDING_RULE).append("\n")
         .append("== 参考资料（动手前务必先读） ==\n")
         .append("1) 接口文档知识库（已解析为本地 Markdown，先 Read 这些文件，不要重新抓取）：\n")
         .append(kbIndex).append("\n\n")
         .append("2) 接口实测档案（Postman Collection 与逐接口\"文档 vs 实际\"差异，来自工作台实测节点工件）：\n");
        if (n2Artifact != null && !n2Artifact.isBlank()) {
            String a = n2Artifact;
            p.append(a).append("\n");
        } else {
            p.append("（尚无实测档案——若接口尚未实测，先在工作台完成实测节点再写代码）\n");
        }
        p.append("\n3) 三方会议文档（本次实现的重要参考，飞书云文档）：")
         .append(meetingDocUrl == null || meetingDocUrl.isBlank() ? "（未提交）" : meetingDocUrl).append("\n")
         .append("4) spec 文档：").append(specDocPath == null || specDocPath.isBlank() ? "（未提供）" : specDocPath).append("\n")
         .append("5) 当前配置 key/value（实现中按这些键名读取配置）：\n");
        StringBuilder kv = new StringBuilder();
        try {
            for (JsonElement el : JsonParser.parseString(configsJson == null ? "[]" : configsJson).getAsJsonArray()) {
                if (el.isJsonObject()) {
                    JsonObject o = el.getAsJsonObject();
                    kv.append("   - ").append(str(o, "key", "")).append(" = ").append(str(o, "value", "")).append('\n');
                }
            }
        } catch (Exception ignore) { }
        p.append(kv.length() == 0 ? "   （无）\n" : kv);
        p.append("\n6) Skill（写码流程遵循）：\n").append(skills.isBlank() ? "（存档未配置 skill）\n" : skills + "\n");
        p.append("\n== 注意事项 ==\n")
         .append("- 如果实现用到 redis（缓存 key/开关），记得去配置中心完成配置。\n")
         .append("- 覆盖度自查：同步城市/国家/酒店/房型/报价、查价、验价、下单、查单、取消各接口映射齐全，鉴权方式与实测档案一致。\n")
         .append("- 按 create-supplier skill 的流程与项目规范落码，完成后自查并汇报。\n");
        return p.toString();
    }

    // ===== 开发期对话节点（三期 R4）：原始话 → 重写提示词，无限轮，记录存节点 =====

    /** 用户在本节点发一句话：结合知识库索引+本节点历史+skill，让实例重写为可执行提示词 */
    public void askNode(Long jobId, String nodeId, String text) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        if (text == null || text.isBlank()) throw new IllegalArgumentException("内容不能为空");
        if (job.getInstanceId() == null) throw new IllegalArgumentException("存档未绑定执行实例，无法生成提示词");
        BotInstance inst = instanceRepo.findById(job.getInstanceId())
                .orElseThrow(() -> new IllegalArgumentException("绑定实例不存在"));
        SupplierJobNode n = nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                .orElseThrow(() -> new IllegalArgumentException("节点不存在"));
        if (!n.isDevChat()) throw new IllegalArgumentException("该节点不是开发期对话节点");
        var chatPack = chatKnowledge(job, "codegen");
        String kbIndex = chatPack.rendered();

        com.lark.oapi.sample.ws.model.entity.SupplierNodeChat u = new com.lark.oapi.sample.ws.model.entity.SupplierNodeChat();
        u.setJobId(jobId); u.setNodeId(nodeId); u.setRole("user"); u.setText(text.strip());
        nodeChatRepo.save(u);
        com.lark.oapi.sample.ws.model.entity.SupplierNodeChat a = new com.lark.oapi.sample.ws.model.entity.SupplierNodeChat();
        a.setJobId(jobId); a.setNodeId(nodeId); a.setRole("agent"); a.setStatus("PENDING"); a.setText("");
        nodeChatRepo.save(a);

        StringBuilder hist = new StringBuilder();
        List<com.lark.oapi.sample.ws.model.entity.SupplierNodeChat> all = nodeChatRepo.findByJobIdAndNodeIdOrderByIdAsc(jobId, nodeId);
        for (var m : all.subList(Math.max(0, all.size() - 31), all.size())) {
            if (m.getId().equals(a.getId())) continue;
            hist.append("user".equals(m.getRole()) ? "用户: " : "重写结果: ")
                .append(m.getText().strip().replaceAll("\\s+", " ")).append('\n');
        }
        String skills = formatSkills(job.getSkillsJson());
        Thread.ofVirtual().name("devchat-" + jobId + "-" + nodeId).start(() -> {
            try {
                String prompt = "【开发期提示词重写】你是供应商接入任务的提示词代笔。\n"
                        + "供应商: " + job.getSupplierName() + "（ID: " + job.getSupplierCode() + "），类库: " + job.getLibraryPath() + "\n\n"
                        + kbIndex + "\n\n【可用 Skill】\n" + (skills.isBlank() ? "（无）" : skills) + "\n\n"
                        + "== 本节点历史沟通（旧→新，含本轮） ==\n" + hist + "\n\n"
                        + "请把用户本轮原始诉求重写成一条可直接交给开发实例执行的完整提示词："
                        + "保留用户本意，补齐必要上下文（该读哪些知识库文件、遵循哪个 skill、对照哪份会议文档/实测档案）；"
                        + "信息不足以重写时不要瞎猜，单独一行【卡点】+问题。\n"
                        + "只输出最终提示词正文，用 ```prompt 代码块包裹，不要任何解释。"
                        + WORDING_RULE;   // 重写提示词轮不走 ACTION_SPEC，尾部单独拼措辞纪律
                String dir = firstNonBlankStr(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
                String reply = measuredChat(job, nodeId, "codegen", chatPack, supplierLane(job), inst, prompt, dir);
                boolean bad = reply == null || reply.startsWith("❌");
                a.setText(bad ? (reply == null ? "（无回复）" : reply) : extractPromptBlock(reply));
                a.setStatus(bad ? "FAILED" : "DONE");
            } catch (Exception e) {
                a.setText("生成失败: " + e.getMessage());
                a.setStatus("FAILED");
            }
            nodeChatRepo.save(a);
        });
    }

    public List<com.lark.oapi.sample.ws.model.entity.SupplierNodeChat> nodeChatHistory(Long jobId, String nodeId) {
        return nodeChatRepo.findByJobIdAndNodeIdOrderByIdAsc(jobId, nodeId);
    }

    /** 从回复里取 ```prompt 代码块正文（没有代码块就原样返回） */
    static String extractPromptBlock(String out) {
        if (out == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?s)```(?:prompt|text|md|markdown)?\\s*\\n(.*?)\\n```").matcher(out);
        if (m.find()) return m.group(1).strip();
        return out.strip();
    }

    // ===== n4 提示词要点自检（三期 R3，纯静态规则） =====

    public record PromptCheck(String item, boolean pass, String hint) {}
    private record Rule(String label, String[] keys, String hint) {}

    static final List<Rule> PROMPT_RULES = List.of(
            new Rule("trellis 任务管理", new String[]{"trellis"}, "开发过程用 trellis 任务管理：先建子任务（PRD+验收标准），按 before-dev→implement→check→finish 规范推进"),
            new Rule("使用 skill", new String[]{"skill"}, "实现必须遵循提示词中列出的 skill（SKILL.md 及其引用文件），不确定时先读再写"),
            new Rule("spec 文档", new String[]{"spec"}, "动手前先阅读 spec 文档并遵循项目规范"),
            new Rule("知识库索引", new String[]{"知识库", ".md"}, "先查知识库索引并 Read 对应 .md 文件获取接口文档内容，不要重新抓取"),
            new Rule("三方会议文档", new String[]{"feishu.cn", "larksuite.com", "会议"}, "业务约定以三方会议文档（飞书云文档链接）为准，逐条核对"),
            new Rule("配置 key/value", new String[]{"配置", "key"}, "配置按 key/value 清单从配置中心读取，禁止硬编码"),
            new Rule("redis 提醒", new String[]{"redis"}, "实现用到 redis（缓存 key/开关）时，记得去配置中心完成配置"),
            new Rule("实测/Postman 档案", new String[]{"实测", "postman", "collection"}, "接口实现对照实测档案（Postman Collection 与差异记录），文档与实际不一致以实测为准"));

    public static List<PromptCheck> checkCodegenPrompt(String prompt) {
        String p = prompt == null ? "" : prompt.toLowerCase();
        return PROMPT_RULES.stream()
                .map(r -> new PromptCheck(r.label(),
                        java.util.Arrays.stream(r.keys()).anyMatch(p::contains), r.hint()))
                .toList();
    }

    /** 按检查结果把缺失要点针对性补写进提示词（幂等：再跑一遍检查全过） */
    public static String fixCodegenPrompt(String prompt) {
        String base = prompt == null ? "" : prompt;
        List<PromptCheck> missing = checkCodegenPrompt(base).stream().filter(c -> !c.pass()).toList();
        if (missing.isEmpty()) return base;
        StringBuilder sb = new StringBuilder(base.stripTrailing());
        sb.append("\n\n== 补充规范（自动检查补齐） ==\n");
        for (PromptCheck c : missing) sb.append("- ").append(c.hint()).append('\n');
        return sb.toString();
    }

    /** 手动编辑工件（玩家纠正报告） */
    @Transactional
    public void saveArtifact(Long jobId, String nodeId, String artifact) {
        SupplierJobNode n = nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                .orElseThrow(() -> new IllegalArgumentException("节点不存在"));
        n.setArtifact(artifact != null ? artifact : "");
        nodeRepo.save(n);
        SupplierJob job = jobRepo.findById(jobId).orElseThrow();
        kbService.archiveArtifact(job, nodeId, n.getTitle(), n.getArtifact() + (n.getToolEvidence().isBlank() ? "" : "\n\n" + n.getToolEvidence()));
        scheduleWikiRecompile(job);
    }

    /**
     * 工作流待办提交专用：只把答复文本落到节点工件，<b>不</b>写知识库。
     * 知识库归档统一由随后 completeNode 尾部完成（门禁校验之后、同一事务内唯一一次，
     * source "job:X/node:Y" 幂等）。若在门禁前先 archiveArtifact，答复文本会立即成为
     * Wiki 来源（SupplierWikiSources.snapshot 收录非 archive 的 KB 条目），同事务内的
     * codegen 新鲜度校验（SupplierWikiService.ready 的来源指纹比对）必败——用户会陷入
     * "重建 Wiki → 提交待办 → 又提示 Wiki 已过期"的死循环，且事务回滚后重编译也不会发生。
     */
    @Transactional
    public void setArtifactForCompletion(Long jobId, String nodeId, String artifact) {
        SupplierJobNode n = nodeRepo.findByJobIdAndNodeId(jobId, nodeId)
                .orElseThrow(() -> new IllegalArgumentException("节点不存在"));
        n.setArtifact(artifact != null ? artifact : "");
        nodeRepo.save(n);
    }

    // ===== 对话区（用户随时问执行实例"现在什么情况"） =====

    /**
     * 用户提问：落库 user 行 + 预占 agent PENDING 行，随后以独立轮次发到实例主会话（与飞书对话共用，11-05）。
     * 会话串行：若节点执行中，TerminalSession 自动排队，当前执行段结束后被回答（不丢消息）。
     */
    public void ask(Long jobId, String question) {
        SupplierJob job = jobRepo.findById(jobId).orElseThrow(() -> new IllegalArgumentException("工作不存在"));
        if (question == null || question.isBlank()) throw new IllegalArgumentException("问题不能为空");
        if (job.getInstanceId() == null) throw new IllegalArgumentException("存档未绑定执行实例，无法提问");
        BotInstance inst = instanceRepo.findById(job.getInstanceId())
                .orElseThrow(() -> new IllegalArgumentException("绑定实例不存在"));
        var chatPack = chatKnowledge(job, "all");
        String chatContext = chatPack.rendered();
        com.lark.oapi.sample.ws.model.entity.SupplierJobChat u = new com.lark.oapi.sample.ws.model.entity.SupplierJobChat();
        u.setJobId(jobId); u.setRole("user"); u.setText(question.strip());
        chatRepo.save(u);
        com.lark.oapi.sample.ws.model.entity.SupplierJobChat a = new com.lark.oapi.sample.ws.model.entity.SupplierJobChat();
        a.setJobId(jobId); a.setRole("agent"); a.setStatus("PENDING"); a.setText("");
        chatRepo.save(a);
        Thread.ofVirtual().name("job-chat-" + jobId).start(() -> {
            try {
                String dir = firstNonBlankStr(inst.getClaudeWorkingDir(), inst.getShellWorkingDir(), "");
                String openId = supplierLane(job);
                String reply = measuredChat(job, "chat", "all", chatPack, openId, inst,
                        buildAskMessage(job.getName(), question, chatContext),
                        dir, chatProgressListener(a, inst.getId()));
                boolean bad = reply == null || reply.startsWith("❌");
                a.setText(bad ? (reply == null ? "（无回复）" : reply) : reply);
                a.setStatus(bad ? "FAILED" : "DONE");
            } catch (Exception e) {
                a.setText("提问投递失败: " + e.getMessage());
                a.setStatus("FAILED");
            }
            chatRepo.save(a);
        });
    }

    /** 纯函数便于单测：对话区【用户提问】消息组装，尾部拼措辞纪律（对话轮不走 ACTION_SPEC，需单独注入） */
    static String buildAskMessage(String jobName, String question, String chatContext) {
        return "【用户提问】关于本次供应商接入任务（" + jobName + "），请就你当前掌握的情况直接、简短回答；"
                + "不要因此重跑或中断任何任务，只回答：\n\n" + question.strip() + "\n\n" + chatContext
                + WORDING_RULE;
    }

    public List<com.lark.oapi.sample.ws.model.entity.SupplierJobChat> chatHistory(Long jobId) {
        return chatRepo.findByJobIdOrderByIdAsc(jobId);
    }

    // ===== prompt 渲染 =====

    /** 存档知识库归属码（控制器 detail JSON 用，前端按它拉知识库面板） */
    public String getKbCode(SupplierJob job) { return kbService.kbCode(job); }

    /** 幂等把存量 docs_json 引用并入知识库（详情打开/执行前都会调，失败静默不影响主流程） */
    public void ensureKbSync(SupplierJob job) { kbService.syncFromJob(job); }

    /**
     * 占位符：{supplierName} {supplierId} {libraryPath} {docs}=知识库索引 {skills} {extra} {artifact:nX}
     * 末尾统一追加 ACTION_SPEC（动作规范，与前文冲突以规范为准）。
     * 若 prompt 未写 {skills} 且存档配置了 skill，则自动在末尾追加"可用技能"段（内置模板无需修改即生效）。
     */
    static String contextStage(SupplierJobNode node) {
        if (!"auto".equals(node.getContextStage())) return node.getContextStage();
        if (node.isCodegenPrep() || isCodegenTitle(node.getTitle())) return "codegen";
        if (isProbeNode(node)) return "probe";
        if (node.getTitle() != null && node.getTitle().contains("分析")) return "analysis";
        return "all";
    }

    String renderPrompt(String template, SupplierJob job, String extra) { return renderPrompt(template, job, extra, "all"); }

    private String measuredChat(SupplierJob job, String nodeId, String stage, SupplierKnowledgeService.Pack pack,
                                String openId, BotInstance instance, String prompt, String directory) {
        return measuredChat(job, nodeId, stage, pack, openId, instance, prompt, directory, null);
    }

    /**
     * 在<b>实例主会话</b>上发一轮对话并采集知识审计（11-05：工作台所有对话入口与飞书共用同一主会话——
     * 同 sessionID、同串行队列、同上下文）。
     * @param openId 仅用于日志与排队面板"工作台"来源标签（supplier-job- 前缀），不再是 lane 名
     * @param progress 进度监听（可为 null）：对话区实时回写用；事件原样转发，
     *                 usage 采集（onResultAvailable）与知识审计行为对所有调用点保持不变
     */
    private String measuredChat(SupplierJob job, String nodeId, String stage, SupplierKnowledgeService.Pack pack,
                                String openId, BotInstance instance, String prompt, String directory,
                                TurnListener progress) {
        Long audit = knowledgeService == null ? null : knowledgeService.record(job, nodeId, stage, pack, prompt);
        var usage = new java.util.concurrent.atomic.AtomicReference<TurnResult>();
        try {
            String reply = claudeCodeService.chat(instance.getId(), openId, prompt, directory, instance.getClaudeModel(),
                    new NoopListener() {
                        @Override public void onResultAvailable(TurnResult result) { usage.set(result); }
                        @Override public void onTurnStart() { if (progress != null) progress.onTurnStart(); }
                        @Override public void onQueued() { if (progress != null) progress.onQueued(); }
                        @Override public void onThinkingDelta(String d) { if (progress != null) progress.onThinkingDelta(d); }
                        @Override public void onTextDelta(String d) { if (progress != null) progress.onTextDelta(d); }
                        @Override public void onToolStart(ToolStep s) { if (progress != null) progress.onToolStart(s); }
                        @Override public void onToolEnd(ToolStep s) { if (progress != null) progress.onToolEnd(s); }
                        @Override public void onTurnComplete(TurnResult r) { if (progress != null) progress.onTurnComplete(r); }
                        @Override public void onTurnError(String m, boolean ab) { if (progress != null) progress.onTurnError(m, ab); }
                    });
            if (knowledgeService != null) knowledgeService.finish(audit, usage.get(), reply);
            return reply;
        } catch (RuntimeException ex) {
            if (knowledgeService != null) knowledgeService.finish(audit, usage.get(), null);
            throw ex;
        }
    }

    /**
     * 对话轮次进度文案（纯函数，可单测）：阶段 + 工具 + 已耗时 + 排队数 → "⏳ …" 文本。
     * @param phase QUEUE（排队等待执行）/ THINKING / GENERATING / TOOL，其它值按 THINKING 兜底
     * @param queuedAhead 前面排着的消息数；&lt;=0 表示拿不到队列位置，用合并文案
     */
    static String chatProgressText(String phase, String toolName, String toolDetail, long elapsedMs, int queuedAhead) {
        String elapsed = InstanceStatusService.fmt(elapsedMs);
        if ("QUEUE".equals(phase)) {
            return queuedAhead > 0 ? "⏳ 排队中（前面还有 " + queuedAhead + " 条）" : "⏳ 排队/执行中…";
        }
        if ("TOOL".equals(phase)) {
            String tool = toolName != null && !toolName.isBlank() ? toolName.strip() : "工具";
            String d = toolDetail == null ? "" : toolDetail.strip();
            String detail = d.isEmpty() ? "" : " · " + (d.length() > 60 ? d.substring(0, 60) + "…" : d);
            return "⏳ 正在执行 🔧 " + tool + detail + "（已 " + elapsed + "）";
        }
        if ("GENERATING".equals(phase)) return "⏳ 正在生成回复（已 " + elapsed + "）";
        return "⏳ 思考中（已 " + elapsed + "）";
    }

    /**
     * 对话区实时进度回写：把轮次阶段摘要节流（≥2 秒一次 save）写进 agent PENDING 行的 text 字段，
     * 前端 2.5s 轮询即可见"在做什么"；轮次结束后由 {@link #ask} 用最终回复覆盖（靠 status 区分进度/答案）。
     * 回调发生在 TerminalSession reader 线程上，写库失败静默——绝不影响对话主链。
     * 排队位置取实例<b>主会话</b>快照（11-05：对话区已并入主会话，与飞书消息同队列）。
     */
    private TurnListener chatProgressListener(com.lark.oapi.sample.ws.model.entity.SupplierJobChat a, Long instanceId) {
        return new TurnListener() {
            private final long sentAt = System.currentTimeMillis();
            private volatile long startAt = -1;      // <0 = 尚未开始执行（还在排队）
            private volatile String phase = "QUEUE";
            private volatile String toolName;
            private volatile String toolDetail;
            private volatile int queuedAhead = -1;
            private volatile long lastWrite;

            private void write(boolean force) {
                if (!"PENDING".equals(a.getStatus())) return;   // 已落终态（DONE/FAILED），进度不再覆盖
                long now = System.currentTimeMillis();
                if (!force && now - lastWrite < 2000) return;
                lastWrite = now;
                long elapsed = startAt >= 0 ? now - startAt : now - sentAt;
                String text = chatProgressText(phase, toolName, toolDetail, elapsed, queuedAhead);
                try {
                    if (!text.equals(a.getText())) { a.setText(text); chatRepo.save(a); }
                } catch (Exception ignore) { }
            }

            @Override public void onQueued() {
                TerminalSession ts = claudeCodeService.getSession(instanceId);
                // onQueued 时本条已登记 pendingQueue：快照条数 = 自己 + 前面排队的，加上正在执行的那轮 ≈ 前面还有 N 条
                if (ts != null) queuedAhead = ts.queuedSnapshot().size();
                Thread.ofVirtual().name("job-chat-queue-hint").start(() -> {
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
        };
    }

    /**
     * 工作台来源标识（11-05 起不再作为 lane 名）：作为实例主会话的 openId 传入——
     * 排队面板按 supplier-job- 前缀显示"工作台"标签，日志按 存档/知识模式/实例 区分来源。
     */
    static String supplierLane(SupplierJob job) {
        return "supplier-job-" + job.getId() + "-" + job.getKnowledgeMode() + "-" + job.getInstanceId();
    }
    private SupplierKnowledgeService.Pack chatKnowledge(SupplierJob job, String stage) {
        if (knowledgeService != null) return knowledgeService.chatContext(job, stage);
        if ("WIKI".equals(job.getKnowledgeMode())) throw new IllegalArgumentException("Wiki 服务不可用");
        return new SupplierKnowledgeService.Pack("TEXT", kbService.indexText(kbService.kbCode(job)), "", null, -1, List.of());
    }
    private SupplierKnowledgeService.Pack knowledge(SupplierJob job, String stage) {
        if (knowledgeService != null) return knowledgeService.context(job, stage);
        if ("WIKI".equals(job.getKnowledgeMode())) throw new IllegalArgumentException("Wiki 服务不可用，禁止退回纯文本");
        String body = "all".equals(stage) ? kbService.contextText(kbService.kbCode(job)) : kbService.contextText(kbService.kbCode(job), stage);
        return new SupplierKnowledgeService.Pack("TEXT", body, "", null, -1, List.of());
    }

    /** missingArtifacts（T3）：{artifact:nX} 引用了但上游尚无产物的节点 ID 列表——降级派发时透传给接口响应/页面提示 */
    private record Rendered(String prompt, SupplierKnowledgeService.Pack pack, List<String> missingArtifacts) {}
    String renderPrompt(String template, SupplierJob job, String extra, String stage) { return renderWithKnowledge(template, job, extra, stage).prompt(); }

    private Rendered renderWithKnowledge(String template, SupplierJob job, String extra, String stage) {
        if (template == null) template = "";
        template = template.replace("用 curl 真实调用", "用 Postman MCP 真实调用");
        var pack = knowledge(job, stage);
        String docs = pack.rendered();
        String skills = formatSkills(job.getSkillsJson());
        String out = template
                .replace("{supplierName}", nullSafe(job.getSupplierName()))
                .replace("{supplierId}", nullSafe(job.getSupplierCode()))
                .replace("{libraryPath}", nullSafe(job.getLibraryPath()))
                .replace("{docs}", docs)
                .replace("{skills}", skills)
                .replace("{extra}", extra != null && !extra.isBlank()
                        ? "\n\n== 用户的补充/纠正指示（优先遵循） ==\n" + extra : "");
        if (!template.contains("{extra}") && extra != null && !extra.isBlank()) out += "\n\n【本轮补充 / 驳回修改意见】\n" + extra;
        if (!template.contains("{skills}") && !skills.isBlank()) {
            out = out + "\n\n【本工作可用的 Skill】\n开工前先阅读下列 skill 目录中的 SKILL.md（及其引用的文件），任务范围内严格遵循 skill 的指导：\n" + skills;
        }
        // Every node needs the supplier context, including custom templates.
        if (!template.contains("{docs}")) {
            out = out + "\n\n" + docs;
        }
        // {artifact:nX} 引用其他节点工件。
        // T3（11-17-free-node-execution）：上游无产物不再抛"请先完成上游任务"阻塞乱序执行——渲染为显式声明
        // "（引用的 nX 尚无产物，本次未携带该上下文）"，绝不静默置空让模型误以为带了上下文；缺失清单随
        // Rendered.missingArtifacts 透传到接口响应与节点交付记录（页面提示）。
        Matcher m = Pattern.compile("\\{artifact:([\\w-]+)}").matcher(out);
        StringBuilder sb = new StringBuilder();
        List<String> missing = new java.util.ArrayList<>();
        while (m.find()) {
            String ref = m.group(1);
            String artifact = nodeRepo.findByJobIdAndNodeId(job.getId(), ref)
                    .map(SupplierJobNode::getArtifact).filter(a -> !a.isBlank())
                    .orElse("");
            if (artifact.isBlank()) {
                missing.add(ref);
                m.appendReplacement(sb, Matcher.quoteReplacement("（引用的 " + ref + " 尚无产物，本次未携带该上下文）"));
                continue;
            }
            if (artifact.length() > 120000) throw new IllegalArgumentException("上游产物超过 120000 字符，请拆分任务：" + ref);
            m.appendReplacement(sb, Matcher.quoteReplacement(artifact));
        }
        m.appendTail(sb);
        return new Rendered(sb + "\n\n" + referenceContext.load(job, false) + "\n\n" + ACTION_SPEC, pack, List.copyOf(missing));
    }

    /** R5/R6/R7 统一动作规范：Trellis 四段纪律 + 卡点协议 + Postman 实测协议（追加在所有 agent prompt 末尾） */
    static final java.util.regex.Pattern STANDBLOCK = java.util.regex.Pattern.compile("(?m)^\\s*【卡点】");

    /**
     * 围栏感知的卡点判定：生成提示词常把整段输出包在 Markdown 代码围栏（```text … ```）里，
     * 其中的说明/示例行（如 skill 模板自带的「   【卡点】/待拍板项的措辞要用户能直接读懂：…」）
     * 不是真的在向用户提问；只有围栏外以【卡点】开头的行才算卡点。
     * 逐行跟踪围栏开关：开始围栏为缩进 ≤3 列的 ≥3 个反引号/波浪号（反引号围栏的 info 串不含反引号，
     * 否则是行内代码而非围栏开始），结束围栏需同字符、长度不短于开始围栏且其后只有空白；
     * 未闭合围栏内的行都按围栏内处理。
     */
    static boolean hasStandblockOutsideFences(String text) {
        if (text == null) return false;
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        for (String line : text.split("\\r?\\n", -1)) {
            int indent = leadingIndentColumns(line);
            String trimmed = line.stripLeading();
            if (!inFence) {
                if (indent <= 3 && (trimmed.startsWith("```") || trimmed.startsWith("~~~"))) {
                    char ch = trimmed.charAt(0);
                    int run = 0;
                    while (run < trimmed.length() && trimmed.charAt(run) == ch) run++;
                    if (ch != '`' || trimmed.indexOf('`', run) < 0) {
                        inFence = true;
                        fenceChar = ch;
                        fenceLen = run;
                        continue;
                    }
                }
                if (STANDBLOCK.matcher(line).find()) return true;
            } else {
                int run = 0;
                while (run < trimmed.length() && trimmed.charAt(run) == fenceChar) run++;
                if (indent <= 3 && run >= fenceLen && trimmed.substring(run).isBlank()) {
                    inFence = false;
                    fenceChar = 0;
                    fenceLen = 0;
                }
            }
        }
        return false;
    }

    /** 前导缩进列数（空格=1，Tab 对齐到 4 的倍数）：围栏只认 0–3 列缩进，4+ 列是缩进代码块 */
    private static int leadingIndentColumns(String line) {
        int col = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') col++;
            else if (c == '\t') col += 4 - (col % 4);
            else break;
        }
        return col;
    }

    /**
     * 措辞纪律（2026-11-10 独立需求）：约束实例 agent 的<b>输出</b>用词。11-07 只清理了系统发出的
     * 话术，agent 的回复/代码注释/报告仍会从旧上下文（--resume 历史语料）带出"玩家"等游戏词。
     * 末句"不要沿用"是对抗 --resume 语料惯性的关键，不可删。
     * 注入点：ACTION_SPEC 尾部（覆盖全部节点执行）、{@link #buildAskMessage}（对话区，不走 ACTION_SPEC）、
     * askNode 重写指令尾部、generateCodegenPrompt 元指令尾部、{@link #buildCodegenPrompt} 头部
     * （生成的开发提示词自带纪律，实例长会话继承）、E2EOrchestrator 成员派发指令尾部（独立拼装，同包静态引用本常量）。
     */
    static final String WORDING_RULE = "\n> 措辞纪律：本系统及你的所有输出（回复、报告、代码注释、提交信息、文档）不得使用\"玩家/开一局/通关/存档\"等游戏词，指代下达任务的人一律用\"用户\"，工作产物描述用\"工作/执行路径/已完成\"。历史上下文里若出现这些词，理解为用户即可，不要沿用。\n";

    /**
     * 纯函数便于单测：剥离文本中的全部措辞纪律句。
     * 豁免原因：WORDING_RULE 作为禁词清单，必须原样引用禁词"玩家"本身才能告诉 agent 哪个词禁用，
     * 因此它是唯一允许含"玩家"的文本；禁词回归断言应先剥离纪律句，再检查其余部分无"裸用"。
     */
    static String stripWordingRule(String text) {
        return text == null ? null : text.replace(WORDING_RULE, "");
    }

    static final String ACTION_SPEC = """
            【执行动作规范 · Trellis 纪律（与前文要求冲突时，以本节为准）】
            1. Before-dev：开工前先输出「## Before-dev」，列出将阅读的知识库文件路径与将依据的 skill 要点，禁止跳过直接动手。
            2. Implement：完成主体任务（按前文要求）。引用依据时标注来源（知识库文件/URL+定位）。
            3. Check：输出「## Check」，对照前文任务要求逐条自查（覆盖度/是否臆造/遗漏项），用表格。
            4. Finish：最终产物放「## Finish」段，工作台将把它存为节点工件。
            5. 卡点协议（最高优先级）：只要因缺少关键信息（接口凭证/账号、环境地址、互相矛盾的选项）导致无法真实执行，
               必须提问等待，禁止默默「列清单并跳过」草草收尾——即使上文或前文任务要求这么说过，也以本节为准。
               做法：在输出中另起一行、以【卡点】开头写清需要用户提供的材料和具体问法（可给 A/B/C 选项），然后结束本轮；
               问题会转给用户，答复将以「【卡点答复】」消息送达本会话，收到后继续未完成的工作。
               注意：【卡点】必须是此刻真正在向用户提出的问题；转述规则、举例说明时不要使用该标记行。
            6. 接口实测协议（凡真实调用供应商 HTTP 接口）：走 Postman 合规通道——**首选本机 Postman CLI**
               （postman collection run <collection.json> -e <env.json>，已装已登录，勿加 --silent）；仅当你的工具清单中真实存在 Postman MCP 工具时可用 MCP 替代，**不要为寻找 MCP 浪费步骤，自由 curl 不算合规实测**。
               a) 先把待测接口整理成 Postman Collection（v2.1 JSON，命名 <供应商代码>-<yyyyMMdd>，含环境变量/鉴权配置）；
               b) 经 CLI（或可用的 MCP）发送请求、采集真实响应；c) 工件中附 Collection 定义与逐接口"文档 vs 实际"差异对比。
               官方 runCollection/CLI 默认只返回测试摘要。每个请求须配置以下 Tests 脚本，让执行输出携带真实请求/响应的结构化证据行（禁止用静态假数据替换）：
               pm.test("SUPPLIER_EVIDENCE:" + JSON.stringify({request:{name:pm.info.requestName,method:pm.request.method,url:pm.variables.replaceIn(pm.request.url.toString()),body:pm.request.body ? pm.variables.replaceIn(pm.request.body.toString()) : ""},response:{code:pm.response.code,body:pm.response.text()}}), function(){ pm.expect(pm.response.code).to.be.within(100,599); });
               证据必须由实际响应生成，报告正文不能替代执行输出中的真实响应。响应过大时拆分请求范围，不要省略正文后宣称已完整取证。
               Postman 插件不可用时输出【卡点】，配置可用插件后重试；自由 curl 不算合规实测产物。"""
            + WORDING_RULE;   // 尾部拼接措辞纪律：本常量随 renderWithKnowledge 追加到所有 agent 节点，一处覆盖全部节点执行

    /** skill 目录列表 → prompt 段落（空配置返回空串） */
    private String formatSkills(String skillsJson) {
        try {
            JsonArray arr = JsonParser.parseString(skillsJson != null ? skillsJson : "[]").getAsJsonArray();
            if (arr.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            int i = 1;
            for (JsonElement el : arr) {
                String path = el.isJsonPrimitive() ? el.getAsString()
                        : (el.isJsonObject() && el.getAsJsonObject().has("value")
                            ? el.getAsJsonObject().get("value").getAsString() : "");
                if (!path.isBlank()) sb.append(i++).append(". ").append(path.trim()).append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static JsonArray parseNodes(String nodesJson) {
        try {
            return JsonParser.parseString(nodesJson != null ? nodesJson : "[]").getAsJsonArray();
        } catch (Exception e) {
            return new JsonArray();
        }
    }

    private static String str(JsonObject o, String key, String def) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : def;
    }

    private static String nullSafe(String s) { return s != null ? s : ""; }

    private static String firstNonBlankStr(String... vals) {
        for (String v : vals) if (v != null && !v.isBlank()) return v;
        return "";
    }

    /** 节点执行不需要 UI 流式（前端轮询节点状态），收结果即可 */
    private static class NoopListener implements TurnListener {
        public void onTurnStart() {}
        public void onThinkingDelta(String delta) {}
        public void onTextDelta(String delta) {}
        public void onToolStart(ToolStep step) {}
        public void onToolEnd(ToolStep step) {}
        public void onTurnComplete(TurnResult result) {}
        public void onTurnError(String message, boolean aborted) {}
    }
}
