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

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 项目接口：完整实现项目的增、删（软删/恢复/永久删除）、改、查（CRUD），删除项目时同步撤回云端提醒。
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final ProjectRepository repository;
    private final TaskRepository taskRepository;
    private final WechatReminderService wechatReminderService;
    private final DailyBriefingService dailyBriefingService;
    private final TransactionTemplate transactionTemplate;

    public ProjectController(
            ProjectRepository repository,
            TaskRepository taskRepository,
            WechatReminderService wechatReminderService,
            DailyBriefingService dailyBriefingService,
            TransactionTemplate transactionTemplate
    ) {
        this.repository = repository;
        this.taskRepository = taskRepository;
        this.wechatReminderService = wechatReminderService;
        this.dailyBriefingService = dailyBriefingService;
        this.transactionTemplate = transactionTemplate;
    }

    // Read (List): GET /api/projects（仅返回未软删的活跃项目）
    @GetMapping
    public List<Project> getAllProjects() {
        return repository.findByDeletedAtIsNull();
    }

    // Read (One): GET /api/projects/{id}（仅返回未软删的活跃项目）
    @GetMapping("/{id}")
    public ResponseEntity<Project> getProject(@PathVariable Long id) {
        return repository.findByIdAndDeletedAtIsNull(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // Create: POST /api/projects
    @PostMapping
    public ResponseEntity<Project> createProject(@RequestBody Project project) {
        if (project.getName() == null || project.getName().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        project.setId(null);
        project.setDeletedAt(null);
        project.setName(project.getName().trim());
        if (project.getIcon() == null || project.getIcon().isBlank()) {
            project.setIcon("📁");
        } else {
            project.setIcon(project.getIcon().trim());
        }
        Project saved = transactionTemplate.execute(status -> repository.save(project));
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    // Update: PUT /api/projects/{id}
    @PutMapping("/{id}")
    public ResponseEntity<Project> updateProject(@PathVariable Long id, @RequestBody Project req) {
        Project saved = transactionTemplate.execute(status -> repository.findByIdAndDeletedAtIsNull(id)
                .map(existing -> {
                    if (req.getName() != null && !req.getName().isBlank()) {
                        existing.setName(req.getName().trim());
                    }
                    if (req.getIcon() != null && !req.getIcon().isBlank()) {
                        existing.setIcon(req.getIcon().trim());
                    }
                    return repository.save(existing);
                })
                .orElse(null));
        if (saved == null) {
            return ResponseEntity.notFound().build();
        }
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.ok(saved);
    }

    // Soft Delete: DELETE /api/projects/{id}（软删除项目并撤回其下所有任务的云端提醒）
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteProject(@PathVariable Long id) {
        List<Task> tasksToCancel = transactionTemplate.execute(status -> {
            if (repository.findByIdAndDeletedAtIsNull(id).isEmpty()) {
                return null;
            }
            return taskRepository.findByProject_Id(id);
        });
        if (tasksToCancel == null) {
            return ResponseEntity.notFound().build();
        }

        // 在事务外调用外部 QStash / Redis 撤回提醒
        for (Task task : tasksToCancel) {
            wechatReminderService.cancelWechatReminder(task, "CANCELLED");
        }

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        transactionTemplate.executeWithoutResult(status -> {
            repository.findByIdAndDeletedAtIsNull(id).ifPresent(project -> {
                project.setDeletedAt(now);
                repository.save(project);
            });
            for (Task task : tasksToCancel) {
                taskRepository.findById(task.getId()).ifPresent(entity -> {
                    entity.setWechatScheduleId(null);
                    entity.setWechatRemindStatus("CANCELLED");
                    taskRepository.save(entity);
                });
            }
        });

        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.noContent().build();
    }

    // Restore: POST /api/projects/{id}/restore（从回收站恢复软删除的项目）
    @PostMapping("/{id}/restore")
    public ResponseEntity<Project> restoreProject(@PathVariable Long id) {
        Project restored = transactionTemplate.execute(status -> repository.findById(id)
                .map(project -> {
                    project.setDeletedAt(null);
                    return repository.save(project);
                })
                .orElse(null));
        if (restored == null) {
            return ResponseEntity.notFound().build();
        }
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.ok(restored);
    }

    // Permanent Delete: DELETE /api/projects/{id}/permanent（物理彻底删除项目及其下任务）
    @DeleteMapping("/{id}/permanent")
    public ResponseEntity<Void> permanentlyDeleteProject(@PathVariable Long id) {
        List<Task> tasksToCancel = transactionTemplate.execute(status -> {
            if (!repository.existsById(id)) {
                return null;
            }
            return taskRepository.findByProject_Id(id);
        });
        if (tasksToCancel == null) {
            return ResponseEntity.notFound().build();
        }

        for (Task task : tasksToCancel) {
            wechatReminderService.cancelWechatReminder(task, "CANCELLED");
        }

        transactionTemplate.executeWithoutResult(status -> {
            if (repository.existsById(id)) {
                repository.deleteById(id);
            }
        });

        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.noContent().build();
    }
}
