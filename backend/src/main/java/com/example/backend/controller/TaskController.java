package com.example.backend.controller;

import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import com.example.backend.service.DailyBriefingService;
import com.example.backend.service.WechatReminderService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 任务接口：完整实现任务的增删（软删/恢复/永久删除）改（PUT 与无损 PATCH）查、独立撤回提醒及云端定时提醒同步。
 */
@RestController
@RequestMapping("/api/tasks")
public class TaskController {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final WechatReminderService wechatReminderService;
    private final DailyBriefingService dailyBriefingService;
    private final TransactionTemplate transactionTemplate;

    public TaskController(
            TaskRepository taskRepository,
            ProjectRepository projectRepository,
            WechatReminderService wechatReminderService,
            DailyBriefingService dailyBriefingService,
            TransactionTemplate transactionTemplate
    ) {
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.wechatReminderService = wechatReminderService;
        this.dailyBriefingService = dailyBriefingService;
        this.transactionTemplate = transactionTemplate;
    }

    // Read (List): GET /api/tasks?projectId=1（仅返回活跃任务且所属项目未软删）
    @GetMapping
    public List<Task> getTasks(@RequestParam(required = false) Long projectId) {
        if (projectId != null) {
            return taskRepository.findByProject_IdAndDeletedAtIsNullAndProject_DeletedAtIsNull(projectId);
        }
        return taskRepository.findByDeletedAtIsNullAndProject_DeletedAtIsNull();
    }

