package com.example.backend.controller;

import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import com.example.backend.service.DailyBriefingService;
import com.example.backend.service.WechatReminderService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 任务接口：完整实现任务的增删改查（CRUD）及云端定时提醒同步。
 */
@RestController
@RequestMapping("/api/tasks")
public class TaskController {

    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final WechatReminderService wechatReminderService;
    private final DailyBriefingService dailyBriefingService;

    public TaskController(
            TaskRepository taskRepository,
            ProjectRepository projectRepository,
            WechatReminderService wechatReminderService,
            DailyBriefingService dailyBriefingService
    ) {
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.wechatReminderService = wechatReminderService;
        this.dailyBriefingService = dailyBriefingService;
    }

    // Read (List): GET /api/tasks?projectId=1
    @GetMapping
    public List<Task> getTasks(@RequestParam(required = false) Long projectId) {
        if (projectId != null) {
            return taskRepository.findByProject_Id(projectId);
        }
        return taskRepository.findAll();
    }

    // Read (One): GET /api/tasks/{id}
    @GetMapping("/{id}")
    public ResponseEntity<Task> getTask(@PathVariable Long id) {
        return taskRepository.findById(id)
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

    // Sync: 手动触发将进入 7 天窗口的远期提醒提交到云端  POST /api/tasks/sync-reminders
    @PostMapping("/sync-reminders")
    public Map<String, Object> syncQueuedReminders() {
        int promoted = wechatReminderService.promoteQueuedReminders();
        return Map.of("promoted", promoted);
    }

    // Create: POST /api/tasks
    @PostMapping
    @Transactional
    public ResponseEntity<Task> createTask(@RequestBody TaskRequest req) {
        if (req.title() == null || req.title().isBlank() || req.projectId() == null) {
            return ResponseEntity.badRequest().build();
        }
        Project project = projectRepository.findById(req.projectId()).orElse(null);
        if (project == null) {
            return ResponseEntity.notFound().build();
        }
        String status = (req.status() == null || req.status().isBlank()) ? "TODO" : req.status();
        Task task = new Task(req.title().trim(), status, normalizeDate(req.dueDate()), project);
        task.setDescription(normalizeText(req.description()));
        task.setWechatRemindAt(normalizeDate(req.wechatRemindAt()));
        task.setEmailRemindAt(normalizeDate(req.emailRemindAt()));

        task = taskRepository.save(task);
        wechatReminderService.syncWechatReminder(task, null, null, false);
        Task saved = taskRepository.save(task);
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    // Update: PUT /api/tasks/{id}
    @PutMapping("/{id}")
    @Transactional
    public ResponseEntity<Task> updateTask(@PathVariable Long id, @RequestBody TaskRequest req) {
        Task existing = taskRepository.findById(id).orElse(null);
        if (existing == null) {
            return ResponseEntity.notFound().build();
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
            existing.setStatus(req.status());
        }
        existing.setDueDate(normalizeDate(req.dueDate()));
        existing.setWechatRemindAt(normalizeDate(req.wechatRemindAt()));
        existing.setEmailRemindAt(normalizeDate(req.emailRemindAt()));

        if (req.projectId() != null) {
            Project project = projectRepository.findById(req.projectId()).orElse(null);
            if (project == null) {
                return ResponseEntity.notFound().build();
            }
            existing.setProject(project);
        }

        boolean contentChanged = !Objects.equals(previousTitle, existing.getTitle())
                || !Objects.equals(previousDesc, existing.getDescription())
                || !Objects.equals(previousDueDate, existing.getDueDate())
                || !Objects.equals(previousProjectId, existing.getProjectId());

        wechatReminderService.syncWechatReminder(existing, previousRemindAt, previousStatus, contentChanged);
        Task saved = taskRepository.save(existing);
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.ok(saved);
    }

    // Delete: DELETE /api/tasks/{id}
    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<Void> deleteTask(@PathVariable Long id) {
        Task task = taskRepository.findById(id).orElse(null);
        if (task == null) {
            return ResponseEntity.notFound().build();
        }
        wechatReminderService.cancelWechatReminder(task, "CANCELLED");
        taskRepository.deleteById(id);
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.noContent().build();
    }

    private String normalizeDate(String value) {
        return (value == null || value.isBlank()) ? null : value;
    }

    private String normalizeText(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
