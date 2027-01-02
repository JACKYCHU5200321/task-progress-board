package com.example.backend;

import com.example.backend.entity.PendingAction;
import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import com.example.backend.repository.ChatMessageRepository;
import com.example.backend.repository.PendingActionRepository;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import com.example.backend.repository.UserMemoryRepository;
import com.example.backend.service.ButlerLlmClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(locations = "classpath:application-test.properties")
class ButlerAgentIntegrationTests {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @TestConfiguration
    static class StubLlmConfig {
        @Bean
        @Primary
        StubButlerLlmClient stubButlerLlmClient() {
            return new StubButlerLlmClient();
        }
    }

    static class StubButlerLlmClient implements ButlerLlmClient {
        private final AtomicInteger callCount = new AtomicInteger(0);
        private BiFunction<List<Map<String, Object>>, List<Map<String, Object>>, LlmResponse> handler;

        void reset(BiFunction<List<Map<String, Object>>, List<Map<String, Object>>, LlmResponse> nextHandler) {
            this.callCount.set(0);
            this.handler = nextHandler;
        }

        int getCallCount() {
            return callCount.get();
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public LlmResponse chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
            callCount.incrementAndGet();
            if (handler == null) {
                return new LlmResponse("stub ok", List.of());
            }
            return handler.apply(messages, tools);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ChatMessageRepository chatMessageRepository;

    @Autowired
    private UserMemoryRepository userMemoryRepository;

    @Autowired
    private PendingActionRepository pendingActionRepository;

    @Autowired
    private StubButlerLlmClient llmClient;

    @BeforeEach
    void resetState() {
        pendingActionRepository.deleteAll();
        chatMessageRepository.deleteAll();
        userMemoryRepository.deleteAll();
        taskRepository.deleteAll();
        projectRepository.deleteAll();
        llmClient.reset(null);
    }

    @Test
    void readOnlyQueryConflictCheckAndHabitInsightsWorkEndToEnd() throws Exception {
        Project project = projectRepository.save(new Project("工作看板", "💼"));
        LocalDateTime now = LocalDateTime.now(SHANGHAI);

        Task conflictA = new Task("产品评审", "TODO", "2027-01-15T14:00", project);
        conflictA.setRescheduleCount(2);
        taskRepository.save(conflictA);

        Task conflictB = new Task("客户同步", "IN_PROGRESS", "2027-01-15T14:30", project);
        taskRepository.save(conflictB);

        Task overdue = new Task("逾期报销", "TODO", "2026-12-20T10:00", project);
        taskRepository.save(overdue);

        Task doneTask = new Task("周报提交", "DONE", "2027-01-01T18:00", project);
        doneTask.setCompletedAt(now.withHour(20).withMinute(0));
        taskRepository.save(doneTask);

        Task softDeleted = new Task("已删除秘密任务", "TODO", "2027-01-15T14:10", project);
        softDeleted.setDeletedAt(now);
        taskRepository.save(softDeleted);

        AtomicInteger round = new AtomicInteger(0);
        llmClient.reset((msgs, tools) -> {
            int current = round.getAndIncrement();
            if (current == 0) {
                return new ButlerLlmClient.LlmResponse("", List.of(
                        new ButlerLlmClient.LlmToolCall("call_1", "query_tasks", "{}"),
                        new ButlerLlmClient.LlmToolCall("call_2", "check_schedule_conflicts", "{\"date\":\"2027-01-15\",\"time\":\"14:15\"}"),
                        new ButlerLlmClient.LlmToolCall("call_3", "get_habit_insights", "{}")
                ));
            }
            String queryRes = findToolResult(msgs, "call_1");
            String conflictRes = findToolResult(msgs, "call_2");
            String habitRes = findToolResult(msgs, "call_3");

            // 确认 query_tasks 排除了软删除任务
            JsonNode queryJson = objectMapper.readTree(queryRes);
            assertThat(queryJson.path("count").asInt()).isEqualTo(4);
            assertThat(queryRes).doesNotContain("已删除秘密任务");

            // 确认 check_schedule_conflicts 检测到撞车并给出了空闲时段建议
            JsonNode conflictJson = objectMapper.readTree(conflictRes);
            assertThat(conflictJson.path("hasConflict").asBoolean()).isTrue();
            assertThat(conflictJson.path("conflicts").size()).isEqualTo(2);
            assertThat(conflictJson.path("suggestedFreeSlots").isArray()).isTrue();

            // 确认 get_habit_insights 基于真实 SQL 数据算出准确指标
            JsonNode habitJson = objectMapper.readTree(habitRes);
            assertThat(habitJson.path("completedTasks").asInt()).isEqualTo(1);
            assertThat(habitJson.path("overdueCount").asInt()).isEqualTo(1);
            assertThat(habitJson.path("totalReschedules").asInt()).isEqualTo(2);
            assertThat(habitJson.path("completionTimeDistribution").path("evening_18_23").asInt()).isEqualTo(1);

            return new ButlerLlmClient.LlmResponse("已为你分析日程：1月15日14:15附近有2个冲突任务，且你目前有1项逾期任务。", List.of());
        });

        mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"帮我看看1月15日下午2点15有没有冲突，顺便总结下我的习惯\",\"channel\":\"WEB\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userMessage.role").value("USER"))
                .andExpect(jsonPath("$.assistantMessage.role").value("ASSISTANT"))
                .andExpect(jsonPath("$.assistantMessage.content").value("已为你分析日程：1月15日14:15附近有2个冲突任务，且你目前有1项逾期任务。"))
                .andExpect(jsonPath("$.pendingActions.length()").value(0));