    // Read (One): GET /api/tasks/{id}（仅返回活跃任务）
    @GetMapping("/{id}")
    public ResponseEntity<Task> getTask(@PathVariable Long id) {
        return taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // Read (Config): GET /api/tasks/reminder-config
    @GetMapping("/reminder-config")
    public Map<String, Object> getReminderConfig() {
        return Map.of(
                "wechatConfigured", wechatReminderService.isConfigured(),
                "wechatProvider", wechatReminderService.getProvider(),
                "barkConfigured", wechatReminderService.isBarkConfigured(),
                "emailConfigured", false
        );
    }

    // Sync: 手动触发将进入 7 天窗口的远期提醒提交到云端 POST /api/tasks/sync-reminders
    @PostMapping("/sync-reminders")
    public Map<String, Object> syncQueuedReminders() {
        int promoted = wechatReminderService.promoteQueuedReminders();
        return Map.of("promoted", promoted);
    }

    // Create: POST /api/tasks
    @PostMapping
    public ResponseEntity<Task> createTask(@RequestBody TaskRequest req) {
        if (req.title() == null || req.title().isBlank() || req.projectId() == null) {
            return ResponseEntity.badRequest().build();
        }
        Task created = transactionTemplate.execute(status -> {
            Project project = projectRepository.findByIdAndDeletedAtIsNull(req.projectId()).orElse(null);
            if (project == null) {
                return null;
            }
            String taskStatus = (req.status() == null || req.status().isBlank()) ? "TODO" : req.status().trim();
            Task task = new Task(req.title().trim(), taskStatus, normalizeDate(req.dueDate()), project);
            task.setDescription(normalizeText(req.description()));
            task.setWechatRemindAt(normalizeDate(req.wechatRemindAt()));
            task.setEmailRemindAt(normalizeDate(req.emailRemindAt()));
            task.setCreatedAt(LocalDateTime.now(SHANGHAI));
            task.setRescheduleCount(0);
            if ("DONE".equalsIgnoreCase(taskStatus)) {
                task.setCompletedAt(LocalDateTime.now(SHANGHAI));
            }
            return taskRepository.save(task);
        });
        if (created == null) {
            return ResponseEntity.notFound().build();
        }

        // 在事务外同步云端提醒
        wechatReminderService.syncWechatReminder(created, null, null, false);
        Task saved = persistReminderMetadata(created);
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    // Update (Full): PUT /api/tasks/{id}（保留兼容现有前端）
    @PutMapping("/{id}")
    public ResponseEntity<Task> updateTask(@PathVariable Long id, @RequestBody TaskRequest req) {
        UpdateContext ctx = transactionTemplate.execute(status -> {
            Task existing = taskRepository.findActiveByIdWithProject(id).orElse(null);
            if (existing == null) {
                return UpdateContext.notFound();
            }

            String previousRemindAt = existing.getWechatRemindAt();
            String previousStatus = existing.getStatus();
            String previousTitle = existing.getTitle();
            String previousDesc = existing.getDescription();
            String previousDueDate = existing.getDueDate();
            Long previousProjectId = existing.getProjectId();

            if (req.title() != null && !req.title().isBlank()) {
                existing.setTitle(req.title().trim());
            }
            existing.setDescription(normalizeText(req.description()));
            if (req.status() != null && !req.status().isBlank()) {
                applyStatusChange(existing, req.status().trim());
            }
            String nextDueDate = normalizeDate(req.dueDate());
            applyDueDateChange(existing, previousDueDate, nextDueDate);
            existing.setWechatRemindAt(normalizeDate(req.wechatRemindAt()));
            existing.setEmailRemindAt(normalizeDate(req.emailRemindAt()));

            if (req.projectId() != null) {
                Project project = projectRepository.findByIdAndDeletedAtIsNull(req.projectId()).orElse(null);
                if (project == null) {
                    return UpdateContext.notFound();
                }
                existing.setProject(project);
            }

            boolean contentChanged = !Objects.equals(previousTitle, existing.getTitle())
                    || !Objects.equals(previousDesc, existing.getDescription())
                    || !Objects.equals(previousDueDate, existing.getDueDate())
                    || !Objects.equals(previousProjectId, existing.getProjectId());

            Task saved = taskRepository.save(existing);
            // 触发 project 代理初始化，确保事务外构建推送文案时不抛 LazyInitializationException
            if (saved.getProject() != null) {
                saved.getProject().getName();
            }
            return UpdateContext.ok(saved, previousRemindAt, previousStatus, contentChanged);
        });

        if (ctx == null || ctx.httpStatus != HttpStatus.OK) {
            return ResponseEntity.status(ctx != null ? ctx.httpStatus : HttpStatus.NOT_FOUND).build();
        }

        wechatReminderService.syncWechatReminder(ctx.task, ctx.previousRemindAt, ctx.previousStatus, ctx.contentChanged);
        Task finalSaved = persistReminderMetadata(ctx.task);
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.ok(finalSaved);
    }

    // Update (Lossless Partial): PATCH /api/tasks/{id}（仅更新 JSON 中显式出现的字段，未传入字段绝不清空）
    @PatchMapping("/{id}")
    public ResponseEntity<Task> patchTask(@PathVariable Long id, @RequestBody JsonNode patch) {
        if (patch == null || !patch.isObject()) {
            return ResponseEntity.badRequest().build();
        }

        UpdateContext ctx = transactionTemplate.execute(status -> {
            Task existing = taskRepository.findActiveByIdWithProject(id).orElse(null);
            if (existing == null) {
                return UpdateContext.notFound();
            }

            String previousRemindAt = existing.getWechatRemindAt();
            String previousStatus = existing.getStatus();
            String previousTitle = existing.getTitle();
            String previousDesc = existing.getDescription();
            String previousDueDate = existing.getDueDate();
            Long previousProjectId = existing.getProjectId();

            if (patch.has("title")) {
                JsonNode node = patch.get("title");
                if (node == null || node.isNull() || node.asString("").isBlank()) {
                    return UpdateContext.badRequest();
                }
                existing.setTitle(node.asString("").trim());
            }

            if (patch.has("description")) {
                JsonNode node = patch.get("description");
                existing.setDescription((node == null || node.isNull()) ? null : normalizeText(node.asString("")));
            }

            if (patch.has("status")) {
                JsonNode node = patch.get("status");
                if (node == null || node.isNull() || node.asString("").isBlank()) {
                    return UpdateContext.badRequest();
                }
                applyStatusChange(existing, node.asString("").trim());
            }

            if (patch.has("dueDate")) {
                JsonNode node = patch.get("dueDate");
                String nextDueDate = (node == null || node.isNull()) ? null : normalizeDate(node.asString(""));
                applyDueDateChange(existing, previousDueDate, nextDueDate);
            }

            if (patch.has("wechatRemindAt")) {
                JsonNode node = patch.get("wechatRemindAt");
                existing.setWechatRemindAt((node == null || node.isNull()) ? null : normalizeDate(node.asString("")));
            }

            if (patch.has("emailRemindAt")) {
                JsonNode node = patch.get("emailRemindAt");
                existing.setEmailRemindAt((node == null || node.isNull()) ? null : normalizeDate(node.asString("")));
            }

            if (patch.has("projectId")) {
                JsonNode node = patch.get("projectId");
                if (node == null || node.isNull() || !node.canConvertToLong()) {
                    return UpdateContext.badRequest();
                }
                Project project = projectRepository.findByIdAndDeletedAtIsNull(node.asLong()).orElse(null);
                if (project == null) {
                    return UpdateContext.notFound();
                }
                existing.setProject(project);
            }

            boolean contentChanged = !Objects.equals(previousTitle, existing.getTitle())
                    || !Objects.equals(previousDesc, existing.getDescription())
                    || !Objects.equals(previousDueDate, existing.getDueDate())
                    || !Objects.equals(previousProjectId, existing.getProjectId());

            Task saved = taskRepository.save(existing);
            if (saved.getProject() != null) {
                saved.getProject().getName();
            }
            return UpdateContext.ok(saved, previousRemindAt, previousStatus, contentChanged);
        });

        if (ctx == null || ctx.httpStatus != HttpStatus.OK) {
            return ResponseEntity.status(ctx != null ? ctx.httpStatus : HttpStatus.NOT_FOUND).build();
        }

        wechatReminderService.syncWechatReminder(ctx.task, ctx.previousRemindAt, ctx.previousStatus, ctx.contentChanged);
        Task finalSaved = persistReminderMetadata(ctx.task);
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.ok(finalSaved);
    }

    // Cancel Reminder Only: DELETE /api/tasks/{id}/reminder（仅撤回云端提醒并清空 wechatRemindAt，绝不改动 description 等其他字段）
    @DeleteMapping("/{id}/reminder")
    public ResponseEntity<Task> cancelTaskReminder(@PathVariable Long id) {
        Task task = transactionTemplate.execute(status ->
                taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(id).orElse(null));
        if (task == null) {
            return ResponseEntity.notFound().build();
        }

        wechatReminderService.cancelWechatReminder(task, "NONE");

        Task saved = transactionTemplate.execute(status ->
                taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(id)
                        .map(entity -> {
                            entity.setWechatRemindAt(null);
                            entity.setWechatScheduleId(null);
                            entity.setWechatRemindStatus("NONE");
                            return taskRepository.save(entity);
                        })
                        .orElse(null));
        if (saved == null) {
            return ResponseEntity.notFound().build();
        }

        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.ok(saved);
    }

    // Soft Delete: DELETE /api/tasks/{id}
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteTask(@PathVariable Long id) {
        Task task = transactionTemplate.execute(status ->
                taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(id).orElse(null));
        if (task == null) {
            return ResponseEntity.notFound().build();
        }

        wechatReminderService.cancelWechatReminder(task, "CANCELLED");

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        transactionTemplate.executeWithoutResult(status ->
                taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(id).ifPresent(entity -> {
                    entity.setDeletedAt(now);
                    entity.setWechatScheduleId(null);
                    entity.setWechatRemindStatus("CANCELLED");
                    taskRepository.save(entity);
                }));

        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.noContent().build();
    }

    // Restore: POST /api/tasks/{id}/restore（从回收站恢复软删任务；若所属项目也被软删则一并恢复）
    @PostMapping("/{id}/restore")
    public ResponseEntity<Task> restoreTask(@PathVariable Long id) {
        Task restored = transactionTemplate.execute(status ->
                taskRepository.findById(id)
                        .map(task -> {
                            task.setDeletedAt(null);
                            Project parent = task.getProject();
                            if (parent != null && parent.getDeletedAt() != null) {
                                parent.setDeletedAt(null);
                                projectRepository.save(parent);
                            }
                            return taskRepository.save(task);
                        })
                        .orElse(null));
        if (restored == null) {
            return ResponseEntity.notFound().build();
        }
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.ok(restored);
    }

    // Permanent Delete: DELETE /api/tasks/{id}/permanent（物理彻底删除任务）
    @DeleteMapping("/{id}/permanent")
    public ResponseEntity<Void> permanentlyDeleteTask(@PathVariable Long id) {
        Task task = transactionTemplate.execute(status -> taskRepository.findById(id).orElse(null));
        if (task == null) {
            return ResponseEntity.notFound().build();
        }

        wechatReminderService.cancelWechatReminder(task, "CANCELLED");

        transactionTemplate.executeWithoutResult(status -> {
            if (taskRepository.existsById(id)) {
                taskRepository.deleteById(id);
            }
        });

        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.noContent().build();
    }

    private Task persistReminderMetadata(Task task) {
        Long taskId = task.getId();
        String scheduleId = task.getWechatScheduleId();
        String remindStatus = task.getWechatRemindStatus();
        Task updated = transactionTemplate.execute(status ->
                taskRepository.findById(taskId)
                        .map(entity -> {
                            entity.setWechatScheduleId(scheduleId);
                            entity.setWechatRemindStatus(remindStatus);
                            return taskRepository.save(entity);
                        })
                        .orElse(task));
        return updated != null ? updated : task;
    }

    private void applyStatusChange(Task task, String nextStatus) {
        boolean wasDone = "DONE".equalsIgnoreCase(task.getStatus());
        boolean isNowDone = "DONE".equalsIgnoreCase(nextStatus);
        task.setStatus(nextStatus);
        if (!wasDone && isNowDone) {
            task.setCompletedAt(LocalDateTime.now(SHANGHAI));
        } else if (wasDone && !isNowDone) {
            task.setCompletedAt(null);
        }
    }

    private void applyDueDateChange(Task task, String previousDueDate, String nextDueDate) {
        task.setDueDate(nextDueDate);
        if (previousDueDate != null && nextDueDate != null && !Objects.equals(previousDueDate, nextDueDate)) {
            task.setRescheduleCount(task.getRescheduleCount() + 1);
        }
    }

    private String normalizeDate(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private String normalizeText(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static final class UpdateContext {
        final HttpStatus httpStatus;
        final Task task;
        final String previousRemindAt;
        final String previousStatus;
        final boolean contentChanged;

        private UpdateContext(HttpStatus httpStatus, Task task, String previousRemindAt, String previousStatus, boolean contentChanged) {
            this.httpStatus = httpStatus;
            this.task = task;
            this.previousRemindAt = previousRemindAt;
            this.previousStatus = previousStatus;
            this.contentChanged = contentChanged;
        }

        static UpdateContext ok(Task task, String previousRemindAt, String previousStatus, boolean contentChanged) {
            return new UpdateContext(HttpStatus.OK, task, previousRemindAt, previousStatus, contentChanged);
        }

        static UpdateContext notFound() {
            return new UpdateContext(HttpStatus.NOT_FOUND, null, null, null, false);
        }

        static UpdateContext badRequest() {
            return new UpdateContext(HttpStatus.BAD_REQUEST, null, null, null, false);
        }
    }
}
