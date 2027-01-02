package com.example.backend;

import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(locations = "classpath:application-test.properties")
class Phase0IntegrationTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @BeforeEach
    void cleanDatabase() {
        taskRepository.deleteAll();
        projectRepository.deleteAll();
    }

    @Test
    void authDisabledAllowsApiAccessWithoutToken() throws Exception {
        mockMvc.perform(get("/api/auth/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authRequired").value(false))
                .andExpect(jsonPath("$.authenticated").value(true));

        mockMvc.perform(get("/api/projects"))
                .andExpect(status().isOk());
    }

    @Test
    void softDeleteRestorePermanentDeleteAndActiveIsolation() throws Exception {
        long projectId = createProject("核心项目", "🚀");
        long task1Id = createTask(projectId, "任务一", "备注一", "TODO", "2027-01-10T10:00", "2027-01-10T09:00");
        long task2Id = createTask(projectId, "任务二", "备注二", "IN_PROGRESS", "2027-01-11T10:00", null);

        // 1. 软删任务一
        mockMvc.perform(delete("/api/tasks/" + task1Id))
                .andExpect(status().isNoContent());

        // 活跃接口不再返回任务一
        mockMvc.perform(get("/api/tasks/" + task1Id))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(task2Id));

        // 回收站可见任务一
        mockMvc.perform(get("/api/trash"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tasks.length()").value(1))
                .andExpect(jsonPath("$.tasks[0].id").value(task1Id))
                .andExpect(jsonPath("$.tasks[0].deletedAt").isNotEmpty());

        // 2. 恢复任务一
        mockMvc.perform(post("/api/tasks/" + task1Id + "/restore"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deletedAt").isEmpty());

        mockMvc.perform(get("/api/tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // 3. 软删整个项目：项目与名下任务均从活跃列表隐藏
        mockMvc.perform(delete("/api/projects/" + projectId))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/projects"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(get("/api/tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(get("/api/tasks").param("projectId", String.valueOf(projectId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(get("/api/trash"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projects.length()").value(1))
                .andExpect(jsonPath("$.projects[0].id").value(projectId));

        // 4. 恢复项目后，任务重新可见
        mockMvc.perform(post("/api/projects/" + projectId + "/restore"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deletedAt").isEmpty());

        mockMvc.perform(get("/api/tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // 5. 永久删除任务一与项目
        mockMvc.perform(delete("/api/tasks/" + task1Id + "/permanent"))
                .andExpect(status().isNoContent());
        assertThat(taskRepository.existsById(task1Id)).isFalse();

        mockMvc.perform(delete("/api/projects/" + projectId + "/permanent"))
                .andExpect(status().isNoContent());
        assertThat(projectRepository.existsById(projectId)).isFalse();
        assertThat(taskRepository.count()).isZero();
    }

    @Test
    void losslessPatchAndDeleteReminderPreserveDescription() throws Exception {
        long projectId = createProject("工作看板", "💼");
        long taskId = createTask(
                projectId,
                "准备架构评审",
                "必须保留的核心备注内容",
                "TODO",
                "2027-01-12T15:00",
                "2027-01-12T14:30"
        );

        // 1. 仅撤回提醒：清空 wechatRemindAt，绝不改动 description 与 dueDate
        mockMvc.perform(delete("/api/tasks/" + taskId + "/reminder"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wechatRemindAt").isEmpty())
                .andExpect(jsonPath("$.wechatRemindStatus").value("NONE"))
                .andExpect(jsonPath("$.description").value("必须保留的核心备注内容"))
                .andExpect(jsonPath("$.dueDate").value("2027-01-12T15:00"));

        // 2. PATCH 仅改 status：保留 description 与 dueDate
        mockMvc.perform(patch("/api/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"IN_PROGRESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.description").value("必须保留的核心备注内容"))
                .andExpect(jsonPath("$.dueDate").value("2027-01-12T15:00"));

        // 3. PATCH 显式传 null 才清空 description
        mockMvc.perform(patch("/api/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.description").isEmpty())
                .andExpect(jsonPath("$.dueDate").value("2027-01-12T15:00"));

        // 4. PATCH 传空白标题应返回 400
        mockMvc.perform(patch("/api/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"   \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void habitFieldsMaintainCompletedAtAndRescheduleCount() throws Exception {
        long projectId = createProject("习惯追踪", "🌱");
        long taskId = createTask(projectId, "每周复盘", "周日晚上执行", "TODO", "2027-01-10T20:00", null);

        // 初始状态校验
        mockMvc.perform(get("/api/tasks/" + taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.completedAt").isEmpty())
                .andExpect(jsonPath("$.rescheduleCount").value(0));

        // 第一次改期：rescheduleCount -> 1
        mockMvc.perform(patch("/api/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dueDate\":\"2027-01-12T20:00\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rescheduleCount").value(1));

        // 传入相同 dueDate：rescheduleCount 不变
        mockMvc.perform(patch("/api/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dueDate\":\"2027-01-12T20:00\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rescheduleCount").value(1));

        // 标记完成：记录 completedAt
        mockMvc.perform(patch("/api/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DONE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completedAt").isNotEmpty());

        // 重新打开：清空 completedAt
        mockMvc.perform(patch("/api/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"IN_PROGRESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completedAt").isEmpty());
    }

    @Test
    void backupImportMapsProjectIdsAtomicallyAndValidatesInput() throws Exception {
        String validBackup = """
                {
                  "projects": [
                    { "id": 101, "name": "导入项目A", "icon": "📦" },
                    { "id": 202, "name": "导入项目B", "icon": "🎯" }
                  ],
                  "tasks": [
                    {
                      "title": "迁移任务A1",
                      "description": "保留备注",
                      "status": "TODO",
                      "dueDate": "2027-02-01T09:00",
                      "projectId": 101
                    },
                    {
                      "title": "迁移任务B1",
                      "status": "DONE",
                      "projectId": 202
                    }
                  ]
                }
                """;

        MvcResult res = mockMvc.perform(post("/api/backup/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBackup))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedProjects").value(2))
                .andExpect(jsonPath("$.importedTasks").value(2))
                .andReturn();

        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        long newProjectAId = body.path("projects").path(0).path("id").asLong();
        long newProjectBId = body.path("projects").path(1).path("id").asLong();
        assertThat(body.path("tasks").path(0).path("projectId").asLong()).isEqualTo(newProjectAId);
        assertThat(body.path("tasks").path(1).path("projectId").asLong()).isEqualTo(newProjectBId);
        assertThat(body.path("tasks").path(1).path("completedAt").isNull()).isFalse();

        // 校验失败时单事务整体回滚（不残留半成品项目）
        long projectsBefore = projectRepository.count();
        String invalidBackup = """
                {
                  "projects": [
                    { "id": 303, "name": "应当回滚的项目", "icon": "⚠️" }
                  ],
                  "tasks": [
                    { "title": "   ", "projectId": 303 }
                  ]
                }
                """;

        mockMvc.perform(post("/api/backup/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidBackup))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty());

        assertThat(projectRepository.count()).isEqualTo(projectsBefore);
    }

    private long createProject(String name, String icon) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("name", name, "icon", icon))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("id").asLong();
    }

    private long createTask(
            long projectId,
            String title,
            String description,
            String status,
            String dueDate,
            String wechatRemindAt
    ) throws Exception {
        java.util.Map<String, Object> req = new java.util.LinkedHashMap<>();
        req.put("projectId", projectId);
        req.put("title", title);
        req.put("description", description);
        req.put("status", status);
        req.put("dueDate", dueDate);
        req.put("wechatRemindAt", wechatRemindAt);

        MvcResult result = mockMvc.perform(post("/api/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("id").asLong();
    }
}
