package com.example.backend.service;

import com.example.backend.entity.Task;
import com.example.backend.repository.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 云端微信定时提醒服务（Upstash QStash + PushPlus / Server酱 + Bark）。
 * 创建或更新任务时，将提醒请求托管给 QStash 云端队列；
 * 即使本地前后端已关闭，到点后仍会由云端自动推送到微信与 Bark。
 */
@Service
public class WechatReminderService {

    private static final Logger log = LoggerFactory.getLogger(WechatReminderService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter INPUT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private static final Pattern SAFE_ALNUM_TOKEN = Pattern.compile("^[A-Za-z0-9]+$");
    // Upstash QStash 免费版最大延迟为 7 天，留 6 小时余量，超过则先本地排队等待进入窗口
    private static final long MAX_CLOUD_WINDOW_SECONDS = 6L * 24 * 3600 + 18 * 3600;

    private final TaskRepository taskRepository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public WechatReminderService(
            TaskRepository taskRepository,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate
    ) {
        this.taskRepository = taskRepository;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    @Value("${reminder.qstash.token:}")
    private String qstashToken;

    @Value("${reminder.qstash.base-url:https://qstash.upstash.io}")
    private String qstashBaseUrl;

    @Value("${reminder.qstash.relay-url:}")
    private String qstashRelayUrl;

    @Value("${reminder.qstash.relay-secret:}")
    private String qstashRelaySecret;

    @Value("${reminder.redis.rest-url:}")
    private String redisRestUrl;

    @Value("${reminder.redis.rest-token:}")
    private String redisRestToken;

    @Value("${reminder.wechat.provider:pushplus}")
    private String wechatProvider;

    @Value("${reminder.wechat.channel:wechat}")
    private String wechatChannel;

    @Value("${reminder.wechat.token:}")
    private String wechatToken;

    @Value("${reminder.bark.url:}")
    private String barkUrl;

    @Value("${reminder.bark.icon:}")
    private String barkIcon;

    /** 当前开启的每日早报时间（格式 "HH:mm"，未开启时为 null），用于与同分钟任务提醒自动错峰 */
    private volatile String activeBriefingTime;

    public void setActiveBriefingTime(String activeBriefingTime) {
        this.activeBriefingTime = activeBriefingTime;
    }

    public boolean isBarkConfigured() {
        return barkUrl != null && !barkUrl.isBlank();
    }

    public boolean isConfigured() {
        boolean hasPushChannel = (wechatToken != null && !wechatToken.isBlank()) || isBarkConfigured();
        return qstashToken != null && !qstashToken.isBlank() && hasPushChannel;
    }

    public String getProvider() {
        return wechatProvider;
    }

    /**
     * 同步任务的云端微信提醒状态（创建、修改、完成或重新激活时调用）。
     * 注意：此方法包含外部 HTTP 调用，必须在数据库事务外部执行。
     */
    public void syncWechatReminder(Task task, String previousRemindAt, String previousStatus, boolean contentChanged) {
        String remindAt = task.getWechatRemindAt();
        boolean isDone = "DONE".equalsIgnoreCase(task.getStatus());

        // 1. 若任务已完成、已软删或清空了提醒时间：立即撤回云端尚未发送的预约，避免误提醒
        if (isDone || task.getDeletedAt() != null || remindAt == null || remindAt.isBlank()) {
            cancelWechatReminder(task, (remindAt == null || remindAt.isBlank()) ? "NONE" : "CANCELLED");
            return;
        }

        // 2. 判断是否需要重新预约：从未预约过、提醒时间变了、从已完成重新激活、或标题/备注/截止时间改了
        boolean remindAtChanged = !Objects.equals(previousRemindAt, remindAt);
        boolean reopenedFromDone = "DONE".equalsIgnoreCase(previousStatus) && !isDone;
        boolean needsSchedule = task.getWechatScheduleId() == null
                || !"SCHEDULED".equals(task.getWechatRemindStatus())
                || remindAtChanged
                || reopenedFromDone
                || contentChanged;

        if (!needsSchedule) {
            return;
        }

        // 3. 先撤回旧的云端预约，再按最新时间和最新内容重新排期
        cancelWechatReminder(task, "NONE");
        scheduleWechatReminder(task);
    }

    /**
     * 立即向 Upstash QStash 提交一个指定时间点触发的微信推送任务。
     * 注意：此方法包含外部 HTTP 调用，必须在数据库事务外部执行。
     */
    public void scheduleWechatReminder(Task task) {
        String remindAtStr = task.getWechatRemindAt();
        if (remindAtStr == null || remindAtStr.isBlank()) {
            task.setWechatRemindStatus("NONE");
            return;
        }

        LocalDateTime remindTime;
        try {
            remindTime = LocalDateTime.parse(remindAtStr, INPUT_FMT);
        } catch (Exception e) {
            log.warn("无法解析微信提醒时间: {}", remindAtStr);
            task.setWechatRemindStatus("FAILED");
            return;
        }

        long epochSeconds = remindTime.atZone(SHANGHAI).toEpochSecond();
        long nowSeconds = System.currentTimeMillis() / 1000;
        if (epochSeconds <= nowSeconds) {
            task.setWechatRemindStatus("PAST_TIME");
            return;
        }

        boolean exceedsWindow = (epochSeconds - nowSeconds) > MAX_CLOUD_WINDOW_SECONDS;
        boolean hasRelay = qstashRelayUrl != null && !qstashRelayUrl.isBlank();
        if (exceedsWindow && !hasRelay) {
            task.setWechatRemindStatus("QUEUED_LOCAL");
            log.info("提醒时间超过7天免费云端窗口且未配置 relay-url，已暂存为远期排期(QUEUED_LOCAL): task={}, remindAt={}",
                    task.getTitle(), remindAtStr);
            return;
        }
        boolean useRelay = exceedsWindow || (isBarkConfigured() && hasRelay);

        long sameMinuteCount = taskRepository
                .countByWechatRemindAtAndWechatRemindStatusAndDeletedAtIsNullAndProject_DeletedAtIsNull(remindAtStr, "SCHEDULED");
        String remindHm = remindTime.format(DateTimeFormatter.ofPattern("HH:mm"));
        long briefingOffset = (activeBriefingTime != null && activeBriefingTime.equals(remindHm)) ? 15L : 0L;
        long staggeredEpochSeconds = epochSeconds + briefingOffset + (sameMinuteCount * 8L);

        if (!isConfigured()) {
            log.info("未配置 QStash 或推送渠道 Token，任务 [{}] 标记为 CONFIG_MISSING", task.getTitle());
            task.setWechatRemindStatus("CONFIG_MISSING");
            return;
        }

        try {
            boolean hasWechatToken = wechatToken != null && !wechatToken.isBlank();
            Map<String, Object> wechatPayload = hasWechatToken ? buildWechatPayloadMap(task) : null;

            String publishDestination;
            String publishBody;
            long publishEpoch;

            if (useRelay) {
                publishDestination = qstashRelayUrl.trim();
                publishEpoch = exceedsWindow ? (nowSeconds + 6L * 24 * 3600) : staggeredEpochSeconds;
                String version = UUID.randomUUID().toString();
                syncRedisVersion(task.getId(), version);

                Map<String, Object> relayBody = new LinkedHashMap<>();
                relayBody.put("taskId", task.getId() != null ? task.getId() : 0L);
                relayBody.put("version", version);
                relayBody.put("targetEpoch", staggeredEpochSeconds);
                relayBody.put("wechatProvider", wechatProvider != null ? wechatProvider.trim() : "pushplus");
                if (hasWechatToken && "serverchan".equalsIgnoreCase(wechatProvider)) {
                    relayBody.put("wechatToken", wechatToken.trim());
                }
                relayBody.put("payload", wechatPayload);
                relayBody.put("barkTitle", "⏰ 任务提醒：" + task.getTitle());
                relayBody.put("barkBody", buildBarkBody(task));
                if (barkIcon != null && !barkIcon.isBlank()) {
                    relayBody.put("barkIcon", barkIcon.trim());
                }
                publishBody = objectMapper.writeValueAsString(relayBody);
            } else {
                publishDestination = buildWechatTargetUrl();
                publishEpoch = staggeredEpochSeconds;
                publishBody = objectMapper.writeValueAsString(wechatPayload);
            }

            String publishUrl = stripTrailingSlash(qstashBaseUrl) + "/v2/publish/" + publishDestination;
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(publishUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + qstashToken.trim())
                    .header("Content-Type", "application/json")
                    .header("Upstash-Forward-Content-Type", "application/json")
                    .header("Upstash-Not-Before", String.valueOf(publishEpoch));

            if (useRelay && qstashRelaySecret != null && !qstashRelaySecret.isBlank()) {
                reqBuilder.header("Upstash-Forward-X-Relay-Secret", qstashRelaySecret.trim());
            }

            HttpRequest request = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(publishBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(response.body());
                String messageId = root.path("messageId").asString("");
                if (!messageId.isBlank()) {
                    task.setWechatScheduleId(messageId);
                    task.setWechatRemindStatus("SCHEDULED");
                    log.info("已预约云端微信提醒: task={}, remindAt={}, messageId={}",
                            task.getTitle(), remindAtStr, task.getWechatScheduleId());
                    return;
                }
            }
            log.error("QStash 预约失败: status={}, body={}", response.statusCode(), response.body());
            task.setWechatRemindStatus("FAILED");
        } catch (Exception e) {
            log.error("预约云端微信提醒异常", e);
            task.setWechatRemindStatus("FAILED");
        }
    }

    /**
     * 启动时及每小时自动检查：把已进入 7 天窗口的活跃远期排期（以及未过期的历史失败项）自动提交到云端。
     * 严禁在持有 DB 事务期间调用外部 HTTP：先只读查询候选任务，逐条在事务外调用 QStash，再用短事务写回状态。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelay = 3600_000)
    public int promoteQueuedReminders() {
        if (!isConfigured()) {
            return 0;
        }
        List<Task> candidates = transactionTemplate.execute(status -> {
            List<Task> list = new ArrayList<>(taskRepository.findActiveByWechatRemindStatusWithProject("QUEUED_LOCAL"));
            list.addAll(taskRepository.findActiveByWechatRemindStatusWithProject("FAILED"));
            return list;
        });
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }

        int promoted = 0;
        for (Task task : candidates) {
            if ("DONE".equalsIgnoreCase(task.getStatus()) || task.getWechatRemindAt() == null) {
                continue;
            }
            scheduleWechatReminder(task);
            final Long taskId = task.getId();
            final String newScheduleId = task.getWechatScheduleId();
            final String newStatus = task.getWechatRemindStatus();
            transactionTemplate.executeWithoutResult(status ->
                    taskRepository.findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(taskId).ifPresent(entity -> {
                        entity.setWechatScheduleId(newScheduleId);
                        entity.setWechatRemindStatus(newStatus);
                        taskRepository.save(entity);
                    })
            );
            if ("SCHEDULED".equals(newStatus)) {
                promoted++;
            }
        }
        if (promoted > 0) {
            log.info("自动将 {} 条远期提醒推进至云端预约队列", promoted);
        }
        return promoted;
    }

    /**
     * 取消已预约的云端提醒（任务删除、提前完成或修改提醒时间时调用）。
     * 注意：此方法包含外部 HTTP 调用，必须在数据库事务外部执行。
     */
    public void cancelWechatReminder(Task task, String nextStatus) {
        String scheduleId = task.getWechatScheduleId();
        if (scheduleId != null && !scheduleId.isBlank() && qstashToken != null && !qstashToken.isBlank()) {
            try {
                String cancelUrl = stripTrailingSlash(qstashBaseUrl) + "/v2/messages/" + scheduleId;
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(cancelUrl))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + qstashToken.trim())
                        .DELETE()
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                log.info("取消云端微信提醒: messageId={}, status={}", scheduleId, response.statusCode());
            } catch (Exception e) {
                log.warn("取消云端微信提醒失败: messageId={}", scheduleId, e);
            }
        }
        task.setWechatScheduleId(null);
        task.setWechatRemindStatus(nextStatus);
        clearRedisVersion(task.getId());
    }

