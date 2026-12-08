package com.example.backend.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

/**
 * 任务实体（Entity）：对应数据库里的 task 表。
 * 每个任务属于某一个项目（多对一关系 Many-to-One）。
 */
@Entity
public class Task {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String title;   // 任务标题

    @Column(length = 2000)
    private String description; // 任务备注详情

    private String status;  // 任务状态：TODO / IN_PROGRESS / DONE

    // 截止时间（存成字符串 "yyyy-MM-dd'T'HH:mm"，与前端 datetime-local 输入格式一致）
    // 这里用 String 是为了简单，日期计算都放在前端做；进阶时可以换成 LocalDateTime
    private String dueDate;

    // 微信定时提醒时间（"yyyy-MM-dd'T'HH:mm"）
    private String wechatRemindAt;

    // 云端调度任务 ID（Upstash QStash 返回的 messageId，用于取消或更新预约）
    private String wechatScheduleId;

    /**
     * 微信提醒状态枚举值：
     * - NONE: 未设置提醒
     * - SCHEDULED: 已成功提交至 QStash 云端队列（含直接投递与 Cloudflare Worker 接力）
     * - QUEUED_LOCAL: 超过 7 天且未配置接力网关，暂存本地等待进入 7 天窗口
     * - CANCELLED: 任务已完成或被删除，已撤回预约
     * - CONFIG_MISSING: 尚未配置 QStash / 微信推送密钥
     * - PAST_TIME: 设定的提醒时间早于当前时间
     * - FAILED: 调度接口请求失败
     */
    private String wechatRemindStatus = "NONE";

    // 预留：邮件定时提醒时间与调度 ID（后续接入 Resend 时可独立按不同时间点发送）
    private String emailRemindAt;
    private String emailScheduleId;

    // 多对一：多个任务属于同一个项目
    // project_id 就是数据库里的外键列
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "project_id")
    @JsonIgnore // 序列化时不展开整个 project 对象，避免循环引用
    private Project project;

    public Task() {
    }

    public Task(String title, String status, String dueDate, Project project) {
        this.title = title;
        this.status = status;
        this.dueDate = dueDate;
        this.project = project;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getDueDate() {
        return dueDate;
    }

    public void setDueDate(String dueDate) {
        this.dueDate = dueDate;
    }

    public String getWechatRemindAt() {
        return wechatRemindAt;
    }

    public void setWechatRemindAt(String wechatRemindAt) {
        this.wechatRemindAt = wechatRemindAt;
    }

    public String getWechatScheduleId() {
        return wechatScheduleId;
    }

    public void setWechatScheduleId(String wechatScheduleId) {
        this.wechatScheduleId = wechatScheduleId;
    }

    public String getWechatRemindStatus() {
        return wechatRemindStatus;
    }

    public void setWechatRemindStatus(String wechatRemindStatus) {
        this.wechatRemindStatus = wechatRemindStatus;
    }

    public String getEmailRemindAt() {
        return emailRemindAt;
    }

    public void setEmailRemindAt(String emailRemindAt) {
        this.emailRemindAt = emailRemindAt;
    }

    public String getEmailScheduleId() {
        return emailScheduleId;
    }

    public void setEmailScheduleId(String emailScheduleId) {
        this.emailScheduleId = emailScheduleId;
    }

    public Project getProject() {
        return project;
    }

    public void setProject(Project project) {
        this.project = project;
    }

    // 输出给前端时，把 project 的 id 暴露成 projectId，方便前端按项目过滤
    public Long getProjectId() {
        return project != null ? project.getId() : null;
    }
}
