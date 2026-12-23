package com.lark.oapi.sample.ws.model.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * 临时需求任务（11-17-adhoc-requirement-module）——侧边栏「临时需求」模块的独立实体。
 * <p>
 * 与供应商工作台（{@link SupplierJob}）和接口建档（quick 标记的 SupplierJob）<b>完全解耦</b>：
 * 独立表 ad_hoc_task，不写 supplier_job* 任何表、不启动 Flowable、无节点/工件/实测证据。
 * 生命周期 = 两段流水线（来源入库解析 INGEST → 编译 LLM Wiki WIKI）→ READY 对话待命；
 * {@link #error} 非空表示停在 {@link #status} 记录的段上失败（可「重试本段」）。
 * <p>
 * 卡点待确认（11-17-adhoc-blocker-notify）：{@link #pendingQuestion} 非空 = agent 停下来等人拍板，
 * 页面据此渲染常驻「待你确认」卡；{@link #notifiedAt}/{@link #notifyError} 记录同一时刻的飞书私聊
 * 推送结果（推送只是提醒，卡才是权威事实源，失败必须可见）。
 * <p>
 * 底座复用（不算耦合）：知识库条目落在 {@code supplier_kb_entry}（kbCode = "adhoc-&lt;id&gt;" 专属命名空间，
 * 经 SupplierKbService 管线）；Wiki 版本行落在 {@code supplier_wiki_revision}（同 kbCode，经
 * SupplierWikiService.build）；对话走 ClaudeCodeService.chat = 绑定实例主会话（与飞书同 session）。
 */
@Entity
@Table(name = "ad_hoc_task")
public class AdHocTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 任务名（表单必填项，展示用） */
    @Column(nullable = false)
    private String name = "";

    /** 关联文档来源，多行原文（每行一条：http(s) 链接 / .pdf/.html/.htm/.md/.markdown/.txt 本地路径） */
    @Lob
    @Column(length = 2147483647, name = "doc_sources")
    private String docSources = "";

    /** 知识库专属命名空间："adhoc-&lt;id&gt;"——保证不与其他任务共库，删除时可安全整库清理 */
    @Column(name = "kb_code", nullable = false)
    private String kbCode = "";

    @Column(name = "instance_id")
    private Long instanceId;

    /**
     * 任务状态（11-24-adhoc-manual-stages 手动模式）：
     * DRAFT（草稿：创建后的静止态，材料登记/解析、Wiki 编译全部由用户显式发起）
     * | WIKI（用户点了「编译 LLM Wiki」，编译推进中；配合 error 表达编译失败）
     * | READY（对话待命：至少成功编译过一版 Wiki）。
     * INGEST 为历史遗留段（旧自动流水线创建的任务），新流程不再进入；存量行不被改写。
     */
    @Column(nullable = false, length = 20)
    private String status = "DRAFT";

    /** 最近一次观察到的 Wiki 版本状态（EMPTY/BUILDING/READY/FAILED），列表页轻量展示用 */
    @Column(name = "wiki_status", length = 20)
    private String wikiStatus = "EMPTY";

    /** 当段失败原因；空串 = 未失败（RUNNING/READY） */
    @Column(length = 4000)
    private String error = "";

    /**
     * 待用户确认的卡点问题原文（11-17-adhoc-blocker-notify 决策 3）；空串 = 当前没有待确认事项。
     * <p>
     * 来源有二：①对话轮次终局文本命中 {@code 【卡点】}（{@link AdHocService#ask}）；
     * ②Wiki 编译产物里检出 {@code 【卡点】}（决策 5，该段不得置 READY）。
     * <b>页面上的待确认卡是权威事实源</b>：用户在对话框回一句即视为答复 → 清空本列、卡片收起、
     * 同一主会话自然续跑（不新建 lane、不 steer、不打断）。
     */
    @Lob
    @Column(length = 2147483647, name = "pending_question")
    private String pendingQuestion = "";

    /** 最近一次卡点飞书私聊推送成功的时间；null = 从未推送成功（配合 {@link #notifyError} 判定） */
    @Column(name = "notified_at")
    private LocalDateTime notifiedAt;

    /**
     * 卡点飞书推送失败原因（决策 4：失败必须可见）；空串 = 无失败。
     * 例："飞书实例未连接"、"该实例尚未绑定飞书私聊用户"、"飞书发送失败 code=…"。
     * 推送失败绝不影响页面待确认卡（卡才是权威事实源），只是卡片上会明示"飞书通知失败：&lt;原因&gt;"。
     */
    @Column(name = "notify_error", length = 1000)
    private String notifyError = "";

    /**
     * 创建/执行时选择的「URL 按同站点递归抓取」标记（11-24-adhoc-site-crawl SC1 →
     * 11-24-adhoc-manual-stages 语义变更）：手动模式下 BFS 整站递归的决定<b>挪到点「解析 / 抓取所选材料」时</b>，
     * 本列<b>保留为解析动作的默认勾选值</b>（明确决定，非幽灵开关）——理由：①零迁移风险，存量行
     * （含现网 id=2/4）语义不被改写；②用户建任务时勾过"整站"，之后每次解析还要再勾一次是重复劳动，
     * 作为默认值 + 执行时可改，两个语义都诚实。新建任务缺省 false=单页。
     */
    @Column(name = "site_crawl")
    private Boolean siteCrawl;

    /**
     * 「本版缺 N 项材料」永久记录（11-24-adhoc-manual-stages MS8.4）：用户显式勾选"跳过失败项编译"时写入
     * JSON {@code {"revision":<版本行id>,"count":N,"titles":[…]}}——Wiki 版本 meta 级的诚实账本，
     * 页面横幅与对话注入头据此 permanent 展示"该版本缺 N 项材料"。下一次<b>完整</b>编译（无跳过）清空。
     * 空串 = 当前没有跳过账。
     */
    @Lob
    @Column(length = 2147483647, name = "wiki_missing")
    private String wikiMissing = "";

    /**
     * 最近一个"因编译产物含【卡点】而被拒绝"的 Wiki 版本行 id（决策 5 的续跑锚点）。
     * <p>
     * 为什么需要它：Wiki 段检出卡点后本段置 FAILED，用户答复 → 点「重试本段」→ 若仍拿同一版 READY 产物
     * 判定，就会永远再次拒绝、续跑变成死路。记下被拒版本后，重试时对这一版触发<b>重新编译</b>
     * （{@code SupplierWikiService.build} 每次都产生新版本行），新一版仍含卡点才再次停下。
     */
    @Column(name = "blocked_revision")
    private Long blockedRevision;

    /**
     * 12-02-story：meegle 登录卡点时积压的待发进展评论（JSON 数组 [{"at":…,"content":…}]，数组序即时序）。
     * 任一轮发送成功时按时序一并补发并清空；重启不丢（评论是对协作方的承诺）。
     */
    @Lob
    @Column(length = 2147483647, name = "pending_story_comments")
    private String pendingStoryComments = "";

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /**
     * 该任务最近一次已知的 Claude Code session id（12-23-adhoc-archive）：每轮对话结束回写，
     * 归档时作为存档 session id 供「读取存档」恢复。可空列（存量行 NULL → getter 归一空串）。
     */
    @Column(name = "session_id", length = 64)
    private String sessionId = "";

    /**
     * 是否已归档。用包装类型：ddl-auto=update 给存量行加列后值为 NULL，primitive 装载会崩
     * （见 database-guidelines.md 12-09 事故）；getter 归一 Boolean.TRUE.equals（NULL = 未归档）。
     */
    @Column(name = "archived")
    private Boolean archived = false;

    /** 归档时间 */
    @Column(name = "archived_at")
    private LocalDateTime archivedAt;

    /** 归档时使用的实例 id 快照 */
    @Column(name = "archived_instance_id")
    private Long archivedInstanceId;

    /** 归档时实例名称快照 */
    @Column(name = "archived_instance_name", length = 255)
    private String archivedInstanceName = "";

    /** 归档时实例工作目录快照（展示/排障；磁盘恢复校验以所选实例当前目录为准） */
    @Column(name = "archived_session_dir", length = 512)
    private String archivedSessionDir = "";

    @PrePersist
    void onCreate() { createdAt = updatedAt = LocalDateTime.now(); }

    @PreUpdate
    void onUpdate() { updatedAt = LocalDateTime.now(); }

    public AdHocTask() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    /** 空值归一：存量行 NULL 按空串（ddl-auto=update 加列语义） */
    public String getDocSources() { return docSources == null ? "" : docSources; }
    public void setDocSources(String docSources) { this.docSources = docSources; }

    public String getKbCode() { return kbCode; }
    public void setKbCode(String kbCode) { this.kbCode = kbCode; }

    public Long getInstanceId() { return instanceId; }
    public void setInstanceId(Long instanceId) { this.instanceId = instanceId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getWikiStatus() { return wikiStatus == null ? "EMPTY" : wikiStatus; }
    public void setWikiStatus(String wikiStatus) { this.wikiStatus = wikiStatus; }

    public String getError() { return error == null ? "" : error; }
    public void setError(String error) { this.error = error; }

    /** 空值归一：存量行 NULL 按空串（ddl-auto=update 加列语义） */
    public String getPendingQuestion() { return pendingQuestion == null ? "" : pendingQuestion; }
    public void setPendingQuestion(String pendingQuestion) { this.pendingQuestion = pendingQuestion; }

    public LocalDateTime getNotifiedAt() { return notifiedAt; }
    public void setNotifiedAt(LocalDateTime notifiedAt) { this.notifiedAt = notifiedAt; }

    public String getNotifyError() { return notifyError == null ? "" : notifyError; }
    public void setNotifyError(String notifyError) { this.notifyError = notifyError; }

    public Long getBlockedRevision() { return blockedRevision; }
    public void setBlockedRevision(Long blockedRevision) { this.blockedRevision = blockedRevision; }

    public String getPendingStoryComments() { return pendingStoryComments == null ? "" : pendingStoryComments; }
    public void setPendingStoryComments(String pendingStoryComments) { this.pendingStoryComments = pendingStoryComments; }

    /** 空值归一：存量行 NULL 按空串（ddl-auto=update 加列语义） */
    public String getWikiMissing() { return wikiMissing == null ? "" : wikiMissing; }
    public void setWikiMissing(String wikiMissing) { this.wikiMissing = wikiMissing; }

    /** 空值归一：存量行 NULL 按 false（ddl-auto=update 加列语义）——老任务保持单页抓取（AC2） */
    public boolean isSiteCrawl() { return siteCrawl != null && siteCrawl; }
    public void setSiteCrawl(boolean siteCrawl) { this.siteCrawl = siteCrawl; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    /** 空值归一：存量行 NULL 按空串（ddl-auto=update 加列语义） */
    public String getSessionId() { return sessionId == null ? "" : sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }

    /** 空值归一：存量行 archived 为 NULL 按未归档（ddl-auto=update 加列语义） */
    public boolean isArchived() { return Boolean.TRUE.equals(archived); }
    public void setArchived(boolean archived) { this.archived = archived; }

    public LocalDateTime getArchivedAt() { return archivedAt; }
    public void setArchivedAt(LocalDateTime archivedAt) { this.archivedAt = archivedAt; }

    public Long getArchivedInstanceId() { return archivedInstanceId; }
    public void setArchivedInstanceId(Long archivedInstanceId) { this.archivedInstanceId = archivedInstanceId; }

    /** 空值归一：存量行 NULL 按空串 */
    public String getArchivedInstanceName() { return archivedInstanceName == null ? "" : archivedInstanceName; }
    public void setArchivedInstanceName(String archivedInstanceName) { this.archivedInstanceName = archivedInstanceName; }

    /** 空值归一：存量行 NULL 按空串 */
    public String getArchivedSessionDir() { return archivedSessionDir == null ? "" : archivedSessionDir; }
    public void setArchivedSessionDir(String archivedSessionDir) { this.archivedSessionDir = archivedSessionDir; }
}