    private void syncRedisVersion(Long taskId, String version) {
        if (taskId == null || redisRestUrl == null || redisRestUrl.isBlank() || redisRestToken == null || redisRestToken.isBlank()) {
            return;
        }
        try {
            String url = stripTrailingSlash(redisRestUrl.trim()) + "/set/actiduo:remind:" + taskId + "/" + version;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + redisRestToken.trim())
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("写入 Upstash Redis 校验版本失败: taskId={}", taskId, e);
        }
    }

    private void clearRedisVersion(Long taskId) {
        if (taskId == null || redisRestUrl == null || redisRestUrl.isBlank() || redisRestToken == null || redisRestToken.isBlank()) {
            return;
        }
        try {
            String url = stripTrailingSlash(redisRestUrl.trim()) + "/del/actiduo:remind:" + taskId;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + redisRestToken.trim())
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("清理 Upstash Redis 校验版本失败: taskId={}", taskId, e);
        }
    }

    private String buildWechatTargetUrl() {
        if ("serverchan".equalsIgnoreCase(wechatProvider)) {
            String token = wechatToken != null ? wechatToken.trim() : "";
            if (!SAFE_ALNUM_TOKEN.matcher(token).matches()) {
                throw new IllegalArgumentException("Server酱 Token 格式非法，仅允许字母与数字");
            }
            return "https://sctapi.ftqq.com/" + token + ".send";
        }
        return "https://www.pushplus.plus/send";
    }

    /**
     * 立即推送一条自定义消息（用于每日 AI 早报试发等即时通知）。
     * 若同时配置了 PushPlus 与 Bark，则双通道并行推送，任意一个成功即视为成功。
     */
    public boolean sendDirectMessage(String title, String textContent) {
        boolean wechatOk = false;
        if (wechatToken != null && !wechatToken.isBlank()) {
            try {
                String targetUrl = buildWechatTargetUrl();
                Map<String, Object> payloadMap = new LinkedHashMap<>();
                if ("serverchan".equalsIgnoreCase(wechatProvider)) {
                    payloadMap.put("title", title);
                    payloadMap.put("desp", textContent);
                } else {
                    String channel = (wechatChannel == null || wechatChannel.isBlank()) ? "wechat" : wechatChannel.trim();
                    String template = "wechat".equalsIgnoreCase(channel) ? "html" : "txt";
                    String bodyText = "html".equals(template)
                            ? escapeHtml(textContent).replace("\n", "<br/>")
                            : textContent;
                    payloadMap.put("token", wechatToken.trim());
                    payloadMap.put("title", title);
                    payloadMap.put("content", bodyText);
                    payloadMap.put("channel", channel);
                    payloadMap.put("template", template);
                }
                String payload = objectMapper.writeValueAsString(payloadMap);

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(targetUrl))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                wechatOk = response.statusCode() >= 200 && response.statusCode() < 300;
            } catch (Exception e) {
                log.error("直接发送微信消息异常", e);
            }
        }

        boolean barkOk = sendBarkMessage(title, textContent);
        return wechatOk || barkOk;
    }

    /**
     * 通过 Bark 发送 iOS 原生推送（支持自定义 ActiDuo 图标与分组）。
     */
    public boolean sendBarkMessage(String title, String body) {
        if (!isBarkConfigured()) {
            return false;
        }
        try {
            String endpoint = stripTrailingSlash(barkUrl.trim());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", title);
            payload.put("body", body);
            payload.put("group", "ActiDuo");
            payload.put("level", "timeSensitive");
            payload.put("badge", 1);
            payload.put("isArchive", "1");
            if (barkIcon != null && !barkIcon.isBlank()) {
                payload.put("icon", barkIcon.trim());
            }
            String json = objectMapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            boolean ok = response.statusCode() >= 200 && response.statusCode() < 300;
            if (!ok) {
                log.warn("Bark 推送失败: status={}, body={}", response.statusCode(), response.body());
            }
            return ok;
        } catch (Exception e) {
            log.error("发送 Bark 推送异常", e);
            return false;
        }
    }

    private String buildBarkBody(Task task) {
        String projectName = task.getProject() != null ? task.getProject().getName() : "任务看板";
        String dueText = (task.getDueDate() != null && !task.getDueDate().isBlank())
                ? formatShortDate(task.getDueDate())
                : "";
        String descText = (task.getDescription() != null && !task.getDescription().isBlank())
                ? task.getDescription().trim()
                : "";
        return String.format("所属项目：%s%s%s",
                projectName,
                dueText.isEmpty() ? "" : "\n截止时间：" + dueText,
                descText.isEmpty() ? "" : "\n备注：" + descText);
    }

    private Map<String, Object> buildWechatPayloadMap(Task task) {
        String projectName = task.getProject() != null ? task.getProject().getName() : "任务看板";
        String dueText = (task.getDueDate() != null && !task.getDueDate().isBlank())
                ? formatShortDate(task.getDueDate())
                : "";
        String descText = (task.getDescription() != null && !task.getDescription().isBlank())
                ? task.getDescription().trim()
                : "";
        String title = "⏰ 任务提醒：" + task.getTitle();

        Map<String, Object> payload = new LinkedHashMap<>();
        if ("serverchan".equalsIgnoreCase(wechatProvider)) {
            String desp = String.format("所属项目：%s%s%s",
                    projectName,
                    dueText.isEmpty() ? "" : "\n\n截止时间：" + dueText,
                    descText.isEmpty() ? "" : "\n\n备注：" + descText);
            payload.put("title", title);
            payload.put("desp", desp);
            return payload;
        }

        String channel = (wechatChannel == null || wechatChannel.isBlank()) ? "wechat" : wechatChannel.trim();
        payload.put("token", wechatToken.trim());
        payload.put("title", title);
        if ("wechat".equalsIgnoreCase(channel)) {
            String dueHtml = dueText.isEmpty() ? "" : "<p><strong>截止时间：</strong>" + escapeHtml(dueText) + "</p>";
            String descHtml = descText.isEmpty() ? "" : "<p><strong>备注：</strong>" + escapeHtml(descText) + "</p>";
            String content = String.format(
                    "<p><strong>所属项目：</strong>%s</p>%s%s",
                    escapeHtml(projectName), dueHtml, descHtml);
            payload.put("content", content);
            payload.put("channel", channel);
            payload.put("template", "html");
        } else {
            String textContent = String.format("所属项目：%s%s%s",
                    projectName,
                    dueText.isEmpty() ? "" : "\n截止时间：" + dueText,
                    descText.isEmpty() ? "" : "\n备注：" + descText);
            payload.put("content", textContent);
            payload.put("channel", channel);
            payload.put("template", "txt");
        }
        return payload;
    }

    private static String formatShortDate(String isoDate) {
        if (isoDate == null) {
            return "";
        }
        return isoDate.replace('T', ' ');
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }
}
