package com.example.backend.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 管家跨端统一对话消息实体（Web 与微信共享同一对话上下文）。
 */
@Entity
public class ChatMessage {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 角色：USER / ASSISTANT / SYSTEM
    @Column(nullable = false, length = 32)
    private String role;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String content;

    // 来源通道：WEB / WECHAT
    @Column(nullable = false, length = 32)
    private String channel = "WEB";

    // 可选关联的待确认提案 ID
    private Long pendingActionId;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    public ChatMessage() {
    }

    public ChatMessage(String role, String content, String channel, Long pendingActionId) {
        this.role = role;
        this.content = content;
        this.channel = (channel == null || channel.isBlank()) ? "WEB" : channel;
        this.pendingActionId = pendingActionId;
        this.createdAt = LocalDateTime.now(SHANGHAI);
    }

    @PrePersist
    void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = LocalDateTime.now(SHANGHAI);
        }
        if (this.channel == null || this.channel.isBlank()) {
            this.channel = "WEB";
        }
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public Long getPendingActionId() {
        return pendingActionId;
    }

    public void setPendingActionId(Long pendingActionId) {
        this.pendingActionId = pendingActionId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
