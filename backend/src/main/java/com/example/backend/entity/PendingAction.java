package com.example.backend.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * AI 写操作两阶段确认提案实体：
 * LLM 工具绝不直接篡改 Task/Project 表，而是创建 PENDING 提案，经用户显式确认后才真正落库。
 */
@Entity
public class PendingAction {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 动作类型：CREATE_TASK / UPDATE_TASK / COMPLETE_TASK / TRASH_TASK / UPDATE_PROJECT / TRASH_PROJECT
    @Column(nullable = false, length = 40)
    private String actionType;

    // 目标实体 ID（新建任务时为 null）
    private Long targetId;

    // 人类可读的一句话变更摘要
    @Column(nullable = false, length = 500)
    private String summary;

    // 修改前快照 JSON
    @Column(columnDefinition = "TEXT")
    private String beforeJson;

    // 修改后预览 JSON
    @Column(columnDefinition = "TEXT")
    private String afterJson;

    // 实际执行所需参数 JSON
    @Column(columnDefinition = "TEXT")
    private String payloadJson;

    // 状态：PENDING / CONFIRMED / REJECTED / EXPIRED
    @Column(nullable = false, length = 24)
    private String status = "PENDING";

    @Column(nullable = false)
    private LocalDateTime expiresAt;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    private LocalDateTime resolvedAt;

    public PendingAction() {
    }

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        if (this.expiresAt == null) {
            this.expiresAt = this.createdAt.plusMinutes(15);
        }
        if (this.status == null || this.status.isBlank()) {
            this.status = "PENDING";
        }
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getActionType() {
        return actionType;
    }

    public void setActionType(String actionType) {
        this.actionType = actionType;
    }

    public Long getTargetId() {
        return targetId;
    }

    public void setTargetId(Long targetId) {
        this.targetId = targetId;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getBeforeJson() {
        return beforeJson;
    }

    public void setBeforeJson(String beforeJson) {
        this.beforeJson = beforeJson;
    }

    public String getAfterJson() {
        return afterJson;
    }

    public void setAfterJson(String afterJson) {
        this.afterJson = afterJson;
    }

    public String getPayloadJson() {
        return payloadJson;
    }

    public void setPayloadJson(String payloadJson) {
        this.payloadJson = payloadJson;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(LocalDateTime expiresAt) {
        this.expiresAt = expiresAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(LocalDateTime resolvedAt) {
        this.resolvedAt = resolvedAt;
    }
}
