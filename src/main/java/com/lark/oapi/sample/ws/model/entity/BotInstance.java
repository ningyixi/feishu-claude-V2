package com.lark.oapi.sample.ws.model.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "bot_instance")
public class BotInstance {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name = "";

    @Column(name = "feishu_app_id")
    private String feishuAppId = "";

    @Column(name = "feishu_app_secret")
    private String feishuAppSecret = "";

    @Column(name = "authorized_open_id")
    private String authorizedOpenId = "";

    @Column(name = "shell_working_dir")
    private String shellWorkingDir = "";

    @Column(name = "claude_working_dir")
    private String claudeWorkingDir = "";

    @Column(name = "claude_model")
    private String claudeModel = "";

    private boolean enabled = true;

    /**
     * 沙箱档位（见 SandboxPolicy）：0=🔓全权限(bypassPermissions,默认) | 1=🛡宽松策略沙箱 | 2=🔒严格策略沙箱。
     * 实例被数字员工绑定时自动切到 2，解绑自动回 0（仅 0↔2 自动切换，手动设置的 1 不动）。
     * <p>
     * 用包装类型：ddl-auto=update 给已有数据的表加列时存量行为 NULL，
     * 原始 int 会让 Hibernate 装载旧行直接崩（"Can not set int field to null value"）；getter 归一为 0。
     */
    @Column(name = "sandbox_level")
    private Integer sandboxLevel = 0;

    /**
     * 主会话最新 sessionID 持久化（②b）— claude CLI --resume 会派生新 sessionID（init 事件），
     * 所以每轮 init 都由监听器落库"最新"值；Java 应用重启后 getOrCreate 用它 --resume 接回上下文。
     * getter 归一空串：ddl-auto=update 给存量行加列后为 NULL。
     */
    @Column(name = "last_claude_session_id", length = 64)
    private String lastClaudeSessionId = "";

    /** lastClaudeSessionId 对应的工作目录 — 重启续接仅当与本次 workingDir 一致（配置变更拒绝跨目录 resume） */
    @Column(name = "last_claude_session_dir", length = 512)
    private String lastClaudeSessionDir = "";

    /**
     * 当前该实例主会话归属的临时需求 id（12-23-adhoc-archive）：创建新任务 / 读取存档成功时更新；
     * 用于阻止同实例其它未归档任务误用新会话（避免跨需求串上下文）。可空列，getter 不归一为 0L：
     * null 表示尚未绑定任何临时需求（兼容存量行）。
     */
    @Column(name = "active_adhoc_task_id")
    private Long activeAdHocTaskId;

    /**
     * 绑定的 LLM Wiki kbCode 逗号清单（12-08-llm-wiki）：实例对话时按此注入知识库指针块。
     * 存 kbCode 非档案 id——kbCode 是 Wiki 的稳定自然键（重编译不改）。getter 归一空串。
     */
    @Column(name = "wiki_codes", length = 2000)
    private String wikiCodes = "";

    /**
     * Router 模式（12-09-router）：该行是「公共 AI 入口」机器人，由 /api/router 页面独管，
     * 不出现在实例管理列表。触发语义（12-09 用户定稿）：群里有人 @yixi → 代答；
     * 别人私聊 yixi 且正文以 "/ai" 开头 → 代答（RouterDmPoller 以用户身份轮询发现）。
     * 代答一律以 yixi 账号发送（lark-cli user 身份），结尾缀"（ai自动回复）"。
     * 用 Boolean 非 boolean：ddl-auto 给存量行加列后值为 NULL，primitive 装载会抛
     * "Can not set boolean field to null"→属性写回失败→Spring 上下文关闭→启动 1 秒后优雅退出
     * （12-09 现网事故）。getter 归一，业务代码只见 boolean。
     */
    @Column(name = "router_mode")
    private Boolean routerMode = false;

    /** yixi 本人的 open_id（ou_…）：群消息 @ 到他、或私聊他带 /ai，都由 Router 代答 */
    @Column(name = "router_owner_open_id", length = 64)
    private String routerOwnerOpenId = "";