        mockMvc.perform(get("/api/agent/messages").param("limit", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.messages[0].role").value("USER"))
                .andExpect(jsonPath("$.messages[1].role").value("ASSISTANT"));
    }

    @Test
    void twoPhaseUpdateProposalDoesNotMutateBeforeConfirmAndEnforcesIdempotent409() throws Exception {
        Project project = projectRepository.save(new Project("架构组", "🛠️"));
        Task task = new Task("架构评审", "TODO", "2027-01-10T10:00", project);
        task.setDescription("必须保留的原始备注");
        task = taskRepository.save(task);
        long taskId = task.getId();

        AtomicInteger round = new AtomicInteger(0);
        llmClient.reset((msgs, tools) -> {
            if (round.getAndIncrement() == 0) {
                String args = objectMapper.writeValueAsString(Map.of(
                        "taskId", taskId,
                        "dueDate", "2027-01-12T15:00"
                ));
                return new ButlerLlmClient.LlmResponse("", List.of(
                        new ButlerLlmClient.LlmToolCall("tc_update", "propose_update_task", args)
                ));
            }
            return new ButlerLlmClient.LlmResponse("已生成改期提案，请点击确认按钮或回复「确认」。", List.of());
        });

        MvcResult chatRes = mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"把架构评审改到1月12日下午3点\",\"channel\":\"WEB\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingActions.length()").value(1))
                .andExpect(jsonPath("$.pendingActions[0].actionType").value("UPDATE_TASK"))
                .andExpect(jsonPath("$.pendingActions[0].status").value("PENDING"))
                .andReturn();

        JsonNode chatJson = objectMapper.readTree(chatRes.getResponse().getContentAsString());
        long actionId = chatJson.path("pendingActions").path(0).path("id").asLong();
        String beforeJson = chatJson.path("pendingActions").path(0).path("beforeJson").asString();
        String afterJson = chatJson.path("pendingActions").path(0).path("afterJson").asString();
        assertThat(beforeJson).contains("2027-01-10T10:00");
        assertThat(afterJson).contains("2027-01-12T15:00");

        // 确认前：数据库 Task 记录必须 100% 未被篡改！
        Task beforeConfirm = taskRepository.findById(taskId).orElseThrow();
        assertThat(beforeConfirm.getDueDate()).isEqualTo("2027-01-10T10:00");
        assertThat(beforeConfirm.getRescheduleCount()).isEqualTo(0);
        assertThat(beforeConfirm.getDescription()).isEqualTo("必须保留的原始备注");

        // 显式确认执行
        mockMvc.perform(post("/api/agent/actions/" + actionId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.task.dueDate").value("2027-01-12T15:00"))
                .andExpect(jsonPath("$.task.rescheduleCount").value(1))
                .andExpect(jsonPath("$.task.description").value("必须保留的原始备注"));

        // 重复确认与对已确认提案拒绝必须幂等返回 409 Conflict
        mockMvc.perform(post("/api/agent/actions/" + actionId + "/confirm"))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/agent/actions/" + actionId + "/reject"))
                .andExpect(status().isConflict());
    }

    @Test
    void fastPathChatConfirmExecutesCreateProposalAndRejectKeepsTaskIntact() throws Exception {
        Project project = projectRepository.save(new Project("日常", "🌱"));
        long projectId = project.getId();

        // 1. 提议新建任务，并用聊天快捷指令 "1" 确认（不触发额外 LLM 调用）
        AtomicInteger createRound = new AtomicInteger(0);
        llmClient.reset((msgs, tools) -> {
            if (createRound.getAndIncrement() == 0) {
                String args = objectMapper.writeValueAsString(Map.of(
                        "title", "买手冲咖啡豆",
                        "projectId", projectId,
                        "dueDate", "2027-01-18T11:00"
                ));
                return new ButlerLlmClient.LlmResponse("", List.of(
                        new ButlerLlmClient.LlmToolCall("tc_create", "propose_create_task", args)
                ));
            }
            return new ButlerLlmClient.LlmResponse("已生成新建任务提案，回复 1 即可确认。", List.of());
        });

        mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"提醒我1月18日上午11点买手冲咖啡豆\",\"channel\":\"WECHAT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingActions.length()").value(1));

