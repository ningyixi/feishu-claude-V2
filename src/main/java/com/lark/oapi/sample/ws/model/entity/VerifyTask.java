package com.lark.oapi.sample.ws.model.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * verify 工作池任务（12-23-verify-verify-pool）：侧边栏「verify」模块的独立实体。
 * <p>
 * 两个池子共用本表：{@link #kind} = GEN（生成池子：调用本机 antcli 只读查询生产接口）
 * 或 TEST（测试池子：按固定 SOP 本地启动 SupplierV2 并端到端验证）。
 * 任务由 {@code VerifyTaskService} 在绑定实例的独立 lane 中执行，按实例串行排队、不同实例并行。
 * <p>
 * 列规范：大字段 @Lob 必须显式 length=2147483647（MySQL 否则可能落成 TINYTEXT）；
 * 数值列用包装类型并在 getter 归一，避免 ddl-auto:update 给存量行加列后 NULL 装载崩溃。
 */
@Entity
@Table(name = "verify_task")
public class VerifyTask {

    public static final String KIND_GEN = "GEN";
    public static final String KIND_TEST = "TEST";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 池子类型：GEN | TEST */
    @Column(nullable = false, length = 10)
    private String kind = KIND_GEN;

    @Column(length = 500)
    private String title = "";

    /** 用户需求原文（大字段） */
    @Lob
    @Column(length = 2147483647, name = "requirement")
    private String requirement = "";

    @Column(name = "instance_id")
    private Long instanceId;

    /** PENDING | RUNNING | DONE | FAILED */
    @Column(nullable = false, length = 20)
    private String status = STATUS_PENDING;

    /** 最终回复文本；失败时为可读失败原因（大字段） */
    @Lob
    @Column(length = 2147483647, name = "result")
    private String result = "";

    /** 工具调用摘要 JSON 数组：[{name, detail, status, elapsedMs}]（大字段） */
    @Lob
    @Column(length = 2147483647, name = "tools_json")
    private String toolsJson = "[]";

    /** 执行耗时（毫秒），包装类型 + getter 归一 */
    @Column(name = "elapsed_ms")
    private Long elapsedMs = 0L;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (status == null || status.isBlank()) status = STATUS_PENDING;
    }

    public VerifyTask() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getKind() { return kind == null ? "" : kind; }
    public void setKind(String kind) { this.kind = kind; }

    public String getTitle() { return title == null ? "" : title; }
    public void setTitle(String title) { this.title = title; }

    public String getRequirement() { return requirement == null ? "" : requirement; }
    public void setRequirement(String requirement) { this.requirement = requirement; }

    public Long getInstanceId() { return instanceId; }
    public void setInstanceId(Long instanceId) { this.instanceId = instanceId; }

    public String getStatus() { return status == null ? "" : status; }
    public void setStatus(String status) { this.status = status; }

    public String getResult() { return result == null ? "" : result; }
    public void setResult(String result) { this.result = result; }

    public String getToolsJson() { return toolsJson == null ? "[]" : toolsJson; }
    public void setToolsJson(String toolsJson) { this.toolsJson = toolsJson; }

    public long getElapsedMs() { return elapsedMs == null ? 0L : elapsedMs; }
    public void setElapsedMs(long elapsedMs) { this.elapsedMs = elapsedMs; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getStartedAt() { return startedAt; }
    public void setStartedAt(LocalDateTime startedAt) { this.startedAt = startedAt; }

    public LocalDateTime getFinishedAt() { return finishedAt; }
    public void setFinishedAt(LocalDateTime finishedAt) { this.finishedAt = finishedAt; }
}
