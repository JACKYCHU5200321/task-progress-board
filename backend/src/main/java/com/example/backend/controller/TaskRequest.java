package com.example.backend.controller;

/**
 * 新增或更新任务时的请求体 DTO（Data Transfer Object）。
 *
 * @param title          任务标题（必填）
 * @param description    任务备注详情（可选，微信提醒时一并附带）
 * @param status         看板状态：TODO / IN_PROGRESS / DONE
 * @param dueDate        截止时间，格式 "yyyy-MM-dd'T'HH:mm"
 * @param wechatRemindAt 微信定时提醒时间，格式 "yyyy-MM-dd'T'HH:mm"
 * @param emailRemindAt  预留的邮件定时提醒时间，格式 "yyyy-MM-dd'T'HH:mm"
 * @param projectId      所属项目 ID
 */
public record TaskRequest(
        String title,
        String description,
        String status,
        String dueDate,
        String wechatRemindAt,
        String emailRemindAt,
        Long projectId
) {
}
