package com.example.backend.service;

import com.example.backend.entity.ChatMessage;
import com.example.backend.entity.PendingAction;
import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import com.example.backend.entity.UserMemory;
import com.example.backend.repository.ChatMessageRepository;
import com.example.backend.repository.PendingActionRepository;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import com.example.backend.repository.UserMemoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ActiDuo 私人管家核心引擎：
 * 1. 维护跨端统一会话流（ChatMessage）与用户长期偏好记忆（UserMemory）；
 * 2. 通过可测试的 ButlerLlmClient 驱动最多 4 轮 Tool Calling（只读查询/冲突检测/习惯画像/记忆存取/两阶段变更提案）；
 * 3. 严格执行两阶段确认安全红线：AI 工具绝不直接篡改 Task/Project，所有写操作须经显式确认后幂等落库并在事务外同步云端提醒与早报快照。
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final int MAX_TOOL_ROUNDS = 4;
    private static final int MAX_MEMORIES = 50;
    private static final int PENDING_TTL_MINUTES = 15;

    private static final Set<String> CONFIRM_COMMANDS = Set.of(
            "1", "确认", "同意", "好的", "确定", "执行", "yes", "y", "ok", "confirm"
    );
    private static final Set<String> REJECT_COMMANDS = Set.of(
            "2", "取消", "拒绝", "不要", "算了", "no", "n", "cancel", "reject"
    );
    private static final Set<String> VALID_MEMORY_CATEGORIES = Set.of(
            "HABIT", "PREFERENCE", "SCHEDULE", "GENERAL"
    );

    private final ButlerLlmClient llmClient;
    private final ChatMessageRepository chatMessageRepository;
    private final UserMemoryRepository userMemoryRepository;
    private final PendingActionRepository pendingActionRepository;
    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final WechatReminderService wechatReminderService;
    private final DailyBriefingService dailyBriefingService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    private final List<Map<String, Object>> toolDefinitions;

    public AgentService(
            ButlerLlmClient llmClient,
            ChatMessageRepository chatMessageRepository,
            UserMemoryRepository userMemoryRepository,
            PendingActionRepository pendingActionRepository,
            TaskRepository taskRepository,
            ProjectRepository projectRepository,
            WechatReminderService wechatReminderService,
            DailyBriefingService dailyBriefingService,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate
    ) {
        this.llmClient = llmClient;
        this.chatMessageRepository = chatMessageRepository;
        this.userMemoryRepository = userMemoryRepository;
        this.pendingActionRepository = pendingActionRepository;
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.wechatReminderService = wechatReminderService;
        this.dailyBriefingService = dailyBriefingService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.toolDefinitions = buildToolDefinitions();
    }

    /**
     * 统一对话入口（供 Web 抽屉与后续微信双向回复共用）。
     */
    public Map<String, Object> chat(String rawMessage, String rawChannel) {
        if (rawMessage == null || rawMessage.isBlank()) {
            throw new IllegalArgumentException("消息内容不能为空");
        }
        String userText = rawMessage.trim();
        String channel = normalizeChannel(rawChannel);

        // 先惰性清理已过期的待确认提案
        expireOverduePendingActions();

        // 1. 确定性快捷确认/取消指令（无需调用 LLM）
        String lowered = userText.toLowerCase(Locale.ROOT);
        boolean isConfirmCmd = CONFIRM_COMMANDS.contains(lowered);
        boolean isRejectCmd = REJECT_COMMANDS.contains(lowered);
        if (isConfirmCmd || isRejectCmd) {
            PendingAction latestPending = transactionTemplate.execute(status ->
                    pendingActionRepository.findFirstByStatusOrderByCreatedAtDescIdDesc("PENDING").orElse(null));
            if (latestPending != null) {
                ChatMessage userMsg = saveMessage("USER", userText, channel, latestPending.getId());
                Map<String, Object> resolution = isConfirmCmd
                        ? confirmAction(latestPending.getId(), channel)
                        : rejectAction(latestPending.getId(), channel);
                List<PendingAction> remainingPending = getPendingActions();
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("userMessage", userMsg);
                res.put("assistantMessage", resolution.get("assistantMessage"));
                res.put("pendingActions", remainingPending);
                if (resolution.containsKey("action")) {
                    res.put("resolvedAction", resolution.get("action"));
                }
                return res;
            }
        }

        // 2. 持久化用户消息并准备上下文（短事务内读取，事务外调用 LLM）
        ChatMessage userMsg = saveMessage("USER", userText, channel, null);
        List<Map<String, Object>> conversation = buildInitialLlmMessages(userText);

        List<PendingAction> createdProposals = new ArrayList<>();
        String assistantReply = "";

        if (!llmClient.isConfigured()) {
            assistantReply = "当前尚未配置 AI 模型密钥（AI_API_KEY），暂时无法进行智能对话；你仍可直接管理待办、回收站与记忆偏好。";
        } else {
            for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
                ButlerLlmClient.LlmResponse llmResponse = llmClient.chat(conversation, toolDefinitions);
                if (!llmResponse.hasToolCalls()) {
                    assistantReply = llmResponse.content();
                    break;
                }

                // 将模型本轮 tool_calls 记录到消息轨迹
                List<Map<String, Object>> assistantToolCalls = new ArrayList<>();
                for (ButlerLlmClient.LlmToolCall tc : llmResponse.toolCalls()) {
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", tc.name());
                    fn.put("arguments", tc.argumentsJson() != null ? tc.argumentsJson() : "{}");
                    Map<String, Object> tcMap = new LinkedHashMap<>();
                    tcMap.put("id", tc.id());
                    tcMap.put("type", "function");
                    tcMap.put("function", fn);
                    assistantToolCalls.add(tcMap);
                }
                Map<String, Object> assistantTurn = new LinkedHashMap<>();
                assistantTurn.put("role", "assistant");
                assistantTurn.put("content", llmResponse.content() != null ? llmResponse.content() : "");
                assistantTurn.put("tool_calls", assistantToolCalls);
                conversation.add(assistantTurn);

                // 依次执行工具并回填 tool 结果
                for (ButlerLlmClient.LlmToolCall tc : llmResponse.toolCalls()) {
                    String toolResultJson = executeTool(tc.name(), tc.argumentsJson(), createdProposals);
                    Map<String, Object> toolTurn = new LinkedHashMap<>();
                    toolTurn.put("role", "tool");
                    toolTurn.put("tool_call_id", tc.id());
                    toolTurn.put("name", tc.name());
                    toolTurn.put("content", toolResultJson);
                    conversation.add(toolTurn);
                }
            }

            if (assistantReply == null || assistantReply.isBlank()) {
                if (!createdProposals.isEmpty()) {
                    String summaries = createdProposals.stream()
                            .map(PendingAction::getSummary)
                            .collect(Collectors.joining("；"));
                    assistantReply = "我已为你生成待确认提案：" + summaries + "。请点击确认按钮，或直接回复「确认」/「1」执行，「取消」/「2」放弃。";
                } else {
                    assistantReply = "我已经帮你查看了相关信息，还有什么需要我协助处理的吗？";
                }
            }
        }

        Long latestProposalId = createdProposals.isEmpty()
                ? null
                : createdProposals.get(createdProposals.size() - 1).getId();
        ChatMessage assistantMsg = saveMessage("ASSISTANT", assistantReply.trim(), channel, latestProposalId);
        List<PendingAction> pendingActions = getPendingActions();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("userMessage", userMsg);
        result.put("assistantMessage", assistantMsg);
        result.put("pendingActions", pendingActions);
        return result;
    }

    /**
     * 按时间顺序返回最近会话记录与当前有效待确认提案。
     */
    public Map<String, Object> getMessages(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        expireOverduePendingActions();

        List<ChatMessage> messages = transactionTemplate.execute(status -> {
            List<ChatMessage> desc = chatMessageRepository.findAllByOrderByCreatedAtDescIdDesc(PageRequest.of(0, safeLimit));
            List<ChatMessage> asc = new ArrayList<>(desc);
            Collections.reverse(asc);
            return asc;
        });
        List<PendingAction> pending = getPendingActions();

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("messages", messages != null ? messages : List.of());
        res.put("pendingActions", pending);
        return res;
    }

    /**
     * 清空会话记录并将当前未决提案全部置为 EXPIRED。
     */
    public void clearMessages() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        transactionTemplate.executeWithoutResult(status -> {
            chatMessageRepository.deleteAll();
            List<PendingAction> pending = pendingActionRepository.findByStatusOrderByCreatedAtDescIdDesc("PENDING");
            for (PendingAction action : pending) {
                action.setStatus("EXPIRED");
                action.setResolvedAt(now);
            }
            if (!pending.isEmpty()) {
                pendingActionRepository.saveAll(pending);
            }
        });
    }

    /**
     * 查询当前所有未过期的 PENDING 提案（惰性刷新过期状态）。
     */
    public List<PendingAction> getPendingActions() {
        expireOverduePendingActions();
        List<PendingAction> list = transactionTemplate.execute(status ->
                pendingActionRepository.findByStatusOrderByCreatedAtDescIdDesc("PENDING"));
        return list != null ? list : List.of();
    }

    /**
     * 显式确认并执行指定提案（幂等与超时保护，外部 HTTP 提醒同步与快照刷新严格在 DB 事务外执行）。
     */
    public Map<String, Object> confirmAction(Long actionId, String rawChannel) {
        String channel = normalizeChannel(rawChannel);
        ConfirmExecution exec = transactionTemplate.execute(status -> executeConfirmInTransaction(actionId, channel));
        if (exec == null) {
            throw new ActionNotFoundException("未找到编号为 " + actionId + " 的提案");
        }
        if (exec.notFound) {
            throw new ActionNotFoundException(exec.errorMessage);
        }
        if (exec.conflict) {
            throw new ActionConflictException(exec.errorMessage);
        }

        // 在数据库事务外同步 QStash 云端提醒与 Redis 早报快照
        if (exec.reminderOp == ReminderOp.SYNC && exec.task != null) {
            wechatReminderService.syncWechatReminder(exec.task, exec.previousRemindAt, exec.previousStatus, exec.contentChanged);
            persistReminderMetadata(exec.task);
        } else if (exec.reminderOp == ReminderOp.CANCEL_TASKS && exec.tasksToCancel != null) {
            for (Task t : exec.tasksToCancel) {
                wechatReminderService.cancelWechatReminder(t, "CANCELLED");
            }
        }
        dailyBriefingService.syncBriefingSnapshot();

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("action", exec.action);
        res.put("task", exec.task);
        if (exec.project != null) {
            res.put("project", exec.project);
        }
        res.put("assistantMessage", exec.assistantMessage);
        return res;
    }

    /**
     * 显式拒绝并取消指定提案（重复操作或已过期返回 409 Conflict）。
     */
    public Map<String, Object> rejectAction(Long actionId, String rawChannel) {
        String channel = normalizeChannel(rawChannel);
        RejectExecution exec = transactionTemplate.execute(status -> {
            PendingAction action = pendingActionRepository.findById(actionId).orElse(null);
            if (action == null) {
                return RejectExecution.notFound("未找到编号为 " + actionId + " 的提案");
            }
            LocalDateTime now = LocalDateTime.now(SHANGHAI);
            if (!"PENDING".equals(action.getStatus())) {
                return RejectExecution.conflict("该提案已处理，当前状态为 " + action.getStatus());
            }
            if (action.getExpiresAt() != null && action.getExpiresAt().isBefore(now)) {
                action.setStatus("EXPIRED");
                action.setResolvedAt(now);
                pendingActionRepository.save(action);
                return RejectExecution.conflict("该提案已超过 15 分钟有效期，已自动失效");
            }

            action.setStatus("REJECTED");
            action.setResolvedAt(now);
            PendingAction saved = pendingActionRepository.save(action);

            ChatMessage msg = chatMessageRepository.save(new ChatMessage(
                    "ASSISTANT",
                    "已取消提案：" + saved.getSummary() + "，看板数据未做任何改动。",
                    channel,
                    saved.getId()
            ));
            return RejectExecution.ok(saved, msg);
        });

        if (exec == null || exec.notFound) {
            throw new ActionNotFoundException(exec != null ? exec.errorMessage : "未找到提案");
        }
        if (exec.conflict) {
            throw new ActionConflictException(exec.errorMessage);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("action", exec.action);
        res.put("assistantMessage", exec.assistantMessage);
        return res;
    }

    // ==================== 用户长期记忆 CRUD ====================

    public List<UserMemory> listMemories() {
        List<UserMemory> list = transactionTemplate.execute(status ->
                userMemoryRepository.findAllByOrderByUpdatedAtDescIdDesc());
        return list != null ? list : List.of();
    }

    public UserMemory saveMemory(String rawCategory, String rawContent, String rawSource) {
        if (rawContent == null || rawContent.isBlank()) {
            throw new IllegalArgumentException("记忆内容不能为空");
        }
        String content = rawContent.trim();
        if (content.length() > 1000) {
            content = content.substring(0, 1000);
        }
        String category = normalizeMemoryCategory(rawCategory);
        String source = (rawSource != null && "USER_CHAT".equalsIgnoreCase(rawSource.trim())) ? "USER_CHAT" : "MANUAL";
        String finalContent = content;

        return transactionTemplate.execute(status -> {
            Optional<UserMemory> existing = userMemoryRepository.findFirstByContentIgnoreCase(finalContent);
            if (existing.isPresent()) {
                UserMemory mem = existing.get();
                mem.setCategory(category);
                mem.setSource(source);
                mem.setUpdatedAt(LocalDateTime.now(SHANGHAI));
                return userMemoryRepository.save(mem);
            }

            List<UserMemory> all = userMemoryRepository.findAllByOrderByUpdatedAtDescIdDesc();
            if (all.size() >= MAX_MEMORIES) {
                List<UserMemory> toEvict = all.subList(MAX_MEMORIES - 1, all.size());
                userMemoryRepository.deleteAll(toEvict);
            }
            return userMemoryRepository.save(new UserMemory(category, finalContent, source));
        });
    }

    public boolean deleteMemory(Long id) {
        Boolean deleted = transactionTemplate.execute(status -> {
            if (!userMemoryRepository.existsById(id)) {
                return false;
            }
            userMemoryRepository.deleteById(id);
            return true;
        });
        return Boolean.TRUE.equals(deleted);
    }

    // ==================== 内部提案执行逻辑 ====================

    private ConfirmExecution executeConfirmInTransaction(Long actionId, String channel) {
        PendingAction action = pendingActionRepository.findById(actionId).orElse(null);
        if (action == null) {
            return ConfirmExecution.notFound("未找到编号为 " + actionId + " 的提案");
        }
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        if (!"PENDING".equals(action.getStatus())) {
            return ConfirmExecution.conflict("该提案已处理，当前状态为 " + action.getStatus());
        }
        if (action.getExpiresAt() != null && action.getExpiresAt().isBefore(now)) {
            action.setStatus("EXPIRED");
            action.setResolvedAt(now);
            pendingActionRepository.save(action);
            return ConfirmExecution.conflict("该提案已超过 15 分钟有效期，已自动失效");
        }

        JsonNode payload = parseJsonSafely(action.getPayloadJson());
        String type = action.getActionType();

        Task affectedTask = null;
        Project affectedProject = null;
        ReminderOp reminderOp = ReminderOp.NONE;
        String previousRemindAt = null;
        String previousStatus = null;
        boolean contentChanged = false;
        List<Task> tasksToCancel = null;

        switch (type) {
            case "CREATE_TASK" -> {
                String title = payload.path("title").asString("").trim();
                if (title.isBlank()) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                    pendingActionRepository.save(action);
                    return ConfirmExecution.conflict("提案参数无效：缺少任务标题");
                }
                Project project = resolveActiveProject(payload.get("projectId"));
                if (project == null) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                    pendingActionRepository.save(action);
                    return ConfirmExecution.conflict("目标项目不存在或已被移入回收站，无法创建任务");
                }
                String taskStatus = normalizeTaskStatus(payload.path("status").asString("TODO"));
                Task created = new Task(title, taskStatus, normalizeNullable(payload.get("dueDate")), project);
                created.setDescription(normalizeNullable(payload.get("description")));
                created.setWechatRemindAt(normalizeNullable(payload.get("wechatRemindAt")));
                created.setCreatedAt(now);
                created.setRescheduleCount(0);
                if ("DONE".equals(taskStatus)) {
                    created.setCompletedAt(now);
                }
                affectedTask = taskRepository.save(created);
                affectedTask.getProject().getName();
                reminderOp = ReminderOp.SYNC;
            }
            case "UPDATE_TASK" -> {
                Task existing = action.getTargetId() != null
                        ? taskRepository.findActiveByIdWithProject(action.getTargetId()).orElse(null)
                        : null;
                if (existing == null) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                    pendingActionRepository.save(action);
                    return ConfirmExecution.conflict("目标任务不存在或已被删除，提案已失效");
                }
                previousRemindAt = existing.getWechatRemindAt();
                previousStatus = existing.getStatus();
                String prevTitle = existing.getTitle();
                String prevDesc = existing.getDescription();
                String prevDue = existing.getDueDate();
                Long prevProjectId = existing.getProjectId();

                if (payload.has("title") && !payload.get("title").isNull()) {
                    String nextTitle = payload.get("title").asString("").trim();
                    if (!nextTitle.isBlank()) {
                        existing.setTitle(nextTitle);
                    }
                }
                if (payload.has("description")) {
                    existing.setDescription(normalizeNullable(payload.get("description")));
                }
                if (payload.has("status") && !payload.get("status").isNull()) {
                    String nextStatus = normalizeTaskStatus(payload.get("status").asString(""));
                    applyStatusChange(existing, nextStatus, now);
                }
                if (payload.has("dueDate")) {
                    String nextDue = normalizeNullable(payload.get("dueDate"));
                    existing.setDueDate(nextDue);
                    if (prevDue != null && nextDue != null && !Objects.equals(prevDue, nextDue)) {
                        existing.setRescheduleCount(existing.getRescheduleCount() + 1);
                    }
                }
                if (payload.has("wechatRemindAt")) {
                    existing.setWechatRemindAt(normalizeNullable(payload.get("wechatRemindAt")));
                }
                if (payload.has("projectId") && !payload.get("projectId").isNull() && payload.get("projectId").canConvertToLong()) {
                    Project nextProject = projectRepository.findByIdAndDeletedAtIsNull(payload.get("projectId").asLong()).orElse(null);
                    if (nextProject == null) {
                        return ConfirmExecution.conflict("目标项目不存在或已被删除");
                    }
                    existing.setProject(nextProject);
                }

                contentChanged = !Objects.equals(prevTitle, existing.getTitle())
                        || !Objects.equals(prevDesc, existing.getDescription())
                        || !Objects.equals(prevDue, existing.getDueDate())
                        || !Objects.equals(prevProjectId, existing.getProjectId());

                affectedTask = taskRepository.save(existing);
                if (affectedTask.getProject() != null) {
                    affectedTask.getProject().getName();
                }
                reminderOp = ReminderOp.SYNC;
            }
            case "COMPLETE_TASK" -> {
                Task existing = action.getTargetId() != null
                        ? taskRepository.findActiveByIdWithProject(action.getTargetId()).orElse(null)
                        : null;
                if (existing == null) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                    pendingActionRepository.save(action);
                    return ConfirmExecution.conflict("目标任务不存在或已被删除，提案已失效");
                }
                applyStatusChange(existing, "DONE", now);
                Task snapshotForCancel = copyForReminderCancel(existing);
                existing.setWechatScheduleId(null);
                existing.setWechatRemindStatus("CANCELLED");
                affectedTask = taskRepository.save(existing);
                tasksToCancel = List.of(snapshotForCancel);
                reminderOp = ReminderOp.CANCEL_TASKS;
            }
            case "TRASH_TASK" -> {
                Task existing = action.getTargetId() != null
                        ? taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(action.getTargetId()).orElse(null)
                        : null;
                if (existing == null) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                    pendingActionRepository.save(action);
                    return ConfirmExecution.conflict("目标任务不存在或已在回收站，提案已失效");
                }
                Task snapshotForCancel = copyForReminderCancel(existing);
                existing.setDeletedAt(now);
                existing.setWechatScheduleId(null);
                existing.setWechatRemindStatus("CANCELLED");
                affectedTask = taskRepository.save(existing);
                tasksToCancel = List.of(snapshotForCancel);
                reminderOp = ReminderOp.CANCEL_TASKS;
            }
            case "UPDATE_PROJECT" -> {
                Project existing = action.getTargetId() != null
                        ? projectRepository.findByIdAndDeletedAtIsNull(action.getTargetId()).orElse(null)
                        : null;
                if (existing == null) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                    pendingActionRepository.save(action);
                    return ConfirmExecution.conflict("目标项目不存在或已被删除，提案已失效");
                }
                if (payload.has("name") && !payload.get("name").isNull()) {
                    String nextName = payload.get("name").asString("").trim();
                    if (!nextName.isBlank()) {
                        existing.setName(nextName);
                    }
                }
                if (payload.has("icon") && !payload.get("icon").isNull()) {
                    String nextIcon = payload.get("icon").asString("").trim();
                    if (!nextIcon.isBlank()) {
                        existing.setIcon(nextIcon);
                    }
                }
                affectedProject = projectRepository.save(existing);
            }
            case "TRASH_PROJECT" -> {
                Project existing = action.getTargetId() != null
                        ? projectRepository.findByIdAndDeletedAtIsNull(action.getTargetId()).orElse(null)
                        : null;
                if (existing == null) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                    pendingActionRepository.save(action);
                    return ConfirmExecution.conflict("目标项目不存在或已在回收站，提案已失效");
                }
                List<Task> projectTasks = taskRepository.findByProject_Id(existing.getId());
                tasksToCancel = projectTasks.stream().map(this::copyForReminderCancel).toList();
                existing.setDeletedAt(now);
                affectedProject = projectRepository.save(existing);
                for (Task t : projectTasks) {
                    t.setWechatScheduleId(null);
                    t.setWechatRemindStatus("CANCELLED");
                    taskRepository.save(t);
                }
                reminderOp = ReminderOp.CANCEL_TASKS;
            }
            default -> {
                return ConfirmExecution.conflict("不支持的提案动作类型：" + type);
            }
        }

        action.setStatus("CONFIRMED");
        action.setResolvedAt(now);
        PendingAction savedAction = pendingActionRepository.save(action);

        ChatMessage assistantMsg = chatMessageRepository.save(new ChatMessage(
                "ASSISTANT",
                "已确认并执行：" + savedAction.getSummary(),
                channel,
                savedAction.getId()
        ));

        return ConfirmExecution.ok(
                savedAction,
                affectedTask,
                affectedProject,
                assistantMsg,
                reminderOp,
                previousRemindAt,
                previousStatus,
                contentChanged,
                tasksToCancel
        );
    }

    // ==================== Tool Calling 分发与实现 ====================

    private String executeTool(String toolName, String argumentsJson, List<PendingAction> createdProposals) {
        JsonNode args = parseJsonSafely(argumentsJson);
        try {
            Object result = switch (toolName) {
                case "query_tasks" -> toolQueryTasks(args);
                case "check_schedule_conflicts" -> toolCheckScheduleConflicts(args);
                case "get_habit_insights" -> toolGetHabitInsights();
                case "save_user_memory" -> toolSaveUserMemory(args);
                case "list_user_memories" -> toolListUserMemories();
                case "propose_create_task" -> toolProposeCreateTask(args, createdProposals);
                case "propose_update_task" -> toolProposeUpdateTask(args, createdProposals);
                case "propose_complete_task" -> toolProposeCompleteTask(args, createdProposals);
                case "propose_trash_task" -> toolProposeTrashTask(args, createdProposals);
                case "propose_update_project" -> toolProposeUpdateProject(args, createdProposals);
                case "propose_trash_project" -> toolProposeTrashProject(args, createdProposals);
                default -> Map.of("error", "未知工具：" + toolName);
            };
            return objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            log.warn("执行管家工具 {} 失败: {}", toolName, e.getMessage());
            return objectMapper.writeValueAsString(Map.of("error", e.getMessage() != null ? e.getMessage() : "工具执行异常"));
        }
    }

    private Map<String, Object> toolQueryTasks(JsonNode args) {
        Long projectId = (args.has("projectId") && args.get("projectId").canConvertToLong())
                ? args.get("projectId").asLong() : null;
        String statusFilter = normalizeNullable(args.get("status"));
        String keyword = normalizeNullable(args.get("keyword"));
        String dateFrom = normalizeNullable(args.get("dateFrom"));
        String dateTo = normalizeNullable(args.get("dateTo"));

        List<Map<String, Object>> matched = transactionTemplate.execute(st ->
                taskRepository.findActiveTasksWithProject().stream()
                        .filter(t -> projectId == null || Objects.equals(t.getProjectId(), projectId))
                        .filter(t -> statusFilter == null || statusFilter.equalsIgnoreCase(t.getStatus()))
                        .filter(t -> {
                            if (keyword == null) return true;
                            String kw = keyword.toLowerCase(Locale.ROOT);
                            boolean inTitle = t.getTitle() != null && t.getTitle().toLowerCase(Locale.ROOT).contains(kw);
                            boolean inDesc = t.getDescription() != null && t.getDescription().toLowerCase(Locale.ROOT).contains(kw);
                            return inTitle || inDesc;
                        })
                        .filter(t -> {
                            if (dateFrom == null && dateTo == null) return true;
                            if (t.getDueDate() == null || t.getDueDate().isBlank()) return false;
                            String taskDay = t.getDueDate().length() >= 10 ? t.getDueDate().substring(0, 10) : t.getDueDate();
                            if (dateFrom != null && taskDay.compareTo(dateFrom.substring(0, Math.min(10, dateFrom.length()))) < 0) {
                                return false;
                            }
                            if (dateTo != null && taskDay.compareTo(dateTo.substring(0, Math.min(10, dateTo.length()))) > 0) {
                                return false;
                            }
                            return true;
                        })
                        .sorted(Comparator.comparing(t -> t.getDueDate() != null ? t.getDueDate() : "9999"))
                        .map(this::taskToSnapshotMap)
                        .toList()
        );
        List<Map<String, Object>> safe = matched != null ? matched : List.of();
        return Map.of("count", safe.size(), "tasks", safe);
    }

    private Map<String, Object> toolCheckScheduleConflicts(JsonNode args) {
        String dateStr = normalizeNullable(args.get("date"));
        LocalDate targetDate;
        try {
            targetDate = (dateStr != null) ? LocalDate.parse(dateStr.substring(0, Math.min(10, dateStr.length())), DAY_FMT)
                    : LocalDate.now(SHANGHAI);
        } catch (Exception e) {
            targetDate = LocalDate.now(SHANGHAI);
        }
        String dayPrefix = targetDate.format(DAY_FMT);
        String timeStr = normalizeNullable(args.get("time"));
        int windowMinutes = args.has("windowMinutes") && args.get("windowMinutes").canConvertToInt()
                ? Math.max(15, Math.min(args.get("windowMinutes").asInt(60), 240))
                : 60;

        LocalDateTime targetDateTime = null;
        if (timeStr != null && timeStr.matches("\\d{2}:\\d{2}")) {
            try {
                targetDateTime = LocalDateTime.of(targetDate, LocalTime.parse(timeStr));
            } catch (Exception ignored) {
            }
        }

        List<Task> dayTasks = transactionTemplate.execute(st ->
                taskRepository.findActiveTasksWithProject().stream()
                        .filter(t -> !"DONE".equalsIgnoreCase(t.getStatus()))
                        .filter(t -> t.getDueDate() != null && t.getDueDate().startsWith(dayPrefix))
                        .sorted(Comparator.comparing(Task::getDueDate))
                        .toList()
        );
        List<Task> safeDayTasks = dayTasks != null ? dayTasks : List.of();

        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<LocalTime> busyTimes = new ArrayList<>();

        for (Task t : safeDayTasks) {
            LocalDateTime taskDt = parseTaskDateTime(t.getDueDate());
            if (taskDt != null) {
                busyTimes.add(taskDt.toLocalTime());
                if (targetDateTime != null) {
                    long diffMinutes = Math.abs(Duration.between(targetDateTime, taskDt).toMinutes());
                    if (diffMinutes <= windowMinutes) {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("taskId", t.getId());
                        c.put("title", t.getTitle());
                        c.put("dueDate", t.getDueDate());
                        c.put("minutesApart", diffMinutes);
                        conflicts.add(c);
                    }
                }
            }
        }

        // 若未指定具体时刻，检查当天两两任务是否在 60 分钟内撞车
        if (targetDateTime == null && safeDayTasks.size() >= 2) {
            for (int i = 0; i < safeDayTasks.size() - 1; i++) {
                LocalDateTime dt1 = parseTaskDateTime(safeDayTasks.get(i).getDueDate());
                LocalDateTime dt2 = parseTaskDateTime(safeDayTasks.get(i + 1).getDueDate());
                if (dt1 != null && dt2 != null) {
                    long diff = Math.abs(Duration.between(dt1, dt2).toMinutes());
                    if (diff <= windowMinutes) {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("taskA", safeDayTasks.get(i).getTitle());
                        c.put("dueA", safeDayTasks.get(i).getDueDate());
                        c.put("taskB", safeDayTasks.get(i + 1).getTitle());
                        c.put("dueB", safeDayTasks.get(i + 1).getDueDate());
                        c.put("minutesApart", diff);
                        conflicts.add(c);
                    }
                }
            }
        }

        // 计算 09:00 ~ 21:00 之间的推荐空闲 1 小时窗口
        List<String> freeSlots = new ArrayList<>();
        for (int hour = 9; hour <= 20; hour++) {
            LocalTime slotStart = LocalTime.of(hour, 0);
            boolean overlaps = busyTimes.stream().anyMatch(bt ->
                    Math.abs(Duration.between(slotStart, bt).toMinutes()) < 60);
            if (!overlaps) {
                freeSlots.add(String.format("%02d:00-%02d:00", hour, hour + 1));
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("date", dayPrefix);
        res.put("checkedTime", timeStr);
        res.put("taskCountOnDate", safeDayTasks.size());
        res.put("hasConflict", !conflicts.isEmpty());
        res.put("conflicts", conflicts);
        res.put("tasksOnDate", safeDayTasks.stream().map(this::taskToSnapshotMap).toList());
        res.put("suggestedFreeSlots", freeSlots.stream().limit(6).toList());
        return res;
    }

    private Map<String, Object> toolGetHabitInsights() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        return transactionTemplate.execute(st -> {
            List<Task> active = taskRepository.findActiveTasksWithProject();
            int totalActive = active.size();
            int completedCount = 0;
            int totalReschedules = 0;
            int morning = 0;
            int afternoon = 0;
            int evening = 0;
            int lateNight = 0;

            List<Map<String, Object>> overdueTasks = new ArrayList<>();
            List<Map<String, Object>> highRescheduleTasks = new ArrayList<>();

            for (Task t : active) {
                int rc = t.getRescheduleCount();
                totalReschedules += rc;
                if (rc > 0) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", t.getId());
                    item.put("title", t.getTitle());
                    item.put("rescheduleCount", rc);
                    item.put("status", t.getStatus());
                    highRescheduleTasks.add(item);
                }

                if ("DONE".equalsIgnoreCase(t.getStatus())) {
                    completedCount++;
                    if (t.getCompletedAt() != null) {
                        int h = t.getCompletedAt().getHour();
                        if (h >= 6 && h < 12) morning++;
                        else if (h >= 12 && h < 18) afternoon++;
                        else if (h >= 18) evening++;
                        else lateNight++;
                    }
                } else {
                    LocalDateTime due = parseTaskDateTime(t.getDueDate());
                    if (due != null && due.isBefore(now)) {
                        overdueTasks.add(Map.of(
                                "id", t.getId(),
                                "title", t.getTitle(),
                                "dueDate", t.getDueDate()
                        ));
                    }
                }
            }

            highRescheduleTasks.sort((a, b) -> Integer.compare((int) b.get("rescheduleCount"), (int) a.get("rescheduleCount")));

            Map<String, Integer> completionTimeDistribution = new LinkedHashMap<>();
            completionTimeDistribution.put("morning_06_11", morning);
            completionTimeDistribution.put("afternoon_12_17", afternoon);
            completionTimeDistribution.put("evening_18_23", evening);
            completionTimeDistribution.put("lateNight_00_05", lateNight);

            Map<String, Object> insights = new LinkedHashMap<>();
            insights.put("totalTasks", totalActive);
            insights.put("completedTasks", completedCount);
            insights.put("overdueCount", overdueTasks.size());
            insights.put("overdueTasks", overdueTasks);
            insights.put("totalReschedules", totalReschedules);
            insights.put("frequentlyRescheduledTasks", highRescheduleTasks.stream().limit(5).toList());
            insights.put("completionTimeDistribution", completionTimeDistribution);
            return insights;
        });
    }

    private Map<String, Object> toolSaveUserMemory(JsonNode args) {
        String content = args.path("content").asString("").trim();
        String category = args.path("category").asString("GENERAL");
        UserMemory saved = saveMemory(category, content, "USER_CHAT");
        return Map.of("saved", true, "memory", saved);
    }

    private Map<String, Object> toolListUserMemories() {
        List<UserMemory> memories = listMemories();
        return Map.of("count", memories.size(), "memories", memories);
    }

    private Map<String, Object> toolProposeCreateTask(JsonNode args, List<PendingAction> createdProposals) {
        String title = args.path("title").asString("").trim();
        if (title.isBlank()) {
            return Map.of("error", "创建任务必须提供非空 title");
        }

        PendingAction proposal = transactionTemplate.execute(st -> {
            Project project = resolveActiveProject(args.get("projectId"));
            if (project == null) {
                return null;
            }
            String status = normalizeTaskStatus(args.path("status").asString("TODO"));
            String dueDate = normalizeNullable(args.get("dueDate"));
            String description = normalizeNullable(args.get("description"));
            String wechatRemindAt = normalizeNullable(args.get("wechatRemindAt"));

            Map<String, Object> after = new LinkedHashMap<>();
            after.put("title", title);
            after.put("description", description);
            after.put("status", status);
            after.put("dueDate", dueDate);
            after.put("wechatRemindAt", wechatRemindAt);
            after.put("projectId", project.getId());
            after.put("projectName", project.getName());

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", title);
            payload.put("description", description);
            payload.put("status", status);
            payload.put("dueDate", dueDate);
            payload.put("wechatRemindAt", wechatRemindAt);
            payload.put("projectId", project.getId());

            String summary = "新建任务「" + title + "」（项目：" + project.getName()
                    + (dueDate != null ? "，截止：" + dueDate.replace('T', ' ') : "") + "）";

            return createPendingAction("CREATE_TASK", null, summary, Map.of(), after, payload);
        });

        if (proposal == null) {
            return Map.of("error", "找不到可用的活跃项目，无法生成新建任务提案");
        }
        createdProposals.add(proposal);
        return proposalToolResult(proposal);
    }

    private Map<String, Object> toolProposeUpdateTask(JsonNode args, List<PendingAction> createdProposals) {
        if (!args.has("taskId") || !args.get("taskId").canConvertToLong()) {
            return Map.of("error", "请提供有效的 taskId");
        }
        long taskId = args.get("taskId").asLong();

        PendingAction proposal = transactionTemplate.execute(st -> {
            Task existing = taskRepository.findActiveByIdWithProject(taskId).orElse(null);
            if (existing == null) {
                return null;
            }
            Map<String, Object> before = taskToSnapshotMap(existing);
            Map<String, Object> after = new LinkedHashMap<>(before);
            Map<String, Object> payload = new LinkedHashMap<>();
            List<String> changeNotes = new ArrayList<>();

            if (args.has("title") && !args.get("title").isNull() && !args.get("title").asString("").isBlank()) {
                String nextTitle = args.get("title").asString("").trim();
                after.put("title", nextTitle);
                payload.put("title", nextTitle);
                changeNotes.add("标题改为「" + nextTitle + "」");
            }
            if (args.has("description")) {
                String nextDesc = normalizeNullable(args.get("description"));
                after.put("description", nextDesc);
                payload.put("description", nextDesc);
                changeNotes.add("更新备注");
            }
            if (args.has("status") && !args.get("status").isNull() && !args.get("status").asString("").isBlank()) {
                String nextStatus = normalizeTaskStatus(args.get("status").asString(""));
                after.put("status", nextStatus);
                payload.put("status", nextStatus);
                changeNotes.add("状态改为 " + nextStatus);
            }
            if (args.has("dueDate")) {
                String nextDue = normalizeNullable(args.get("dueDate"));
                after.put("dueDate", nextDue);
                payload.put("dueDate", nextDue);
                changeNotes.add("截止时间改为 " + (nextDue != null ? nextDue.replace('T', ' ') : "无"));
            }
            if (args.has("wechatRemindAt")) {
                String nextRemind = normalizeNullable(args.get("wechatRemindAt"));
                after.put("wechatRemindAt", nextRemind);
                payload.put("wechatRemindAt", nextRemind);
                changeNotes.add("提醒时间改为 " + (nextRemind != null ? nextRemind.replace('T', ' ') : "取消提醒"));
            }
            if (args.has("projectId") && !args.get("projectId").isNull() && args.get("projectId").canConvertToLong()) {
                Project targetProject = projectRepository.findByIdAndDeletedAtIsNull(args.get("projectId").asLong()).orElse(null);
                if (targetProject != null) {
                    after.put("projectId", targetProject.getId());
                    after.put("projectName", targetProject.getName());
                    payload.put("projectId", targetProject.getId());
                    changeNotes.add("移至项目「" + targetProject.getName() + "」");
                }
            }

            String summary = "修改任务「" + existing.getTitle() + "」："
                    + (changeNotes.isEmpty() ? "更新任务属性" : String.join("，", changeNotes));
            return createPendingAction("UPDATE_TASK", existing.getId(), summary, before, after, payload);
        });

        if (proposal == null) {
            return Map.of("error", "未找到 ID 为 " + taskId + " 的活跃任务");
        }
        createdProposals.add(proposal);
        return proposalToolResult(proposal);
    }

    private Map<String, Object> toolProposeCompleteTask(JsonNode args, List<PendingAction> createdProposals) {
        if (!args.has("taskId") || !args.get("taskId").canConvertToLong()) {
            return Map.of("error", "请提供有效的 taskId");
        }
        long taskId = args.get("taskId").asLong();

        PendingAction proposal = transactionTemplate.execute(st -> {
            Task existing = taskRepository.findActiveByIdWithProject(taskId).orElse(null);
            if (existing == null) {
                return null;
            }
            Map<String, Object> before = taskToSnapshotMap(existing);
            Map<String, Object> after = new LinkedHashMap<>(before);
            after.put("status", "DONE");
            String summary = "标记任务「" + existing.getTitle() + "」为已完成";
            return createPendingAction("COMPLETE_TASK", existing.getId(), summary, before, after, Map.of("status", "DONE"));
        });

        if (proposal == null) {
            return Map.of("error", "未找到 ID 为 " + taskId + " 的活跃任务");
        }
        createdProposals.add(proposal);
        return proposalToolResult(proposal);
    }

    private Map<String, Object> toolProposeTrashTask(JsonNode args, List<PendingAction> createdProposals) {
        if (!args.has("taskId") || !args.get("taskId").canConvertToLong()) {
            return Map.of("error", "请提供有效的 taskId");
        }
        long taskId = args.get("taskId").asLong();

        PendingAction proposal = transactionTemplate.execute(st -> {
            Task existing = taskRepository.findActiveByIdWithProject(taskId).orElse(null);
            if (existing == null) {
                return null;
            }
            Map<String, Object> before = taskToSnapshotMap(existing);
            Map<String, Object> after = new LinkedHashMap<>(before);
            after.put("deleted", true);
            String summary = "将任务「" + existing.getTitle() + "」移入回收站";
            return createPendingAction("TRASH_TASK", existing.getId(), summary, before, after, Map.of("deleted", true));
        });

        if (proposal == null) {
            return Map.of("error", "未找到 ID 为 " + taskId + " 的活跃任务");
        }
        createdProposals.add(proposal);
        return proposalToolResult(proposal);
    }

    private Map<String, Object> toolProposeUpdateProject(JsonNode args, List<PendingAction> createdProposals) {
        if (!args.has("projectId") || !args.get("projectId").canConvertToLong()) {
            return Map.of("error", "请提供有效的 projectId");
        }
        long projectId = args.get("projectId").asLong();

        PendingAction proposal = transactionTemplate.execute(st -> {
            Project existing = projectRepository.findByIdAndDeletedAtIsNull(projectId).orElse(null);
            if (existing == null) {
                return null;
            }
            Map<String, Object> before = Map.of("id", existing.getId(), "name", existing.getName(), "icon", existing.getIcon());
            Map<String, Object> after = new LinkedHashMap<>(before);
            Map<String, Object> payload = new LinkedHashMap<>();
            if (args.has("name") && !args.get("name").isNull() && !args.get("name").asString("").isBlank()) {
                String nextName = args.get("name").asString("").trim();
                after.put("name", nextName);
                payload.put("name", nextName);
            }
            if (args.has("icon") && !args.get("icon").isNull() && !args.get("icon").asString("").isBlank()) {
                String nextIcon = args.get("icon").asString("").trim();
                after.put("icon", nextIcon);
                payload.put("icon", nextIcon);
            }
            String summary = "更新项目「" + existing.getName() + "」信息";
            return createPendingAction("UPDATE_PROJECT", existing.getId(), summary, before, after, payload);
        });

        if (proposal == null) {
            return Map.of("error", "未找到 ID 为 " + projectId + " 的活跃项目");
        }
        createdProposals.add(proposal);
        return proposalToolResult(proposal);
    }

    private Map<String, Object> toolProposeTrashProject(JsonNode args, List<PendingAction> createdProposals) {
        if (!args.has("projectId") || !args.get("projectId").canConvertToLong()) {
            return Map.of("error", "请提供有效的 projectId");
        }
        long projectId = args.get("projectId").asLong();

        PendingAction proposal = transactionTemplate.execute(st -> {
            Project existing = projectRepository.findByIdAndDeletedAtIsNull(projectId).orElse(null);
            if (existing == null) {
                return null;
            }
            Map<String, Object> before = Map.of("id", existing.getId(), "name", existing.getName(), "icon", existing.getIcon());
            Map<String, Object> after = new LinkedHashMap<>(before);
            after.put("deleted", true);
            String summary = "将项目「" + existing.getName() + "」移入回收站";
            return createPendingAction("TRASH_PROJECT", existing.getId(), summary, before, after, Map.of("deleted", true));
        });

        if (proposal == null) {
            return Map.of("error", "未找到 ID 为 " + projectId + " 的活跃项目");
        }
        createdProposals.add(proposal);
        return proposalToolResult(proposal);
    }

    // ==================== 辅助方法 ====================

    private PendingAction createPendingAction(
            String actionType,
            Long targetId,
            String summary,
            Map<String, Object> beforeMap,
            Map<String, Object> afterMap,
            Map<String, Object> payloadMap
    ) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        PendingAction action = new PendingAction();
        action.setActionType(actionType);
        action.setTargetId(targetId);
        action.setSummary(summary);
        action.setBeforeJson(objectMapper.writeValueAsString(beforeMap));
        action.setAfterJson(objectMapper.writeValueAsString(afterMap));
        action.setPayloadJson(objectMapper.writeValueAsString(payloadMap));
        action.setStatus("PENDING");
        action.setCreatedAt(now);
        action.setExpiresAt(now.plusMinutes(PENDING_TTL_MINUTES));
        return pendingActionRepository.save(action);
    }

    private Map<String, Object> proposalToolResult(PendingAction proposal) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("pendingActionId", proposal.getId());
        res.put("status", proposal.getStatus());
        res.put("summary", proposal.getSummary());
        res.put("expiresAt", proposal.getExpiresAt().toString());
        res.put("instruction", "已生成待确认提案（尚未真正修改数据库），请向用户简明展示变更内容并请其点击确认或回复「确认」/「1」。");
        return res;
    }

    private void expireOverduePendingActions() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        transactionTemplate.executeWithoutResult(status -> {
            List<PendingAction> overdue = pendingActionRepository.findByStatusAndExpiresAtBefore("PENDING", now);
            if (!overdue.isEmpty()) {
                for (PendingAction action : overdue) {
                    action.setStatus("EXPIRED");
                    action.setResolvedAt(now);
                }
                pendingActionRepository.saveAll(overdue);
            }
        });
    }

    private ChatMessage saveMessage(String role, String content, String channel, Long pendingActionId) {
        return transactionTemplate.execute(status ->
                chatMessageRepository.save(new ChatMessage(role, content, channel, pendingActionId)));
    }

    private List<Map<String, Object>> buildInitialLlmMessages(String currentUserText) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        String[] cnWeek = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        StringBuilder calendarRef = new StringBuilder();
        for (int i = 0; i < 14; i++) {
            LocalDateTime d = now.plusDays(i);
            String prefix = i == 0 ? "今天" : (i == 1 ? "明天" : (i == 2 ? "后天" : ("+" + i + "天")));
            if (i > 0) calendarRef.append("，");
            calendarRef.append(prefix).append("=").append(d.format(DAY_FMT))
                    .append("(").append(cnWeek[d.getDayOfWeek().getValue()]).append(")");
        }

        Map<String, Object> ctx = transactionTemplate.execute(status -> {
            List<Project> projects = projectRepository.findByDeletedAtIsNull();
            List<UserMemory> memories = userMemoryRepository.findAllByOrderByUpdatedAtDescIdDesc();
            List<ChatMessage> recentDesc = chatMessageRepository.findAllByOrderByCreatedAtDescIdDesc(PageRequest.of(0, 12));
            List<ChatMessage> recentAsc = new ArrayList<>(recentDesc);
            Collections.reverse(recentAsc);

            Map<String, Object> map = new LinkedHashMap<>();
            map.put("projects", projects.stream().map(p -> p.getId() + ":" + p.getName()).collect(Collectors.joining(", ")));
            map.put("memories", memories.stream().limit(20)
                    .map(m -> "[" + m.getCategory() + "] " + m.getContent())
                    .collect(Collectors.joining("\n")));
            map.put("history", recentAsc);
            return map;
        });

        String projectsText = ctx != null ? (String) ctx.get("projects") : "";
        String memoriesText = ctx != null ? (String) ctx.get("memories") : "";

        String systemPrompt = """
                你是 ActiDuo 私人日程与工作管家，主人叫「小猪」。语气自然、简洁、务实。
                当前精确北京时间：%s（%s）。
                未来14天公历对照表：[%s]。
                当前活跃项目（id:名称）：[%s]。
                已记住的主人偏好与习惯：
                %s

                核心工作准则：
                1. 查询任务、检查日程撞车、分析习惯画像或读写偏好记忆时，直接调用对应的只读/记忆工具。
                2. 任何对任务或项目的新建、修改、完成、移入回收站操作，必须调用 propose_* 系列工具生成待确认提案，严禁声称已经直接修改完成；必须在回复中清晰说明提案内容，并引导用户点击「确认」按钮或回复「确认」/「1」（回复「取消」/「2」放弃）。
                3. 时间格式统一使用 yyyy-MM-dd'T'HH:mm（北京时间 Asia/Shanghai）。
                """.formatted(
                now.format(DT_FMT),
                cnWeek[now.getDayOfWeek().getValue()],
                calendarRef,
                projectsText,
                memoriesText.isBlank() ? "暂无记录" : memoriesText
        );

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));

        @SuppressWarnings("unchecked")
        List<ChatMessage> history = ctx != null ? (List<ChatMessage>) ctx.get("history") : List.of();
        for (ChatMessage m : history) {
            if ("USER".equalsIgnoreCase(m.getRole())) {
                messages.add(Map.of("role", "user", "content", m.getContent()));
            } else if ("ASSISTANT".equalsIgnoreCase(m.getRole())) {
                messages.add(Map.of("role", "assistant", "content", m.getContent()));
            }
        }
        // 确保当前用户消息位于末尾
        if (history.isEmpty() || !Objects.equals(history.get(history.size() - 1).getContent(), currentUserText)) {
            messages.add(Map.of("role", "user", "content", currentUserText));
        }
        return messages;
    }

    private Project resolveActiveProject(JsonNode projectIdNode) {
        if (projectIdNode != null && !projectIdNode.isNull() && projectIdNode.canConvertToLong()) {
            Optional<Project> found = projectRepository.findByIdAndDeletedAtIsNull(projectIdNode.asLong());
            if (found.isPresent()) {
                return found.get();
            }
        }
        List<Project> all = projectRepository.findByDeletedAtIsNull();
        return all.isEmpty() ? null : all.get(0);
    }

    private void persistReminderMetadata(Task task) {
        Long taskId = task.getId();
        String scheduleId = task.getWechatScheduleId();
        String remindStatus = task.getWechatRemindStatus();
        transactionTemplate.executeWithoutResult(status ->
                taskRepository.findById(taskId).ifPresent(entity -> {
                    entity.setWechatScheduleId(scheduleId);
                    entity.setWechatRemindStatus(remindStatus);
                    taskRepository.save(entity);
                }));
    }

    private Task copyForReminderCancel(Task source) {
        Task copy = new Task();
        copy.setId(source.getId());
        copy.setWechatScheduleId(source.getWechatScheduleId());
        copy.setWechatRemindStatus(source.getWechatRemindStatus());
        return copy;
    }

    private Map<String, Object> taskToSnapshotMap(Task t) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", t.getId());
        map.put("title", t.getTitle());
        map.put("description", t.getDescription());
        map.put("status", t.getStatus());
        map.put("dueDate", t.getDueDate());
        map.put("wechatRemindAt", t.getWechatRemindAt());
        map.put("projectId", t.getProjectId());
        map.put("projectName", t.getProject() != null ? t.getProject().getName() : null);
        map.put("rescheduleCount", t.getRescheduleCount());
        return map;
    }

    private void applyStatusChange(Task task, String nextStatus, LocalDateTime now) {
        boolean wasDone = "DONE".equalsIgnoreCase(task.getStatus());
        boolean isNowDone = "DONE".equalsIgnoreCase(nextStatus);
        task.setStatus(nextStatus);
        if (!wasDone && isNowDone) {
            task.setCompletedAt(now);
        } else if (wasDone && !isNowDone) {
            task.setCompletedAt(null);
        }
    }

    private LocalDateTime parseTaskDateTime(String dueDate) {
        if (dueDate == null || dueDate.isBlank()) {
            return null;
        }
        try {
            String normalized = dueDate.trim().replace(' ', 'T');
            if (normalized.length() >= 16) {
                return LocalDateTime.parse(normalized.substring(0, 16), DT_FMT);
            }
            if (normalized.length() == 10) {
                return LocalDate.parse(normalized, DAY_FMT).atStartOfDay();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private JsonNode parseJsonSafely(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    private String normalizeNullable(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String val = node.asString("").trim();
        return val.isBlank() ? null : val;
    }

    private String normalizeChannel(String rawChannel) {
        if (rawChannel != null && "WECHAT".equalsIgnoreCase(rawChannel.trim())) {
            return "WECHAT";
        }
        return "WEB";
    }

    private String normalizeTaskStatus(String raw) {
        if (raw == null || raw.isBlank()) return "TODO";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if ("TODO".equals(upper) || "IN_PROGRESS".equals(upper) || "DONE".equals(upper)) {
            return upper;
        }
        return "TODO";
    }

    private String normalizeMemoryCategory(String raw) {
        if (raw == null || raw.isBlank()) return "GENERAL";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return VALID_MEMORY_CATEGORIES.contains(upper) ? upper : "GENERAL";
    }

    private List<Map<String, Object>> buildToolDefinitions() {
        return List.of(
                toolDef("query_tasks", "查询当前活跃任务（自动排除已软删任务和软删项目下的任务）", Map.of(
                        "projectId", prop("integer", "可选，按项目 ID 过滤"),
                        "status", prop("string", "可选，TODO / IN_PROGRESS / DONE"),
                        "keyword", prop("string", "可选，标题或备注关键词"),
                        "dateFrom", prop("string", "可选，起始日期 yyyy-MM-dd"),
                        "dateTo", prop("string", "可选，截止日期 yyyy-MM-dd")
                ), List.of()),
                toolDef("check_schedule_conflicts", "检查指定日期与时间附近的排期密度、撞车任务与推荐空闲时段", Map.of(
                        "date", prop("string", "日期 yyyy-MM-dd"),
                        "time", prop("string", "可选，具体时刻 HH:mm"),
                        "windowMinutes", prop("integer", "可选，冲突判定窗口分钟数，默认 60")
                ), List.of("date")),
                toolDef("get_habit_insights", "基于真实任务数据计算完成时段分布、高频改期任务与逾期统计", Map.of(), List.of()),
                toolDef("save_user_memory", "记录用户的长期日程习惯、提醒偏好或生活约束", Map.of(
                        "category", prop("string", "HABIT / PREFERENCE / SCHEDULE / GENERAL"),
                        "content", prop("string", "要记住的偏好内容")
                ), List.of("content")),
                toolDef("list_user_memories", "读取已保存的用户长期记忆与偏好列表", Map.of(), List.of()),
                toolDef("propose_create_task", "生成新建任务的待确认提案（不会直接写库）", Map.of(
                        "title", prop("string", "任务标题"),
                        "projectId", prop("integer", "可选，项目 ID"),
                        "description", prop("string", "可选，备注"),
                        "status", prop("string", "可选，TODO / IN_PROGRESS / DONE"),
                        "dueDate", prop("string", "可选，截止时间 yyyy-MM-dd'T'HH:mm"),
                        "wechatRemindAt", prop("string", "可选，提醒时间 yyyy-MM-dd'T'HH:mm")
                ), List.of("title")),
                toolDef("propose_update_task", "生成局部修改已有任务的待确认提案（不会直接写库，未传字段保持不变）", Map.of(
                        "taskId", prop("integer", "目标任务 ID"),
                        "title", prop("string", "可选，新标题"),
                        "description", prop("string", "可选，新备注"),
                        "status", prop("string", "可选，TODO / IN_PROGRESS / DONE"),
                        "dueDate", prop("string", "可选，新截止时间 yyyy-MM-dd'T'HH:mm"),
                        "wechatRemindAt", prop("string", "可选，新提醒时间 yyyy-MM-dd'T'HH:mm"),
                        "projectId", prop("integer", "可选，新项目 ID")
                ), List.of("taskId")),
                toolDef("propose_complete_task", "生成标记任务为已完成的待确认提案（不会直接写库）", Map.of(
                        "taskId", prop("integer", "目标任务 ID")
                ), List.of("taskId")),
                toolDef("propose_trash_task", "生成将任务移入回收站的待确认提案（不会直接写库）", Map.of(
                        "taskId", prop("integer", "目标任务 ID")
                ), List.of("taskId")),
                toolDef("propose_update_project", "生成修改项目名称或图标的待确认提案（不会直接写库）", Map.of(
                        "projectId", prop("integer", "目标项目 ID"),
                        "name", prop("string", "可选，新项目名称"),
                        "icon", prop("string", "可选，新项目图标")
                ), List.of("projectId")),
                toolDef("propose_trash_project", "生成将项目移入回收站的待确认提案（不会直接写库）", Map.of(
                        "projectId", prop("integer", "目标项目 ID")
                ), List.of("projectId"))
        );
    }

    private Map<String, Object> toolDef(String name, String description, Map<String, Object> properties, List<String> required) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        if (!required.isEmpty()) {
            parameters.put("required", required);
        }
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("description", description);
        fn.put("parameters", parameters);
        return Map.of("type", "function", "function", fn);
    }

    private Map<String, Object> prop(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    private enum ReminderOp {
        NONE, SYNC, CANCEL_TASKS
    }

    private record ConfirmExecution(
            boolean notFound,
            boolean conflict,
            String errorMessage,
            PendingAction action,
            Task task,
            Project project,
            ChatMessage assistantMessage,
            ReminderOp reminderOp,
            String previousRemindAt,
            String previousStatus,
            boolean contentChanged,
            List<Task> tasksToCancel
    ) {
        static ConfirmExecution notFound(String msg) {
            return new ConfirmExecution(true, false, msg, null, null, null, null, ReminderOp.NONE, null, null, false, null);
        }

        static ConfirmExecution conflict(String msg) {
            return new ConfirmExecution(false, true, msg, null, null, null, null, ReminderOp.NONE, null, null, false, null);
        }

        static ConfirmExecution ok(
                PendingAction action,
                Task task,
                Project project,
                ChatMessage assistantMessage,
                ReminderOp reminderOp,
                String previousRemindAt,
                String previousStatus,
                boolean contentChanged,
                List<Task> tasksToCancel
        ) {
            return new ConfirmExecution(false, false, null, action, task, project, assistantMessage,
                    reminderOp, previousRemindAt, previousStatus, contentChanged, tasksToCancel);
        }
    }

    private record RejectExecution(
            boolean notFound,
            boolean conflict,
            String errorMessage,
            PendingAction action,
            ChatMessage assistantMessage
    ) {
        static RejectExecution notFound(String msg) {
            return new RejectExecution(true, false, msg, null, null);
        }

        static RejectExecution conflict(String msg) {
            return new RejectExecution(false, true, msg, null, null);
        }

        static RejectExecution ok(PendingAction action, ChatMessage assistantMessage) {
            return new RejectExecution(false, false, null, action, assistantMessage);
        }
    }

    public static class ActionNotFoundException extends RuntimeException {
        public ActionNotFoundException(String message) {
            super(message);
        }
    }

    public static class ActionConflictException extends RuntimeException {
        public ActionConflictException(String message) {
            super(message);
        }
    }
}
