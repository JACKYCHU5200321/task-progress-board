package com.example.backend.service;

import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON 备份导入服务：在单个数据库事务内安全校验并导入 { projects, tasks } 备份，完成新旧 projectId 映射。
 */
@Service
public class BackupService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final ProjectRepository projectRepository;
    private final TaskRepository taskRepository;

    public BackupService(ProjectRepository projectRepository, TaskRepository taskRepository) {
        this.projectRepository = projectRepository;
        this.taskRepository = taskRepository;
    }

    @Transactional
    public Map<String, Object> importBackup(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw new IllegalArgumentException("备份数据必须为 JSON 对象");
        }

        JsonNode projectsNode = payload.get("projects");
        JsonNode tasksNode = payload.get("tasks");
        boolean hasProjects = projectsNode != null && projectsNode.isArray() && !projectsNode.isEmpty();
        boolean hasTasks = tasksNode != null && tasksNode.isArray() && !tasksNode.isEmpty();
        if (!hasProjects && !hasTasks) {
            throw new IllegalArgumentException("备份数据中缺少有效的 projects 或 tasks 列表");
        }

        Map<Long, Project> projectIdMap = new HashMap<>();
        List<Project> importedProjects = new ArrayList<>();

        if (projectsNode != null && projectsNode.isArray()) {
            for (JsonNode pNode : projectsNode) {
                if (!pNode.isObject()) {
                    throw new IllegalArgumentException("项目条目格式非法");
                }
                String name = pNode.path("name").asString("").trim();
                if (name.isBlank()) {
                    throw new IllegalArgumentException("导入失败：存在空名称的项目");
                }
                String icon = pNode.path("icon").asString("").trim();
                Project project = new Project(name, icon.isBlank() ? "📁" : icon);
                Project saved = projectRepository.save(project);
                importedProjects.add(saved);

                JsonNode oldIdNode = pNode.get("id");
                if (oldIdNode != null && !oldIdNode.isNull() && oldIdNode.canConvertToLong()) {
                    projectIdMap.put(oldIdNode.asLong(), saved);
                }
            }
        }

        List<Task> importedTasks = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now(SHANGHAI);

        if (tasksNode != null && tasksNode.isArray()) {
            for (JsonNode tNode : tasksNode) {
                if (!tNode.isObject()) {
                    throw new IllegalArgumentException("任务条目格式非法");
                }
                String title = tNode.path("title").asString("").trim();
                if (title.isBlank()) {
                    throw new IllegalArgumentException("导入失败：存在空标题的任务");
                }

                Project targetProject = resolveTargetProject(tNode.get("projectId"), projectIdMap, importedProjects);
                if (targetProject == null) {
                    throw new IllegalArgumentException("导入失败：任务「" + title + "」找不到对应的有效项目");
                }

                String rawStatus = tNode.path("status").asString("").trim();
                String status = normalizeStatus(rawStatus);
                String dueDate = normalizeNullableText(tNode.get("dueDate"));
                String description = normalizeNullableText(tNode.get("description"));
                String wechatRemindAt = normalizeNullableText(tNode.get("wechatRemindAt"));
                String emailRemindAt = normalizeNullableText(tNode.get("emailRemindAt"));

                Task task = new Task(title, status, dueDate, targetProject);
                task.setDescription(description);
                task.setWechatRemindAt(wechatRemindAt);
                task.setEmailRemindAt(emailRemindAt);
                task.setWechatRemindStatus("NONE");
                task.setCreatedAt(now);
                task.setRescheduleCount(tNode.has("rescheduleCount") && tNode.get("rescheduleCount").canConvertToInt()
                        ? Math.max(0, tNode.get("rescheduleCount").asInt(0))
                        : 0);
                if ("DONE".equals(status)) {
                    task.setCompletedAt(now);
                }

                importedTasks.add(taskRepository.save(task));
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("importedProjects", importedProjects.size());
        result.put("importedTasks", importedTasks.size());
        result.put("projects", importedProjects);
        result.put("tasks", importedTasks);
        return result;
    }

    private Project resolveTargetProject(
            JsonNode projectIdNode,
            Map<Long, Project> projectIdMap,
            List<Project> importedProjects
    ) {
        if (projectIdNode != null && !projectIdNode.isNull() && projectIdNode.canConvertToLong()) {
            long oldId = projectIdNode.asLong();
            if (projectIdMap.containsKey(oldId)) {
                return projectIdMap.get(oldId);
            }
            Project existing = projectRepository.findByIdAndDeletedAtIsNull(oldId).orElse(null);
            if (existing != null) {
                return existing;
            }
        }
        if (!importedProjects.isEmpty()) {
            return importedProjects.get(0);
        }
        return null;
    }

    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return "TODO";
        }
        String upper = status.toUpperCase();
        if ("TODO".equals(upper) || "IN_PROGRESS".equals(upper) || "DONE".equals(upper)) {
            return upper;
        }
        return "TODO";
    }

    private String normalizeNullableText(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String value = node.asString("").trim();
        return value.isBlank() ? null : value;
    }
}
