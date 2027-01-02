package com.example.backend.controller;

import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回收站接口：统一查询已软删除的项目与任务，支持前端回收站视图展示与恢复/永久清理。
 */
@RestController
@RequestMapping("/api/trash")
public class TrashController {

    private final ProjectRepository projectRepository;
    private final TaskRepository taskRepository;

    public TrashController(ProjectRepository projectRepository, TaskRepository taskRepository) {
        this.projectRepository = projectRepository;
        this.taskRepository = taskRepository;
    }

    @GetMapping
    public Map<String, Object> getTrash() {
        List<Project> deletedProjects = projectRepository.findByDeletedAtIsNotNullOrderByDeletedAtDesc();
        List<Task> deletedTasks = taskRepository.findByDeletedAtIsNotNullOrderByDeletedAtDesc();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projects", deletedProjects);
        result.put("tasks", deletedTasks);
        return result;
    }
}
