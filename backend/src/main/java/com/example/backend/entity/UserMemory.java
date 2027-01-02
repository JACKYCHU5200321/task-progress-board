package com.example.backend.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 用户长期记忆与显式偏好实体（供管家在对话与日程建议中持续复用）。
 */
@Entity
public class UserMemory {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 分类：HABIT / PREFERENCE / SCHEDULE / GENERAL
    @Column(nullable = false, length = 32)
    private String category = "GENERAL";

    @Column(nullable = false, length = 1000)
    private String content;

    // 来源：USER_CHAT / MANUAL
    @Column(nullable = false, length = 32)
    private String source = "MANUAL";

    @Column(nullable = false)
    private LocalDateTime createdAt;

    @Column(nullable = false)
    private LocalDateTime updatedAt;

    public UserMemory() {
    }

    public UserMemory(String category, String content, String source) {
        this.category = (category == null || category.isBlank()) ? "GENERAL" : category;
        this.content = content;
        this.source = (source == null || source.isBlank()) ? "MANUAL" : source;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        if (this.updatedAt == null) {
            this.updatedAt = now;
        }
        if (this.category == null || this.category.isBlank()) {
            this.category = "GENERAL";
        }
        if (this.source == null || this.source.isBlank()) {
            this.source = "MANUAL";
        }
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = LocalDateTime.now(SHANGHAI);
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