        // 确认前数据库中任务数为 0
        assertThat(taskRepository.count()).isZero();

        // 发送快捷确认指令 "1"
        mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"1\",\"channel\":\"WECHAT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingActions.length()").value(0))
                .andExpect(jsonPath("$.resolvedAction.status").value("CONFIRMED"));

        // 确认快捷指令没有消耗额外 LLM 调用（仅原对话的 2 轮）
        assertThat(llmClient.getCallCount()).isEqualTo(2);
        List<Task> tasks = taskRepository.findByDeletedAtIsNullAndProject_DeletedAtIsNull();
        assertThat(tasks).hasSize(1);
        assertThat(tasks.get(0).getTitle()).isEqualTo("买手冲咖啡豆");
        long createdTaskId = tasks.get(0).getId();

        // 2. 提议移入回收站，再调用 /reject 取消，任务应保持活跃
        AtomicInteger trashRound = new AtomicInteger(0);
        llmClient.reset((msgs, tools) -> {
            if (trashRound.getAndIncrement() == 0) {
                return new ButlerLlmClient.LlmResponse("", List.of(
                        new ButlerLlmClient.LlmToolCall("tc_trash", "propose_trash_task", "{\"taskId\":" + createdTaskId + "}")
                ));
            }
            return new ButlerLlmClient.LlmResponse("已生成删除提案，请确认。", List.of());
        });

        MvcResult trashChat = mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"删掉买咖啡任务\",\"channel\":\"WEB\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingActions.length()").value(1))
                .andReturn();

        long trashActionId = objectMapper.readTree(trashChat.getResponse().getContentAsString())
                .path("pendingActions").path(0).path("id").asLong();

        mockMvc.perform(post("/api/agent/actions/" + trashActionId + "/reject"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action.status").value("REJECTED"));

        assertThat(taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(createdTaskId)).isPresent();
    }

    @Test
    void expiredPendingActionReturns409AndMarksExpired() throws Exception {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        PendingAction expired = new PendingAction();
        expired.setActionType("CREATE_TASK");
        expired.setSummary("已过期的测试提案");
        expired.setBeforeJson("{}");
        expired.setAfterJson("{\"title\":\"过期任务\"}");
        expired.setPayloadJson("{\"title\":\"过期任务\"}");
        expired.setStatus("PENDING");
        expired.setCreatedAt(now.minusMinutes(20));
        expired.setExpiresAt(now.minusMinutes(5));
        expired = pendingActionRepository.save(expired);

        mockMvc.perform(post("/api/agent/actions/" + expired.getId() + "/confirm"))
                .andExpect(status().isConflict());

        PendingAction reloaded = pendingActionRepository.findById(expired.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo("EXPIRED");
    }

    @Test
    void userMemoryCrudAndClearMessagesWorkCorrectly() throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/agent/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"category\":\"HABIT\",\"content\":\"每天早上9点前不安排会议\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.category").value("HABIT"))
                .andExpect(jsonPath("$.source").value("MANUAL"))
                .andReturn();

        long memId = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("id").asLong();

        // 同内容去重：更新而非重复插入
        mockMvc.perform(post("/api/agent/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"category\":\"SCHEDULE\",\"content\":\"每天早上9点前不安排会议\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(memId))
                .andExpect(jsonPath("$.category").value("SCHEDULE"));

        mockMvc.perform(get("/api/agent/memories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        mockMvc.perform(delete("/api/agent/memories/" + memId))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/agent/memories/" + memId))
                .andExpect(status().isNotFound());

        // 清空消息同时过期未决提案
        PendingAction p = new PendingAction();
        p.setActionType("CREATE_TASK");
        p.setSummary("待清空提案");
        p.setStatus("PENDING");
        p.setCreatedAt(LocalDateTime.now(SHANGHAI));
        p.setExpiresAt(LocalDateTime.now(SHANGHAI).plusMinutes(15));
        pendingActionRepository.save(p);

        mockMvc.perform(delete("/api/agent/messages"))
                .andExpect(status().isNoContent());

        assertThat(chatMessageRepository.count()).isZero();
        assertThat(pendingActionRepository.findByStatusOrderByCreatedAtDescIdDesc("PENDING")).isEmpty();
    }

    private String findToolResult(List<Map<String, Object>> messages, String toolCallId) {
        return messages.stream()
                .filter(m -> "tool".equals(m.get("role")) && toolCallId.equals(m.get("tool_call_id")))
                .map(m -> String.valueOf(m.get("content")))
                .findFirst()
                .orElse("{}");
    }
}