    /**
     * 允许「@所有人 也代答」的群白名单（oc_… 逗号分隔，12-09 用户需求）：
     * 大群 @所有人 默认绝不自动回（防轰炸）；只有列在这里的会话，@all 才触发代答。
     */
    @Column(name = "router_all_chat_ids", length = 2000)
    private String routerAllChatIds = "";

    /** Router 管理员开放的目标实例与别名。存量行的 NULL 表示尚未开放任何目标。 */
    @Column(name = "router_targets", length = 4000)
    private String routerTargets;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() { createdAt = updatedAt = LocalDateTime.now(); }

    @PreUpdate
    void onUpdate() { updatedAt = LocalDateTime.now(); }

    public BotInstance() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getFeishuAppId() { return feishuAppId; }
    public void setFeishuAppId(String feishuAppId) { this.feishuAppId = feishuAppId; }

    public String getFeishuAppSecret() { return feishuAppSecret; }
    public void setFeishuAppSecret(String feishuAppSecret) { this.feishuAppSecret = feishuAppSecret; }

    public String getAuthorizedOpenId() { return authorizedOpenId; }
    public void setAuthorizedOpenId(String authorizedOpenId) { this.authorizedOpenId = authorizedOpenId; }

    public String getShellWorkingDir() { return shellWorkingDir; }
    public void setShellWorkingDir(String shellWorkingDir) { this.shellWorkingDir = shellWorkingDir; }

    public String getClaudeWorkingDir() { return claudeWorkingDir; }
    public void setClaudeWorkingDir(String claudeWorkingDir) { this.claudeWorkingDir = claudeWorkingDir; }

    public String getClaudeModel() { return claudeModel; }
    public void setClaudeModel(String claudeModel) { this.claudeModel = claudeModel; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    /** 空值归一：存量行 sandbox_level 为 NULL 时按 0（全权限，与升级前行为一致） */
    public int getSandboxLevel() { return sandboxLevel != null ? sandboxLevel : 0; }
    public void setSandboxLevel(int sandboxLevel) { this.sandboxLevel = sandboxLevel; }

    /** 空值归一：存量行 last_claude_session_id/dir 为 NULL 时按空串 */
    public String getLastClaudeSessionId() { return lastClaudeSessionId != null ? lastClaudeSessionId : ""; }
    public void setLastClaudeSessionId(String lastClaudeSessionId) { this.lastClaudeSessionId = lastClaudeSessionId; }
    public String getLastClaudeSessionDir() { return lastClaudeSessionDir != null ? lastClaudeSessionDir : ""; }
    public void setLastClaudeSessionDir(String lastClaudeSessionDir) { this.lastClaudeSessionDir = lastClaudeSessionDir; }

    public Long getActiveAdHocTaskId() { return activeAdHocTaskId; }
    public void setActiveAdHocTaskId(Long activeAdHocTaskId) { this.activeAdHocTaskId = activeAdHocTaskId; }

    public String getWikiCodes() { return wikiCodes == null ? "" : wikiCodes; }
    public void setWikiCodes(String wikiCodes) { this.wikiCodes = wikiCodes; }

    public boolean isRouterMode() { return Boolean.TRUE.equals(routerMode); }
    public void setRouterMode(boolean routerMode) { this.routerMode = routerMode; }

    public String getRouterOwnerOpenId() { return routerOwnerOpenId == null ? "" : routerOwnerOpenId; }
    public void setRouterOwnerOpenId(String routerOwnerOpenId) { this.routerOwnerOpenId = routerOwnerOpenId; }

    public String getRouterAllChatIds() { return routerAllChatIds == null ? "" : routerAllChatIds; }
    public void setRouterAllChatIds(String routerAllChatIds) { this.routerAllChatIds = routerAllChatIds; }

    public String getRouterTargets() { return routerTargets == null ? "" : routerTargets; }
    public void setRouterTargets(String routerTargets) { this.routerTargets = routerTargets; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
}
