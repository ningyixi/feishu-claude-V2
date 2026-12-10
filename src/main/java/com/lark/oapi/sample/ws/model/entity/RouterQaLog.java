package com.lark.oapi.sample.ws.model.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * Router 问答流水（12-10）：记录"谁问了什么、Router 答了什么、转给了哪个实例"。
 * 三条渠道都在 {@link RouterDispatchService#answer} 这个唯一收口落一行：
 * channel = dm（私聊轮询）| group（群里 @yixi）| simulation（页面模拟）。
 * 独立表 router_qa_log，Router 页只读展示；写入失败绝不影响代答本身。
 */
@Entity
@Table(name = "router_qa_log", indexes = @Index(name = "idx_router_qa_created", columnList = "created_at"))
public class RouterQaLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** dm | group | simulation */
    @Column(nullable = false, length = 16)
    private String channel = "dm";

    @Column(name = "router_id")
    private Long routerId;

    /** 提问者标识：open_id，或页面模拟时为 self */
    @Column(name = "sender", length = 96, nullable = false)
    private String sender = "";

    @Lob
    @Column(length = 2147483647, nullable = false)
    private String question = "";

    @Lob
    @Column(length = 2147483647, nullable = false)
    private String answer = "";

    /** 实际作答/转发目标实例名；未转发时 Router 自身 */
    @Column(name = "target_name", length = 160, nullable = false)
    private String targetName = "";

    /** true=给出了实质回答；false=被拦截/实例不可用/无回复 */
    @Column(nullable = false)
    private boolean answered = true;

    /** 送达失败原因（答案已生成但 lark-cli 发送最终失败时写入；String 列存量行 NULL 安全） */
    @Column(name = "send_error", length = 1000, nullable = false)
    private String sendError = "";

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() { if (createdAt == null) createdAt = LocalDateTime.now(); }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getChannel() { return channel; }
    public void setChannel(String channel) { this.channel = channel; }
    public Long getRouterId() { return routerId; }
    public void setRouterId(Long routerId) { this.routerId = routerId; }
    public String getSender() { return sender; }
    public void setSender(String sender) { this.sender = sender; }
    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
    public String getTargetName() { return targetName; }
    public void setTargetName(String targetName) { this.targetName = targetName; }
    public boolean isAnswered() { return answered; }
    public void setAnswered(boolean answered) { this.answered = answered; }
    public String getSendError() { return sendError == null ? "" : sendError; }
    public void setSendError(String sendError) { this.sendError = sendError; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
