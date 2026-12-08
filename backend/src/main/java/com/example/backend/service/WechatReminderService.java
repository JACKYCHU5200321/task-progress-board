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
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 云端微信定时提醒服务（Upstash QStash + PushPlus / Server酱）。
 * 创建或更新任务时，将提醒请求托管给 QStash 云端队列；
 * 即使本地前后端已关闭，到点后仍会由云端自动推送到微信。
 */
@Service
public class WechatReminderService {

    private static final Logger log = LoggerFactory.getLogger(WechatReminderService.class);
    private static final DateTimeFormatter INPUT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private static final Pattern MESSAGE_ID_PATTERN = Pattern.compile("\"messageId\"\\s*:\\s*\"([^\"]+)\"");
    // Upstash QStash 免费版最大延迟为 7 天，留 6 小时余量，超过则先本地排队等待进入窗口
    private static final long MAX_CLOUD_WINDOW_SECONDS = 6L * 24 * 3600 + 18 * 3600;

    private final TaskRepository taskRepository;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public WechatReminderService(TaskRepository taskRepository) {
        this.taskRepository = taskRepository;
    }

    @Value("${reminder.qstash.token:}")
    private String qstashToken;

    @Value("${reminder.qstash.base-url:https://qstash.upstash.io}")
    private String qstashBaseUrl;

    @Value("${reminder.qstash.relay-url:}")
    private String qstashRelayUrl;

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

    /** 当前开启的每日早报时间（格式 "HH:mm"，未开启时为 null），用于与同分钟任务提醒自动错峰 */
    private volatile String activeBriefingTime;

    public void setActiveBriefingTime(String activeBriefingTime) {
        this.activeBriefingTime = activeBriefingTime;
    }

    public boolean isConfigured() {
        return qstashToken != null && !qstashToken.isBlank()
                && wechatToken != null && !wechatToken.isBlank();
    }

    public String getProvider() {
        return wechatProvider;
    }

