package com.example.backend.controller;

import com.example.backend.entity.Project;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import com.example.backend.service.DailyBriefingService;
import com.example.backend.service.WechatReminderService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 项目接口：完整实现项目的增、删、改、查（CRUD），删除项目时同步撤回云端提醒。
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private final ProjectRepository repository;
    private final TaskRepository taskRepository;
    private final WechatReminderService wechatReminderService;
    private final DailyBriefingService dailyBriefingService;

    public ProjectController(
            ProjectRepository repository,
            TaskRepository taskRepository,
            WechatReminderService wechatReminderService,
            DailyBriefingService dailyBriefingService
    ) {
        this.repository = repository;
        this.taskRepository = taskRepository;
        this.wechatReminderService = wechatReminderService;
        this.dailyBriefingService = dailyBriefingService;
    }

    // Read (List): GET /api/projects
    @GetMapping
    public List<Project> getAllProjects() {
        return repository.findAll();
    }

    // Read (One): GET /api/projects/{id}
    @GetMapping("/{id}")
    public ResponseEntity<Project> getProject(@PathVariable Long id) {
        return repository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // Create: POST /api/projects
    @PostMapping
    @Transactional
    public ResponseEntity<Project> createProject(@RequestBody Project project) {
        if (project.getName() == null || project.getName().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        project.setName(project.getName().trim());
        if (project.getIcon() == null || project.getIcon().isBlank()) {
            project.setIcon("📁");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(repository.save(project));
    }

    // Update: PUT /api/projects/{id}
    @PutMapping("/{id}")
    @Transactional
    public ResponseEntity<Project> updateProject(@PathVariable Long id, @RequestBody Project req) {
        return repository.findById(id).map(existing -> {
            if (req.getName() != null && !req.getName().isBlank()) {
                existing.setName(req.getName().trim());
            }
            if (req.getIcon() != null && !req.getIcon().isBlank()) {
                existing.setIcon(req.getIcon().trim());
            }
            Project saved = repository.save(existing);
            dailyBriefingService.syncBriefingSnapshot();
            return ResponseEntity.ok(saved);
        }).orElse(ResponseEntity.notFound().build());
    }

    // Delete: DELETE /api/projects/{id}（连带取消其下所有任务的云端提醒）
    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<Void> deleteProject(@PathVariable Long id) {
        if (!repository.existsById(id)) {
            return ResponseEntity.notFound().build();
        }
        taskRepository.findByProject_Id(id)
                .forEach(task -> wechatReminderService.cancelWechatReminder(task, "CANCELLED"));
        repository.deleteById(id);
        dailyBriefingService.syncBriefingSnapshot();
        return ResponseEntity.noContent().build();
    }
}