    /**
     * 同步任务的云端微信提醒状态（创建、修改、完成或重新激活时调用）。
     * 作用：确保本地数据库里的任务内容/时间/状态与 QStash 云端队列始终保持一致。
     */
    public void syncWechatReminder(Task task, String previousRemindAt, String previousStatus, boolean contentChanged) {
        String remindAt = task.getWechatRemindAt();
        boolean isDone = "DONE".equalsIgnoreCase(task.getStatus());

        // 1. 若任务已完成或清空了提醒时间：立即撤回云端尚未发送的预约，避免误提醒
        if (isDone || remindAt == null || remindAt.isBlank()) {
            cancelWechatReminder(task, remindAt == null || remindAt.isBlank() ? "NONE" : "CANCELLED");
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
     * 作用：
     * - 7 天以内的提醒：直接托管给 QStash，到点由 QStash 推送到 PushPlus / Server酱。
     * - 超过 7 天的远期提醒：若配置了 Cloudflare Worker 接力地址，先预约 6 天后唤醒 Worker 接力，
     *   并用 Upstash Redis 记录版本号，保证即使多跳接力后依然能 100% 撤回或更新。
     */
    public void scheduleWechatReminder(Task task) {
        String remindAtStr = task.getWechatRemindAt();
        if (remindAtStr == null || remindAtStr.isBlank()) {
            task.setWechatRemindStatus("NONE");
            return;
        }

        // 将前端传来的 "yyyy-MM-dd'T'HH:mm" 解析为本地时间
        LocalDateTime remindTime;
        try {
            remindTime = LocalDateTime.parse(remindAtStr, INPUT_FMT);
        } catch (Exception e) {
            log.warn("无法解析微信提醒时间: {}", remindAtStr);
            task.setWechatRemindStatus("FAILED");
            return;
        }

        // 转为北京时间（Asia/Shanghai）对应的 Unix 秒级时间戳，避免云端容器 UTC 时区导致提醒晚 8 小时
        long epochSeconds = remindTime.atZone(ZoneId.of("Asia/Shanghai")).toEpochSecond();
        long nowSeconds = System.currentTimeMillis() / 1000;
        if (epochSeconds <= nowSeconds) {
            task.setWechatRemindStatus("PAST_TIME");
            return;
        }

        // 判断是否超出 QStash 免费版 7 天单次延迟上限；未配接力网关时先暂存本地排队
        boolean useRelay = (epochSeconds - nowSeconds) > MAX_CLOUD_WINDOW_SECONDS;
        if (useRelay && (qstashRelayUrl == null || qstashRelayUrl.isBlank())) {
            task.setWechatRemindStatus("QUEUED_LOCAL");
            log.info("提醒时间超过7天免费云端窗口且未配置 relay-url，已暂存为远期排期(QUEUED_LOCAL): task={}, remindAt={}",
                    task.getTitle(), remindAtStr);
            return;
        }

        // 同分钟内已有其他预约或与每日早报撞车时，自动错峰（早报固定错开 15 秒，其他任务每条错开 8 秒），避免并发限流
        long sameMinuteCount = taskRepository.countByWechatRemindAtAndWechatRemindStatus(remindAtStr, "SCHEDULED");
        String remindHm = remindTime.format(DateTimeFormatter.ofPattern("HH:mm"));
        long briefingOffset = (activeBriefingTime != null && activeBriefingTime.equals(remindHm)) ? 15L : 0L;
        long staggeredEpochSeconds = epochSeconds + briefingOffset + (sameMinuteCount * 8L);

        if (!isConfigured()) {
            log.info("未配置 QStash 或微信推送 Token，任务 [{}] 标记为 CONFIG_MISSING", task.getTitle());
            task.setWechatRemindStatus("CONFIG_MISSING");
            return;
        }

        try {
            String targetUrl = buildWechatTargetUrl();
            String payload = buildWechatPayload(task);

            // 远期接力模式：第一跳目标是 Cloudflare Worker（6天后触发），并在 Redis 写入最新版本号
            String publishDestination = useRelay ? qstashRelayUrl.trim() : targetUrl;
            long publishEpoch = useRelay ? (nowSeconds + 6L * 24 * 3600) : staggeredEpochSeconds;
            String version = java.util.UUID.randomUUID().toString();
            if (useRelay) {
                syncRedisVersion(task.getId(), version);
            }
            String publishBody = useRelay
                    ? String.format("{\"taskId\":%d,\"version\":\"%s\",\"targetEpoch\":%d,\"targetUrl\":\"%s\",\"payload\":%s}",
                            task.getId() != null ? task.getId() : 0L, version, staggeredEpochSeconds, escapeJson(targetUrl), payload)
                    : payload;

            // 调用 QStash /v2/publish/{destination}，通过 Upstash-Not-Before 指定云端触发时间戳
            String publishUrl = stripTrailingSlash(qstashBaseUrl) + "/v2/publish/" + publishDestination;

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(publishUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + qstashToken.trim())
                    .header("Content-Type", "application/json")
                    .header("Upstash-Forward-Content-Type", "application/json")
                    .header("Upstash-Not-Before", String.valueOf(publishEpoch))
                    .POST(HttpRequest.BodyPublishers.ofString(publishBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                // 从返回 JSON 中提取 messageId 保存到数据库，方便后续删除/修改时撤回
                Matcher matcher = MESSAGE_ID_PATTERN.matcher(response.body());
                if (matcher.find()) {
                    task.setWechatScheduleId(matcher.group(1));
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
     * 启动时及每小时自动检查：把已进入 7 天窗口的远期排期（以及未过期的历史失败项）自动提交到云端。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelay = 3600_000)
    @Transactional
    public int promoteQueuedReminders() {
        if (!isConfigured()) {
            return 0;
        }
        int promoted = 0;
        List<Task> candidates = new java.util.ArrayList<>(taskRepository.findByWechatRemindStatus("QUEUED_LOCAL"));
        candidates.addAll(taskRepository.findByWechatRemindStatus("FAILED"));
        for (Task task : candidates) {
            if ("DONE".equalsIgnoreCase(task.getStatus()) || task.getWechatRemindAt() == null) {
                continue;
            }
            scheduleWechatReminder(task);
            taskRepository.save(task);
            if ("SCHEDULED".equals(task.getWechatRemindStatus())) {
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
            return "https://sctapi.ftqq.com/" + wechatToken.trim() + ".send";
        }
        return "https://www.pushplus.plus/send";
    }

    /**
     * 立即向微信推送一条自定义消息（用于每日 AI 早报试发等即时通知）。
     */
    public boolean sendDirectMessage(String title, String textContent) {
        if (wechatToken == null || wechatToken.isBlank()) {
            return false;
        }
        try {
            String targetUrl = buildWechatTargetUrl();
            String payload;
            if ("serverchan".equalsIgnoreCase(wechatProvider)) {
                payload = String.format("{\"title\":\"%s\",\"desp\":\"%s\"}",
                        escapeJson(title), escapeJson(textContent));
            } else {
                String channel = (wechatChannel == null || wechatChannel.isBlank()) ? "wechat" : wechatChannel.trim();
                String template = "wechat".equalsIgnoreCase(channel) ? "html" : "txt";
                String bodyText = "html".equals(template)
                        ? escapeHtml(textContent).replace("\n", "<br/>")
                        : textContent;
                payload = String.format(
                        "{\"token\":\"%s\",\"title\":\"%s\",\"content\":\"%s\",\"channel\":\"%s\",\"template\":\"%s\"}",
                        escapeJson(wechatToken.trim()), escapeJson(title), escapeJson(bodyText),
                        escapeJson(channel), template);
            }

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(targetUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception e) {
            log.error("直接发送微信消息异常", e);
            return false;
        }
    }

    private String buildWechatPayload(Task task) {
        String projectName = task.getProject() != null ? task.getProject().getName() : "任务看板";
        String dueText = (task.getDueDate() != null && !task.getDueDate().isBlank())
                ? formatShortDate(task.getDueDate())
                : "";
        String descText = (task.getDescription() != null && !task.getDescription().isBlank())
                ? task.getDescription().trim()
                : "";
        String title = "⏰ 任务提醒：" + task.getTitle();

        if ("serverchan".equalsIgnoreCase(wechatProvider)) {
            String desp = String.format("所属项目：%s%s%s",
                    projectName,
                    dueText.isEmpty() ? "" : "\n\n截止时间：" + dueText,
                    descText.isEmpty() ? "" : "\n\n备注：" + descText);
            return String.format("{\"title\":\"%s\",\"desp\":\"%s\"}",
                    escapeJson(title), escapeJson(desp));
        }

        String channel = (wechatChannel == null || wechatChannel.isBlank()) ? "wechat" : wechatChannel.trim();
        if ("wechat".equalsIgnoreCase(channel)) {
            String dueHtml = dueText.isEmpty() ? "" : "<p><strong>截止时间：</strong>" + escapeHtml(dueText) + "</p>";
            String descHtml = descText.isEmpty() ? "" : "<p><strong>备注：</strong>" + escapeHtml(descText) + "</p>";
            String content = String.format(
                    "<p><strong>所属项目：</strong>%s</p>%s%s",
                    escapeHtml(projectName), dueHtml, descHtml);
            return String.format(
                    "{\"token\":\"%s\",\"title\":\"%s\",\"content\":\"%s\",\"channel\":\"%s\",\"template\":\"html\"}",
                    escapeJson(wechatToken.trim()), escapeJson(title), escapeJson(content), escapeJson(channel));
        }

        String textContent = String.format("所属项目：%s%s%s",
                projectName,
                dueText.isEmpty() ? "" : "\n截止时间：" + dueText,
                descText.isEmpty() ? "" : "\n备注：" + descText);
        return String.format(
                "{\"token\":\"%s\",\"title\":\"%s\",\"content\":\"%s\",\"channel\":\"%s\",\"template\":\"txt\"}",
                escapeJson(wechatToken.trim()), escapeJson(title), escapeJson(textContent), escapeJson(channel));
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

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }
}
