package com.example.backend.service;

import com.example.backend.entity.Task;
import com.example.backend.repository.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 每日 AI 早报服务：
 * 1. 将未完成任务快照同步至 Upstash Redis，使云端在本地关机后仍能读取最新任务清单；
 * 2. 通过 Upstash QStash Schedules 创建/更新/删除每日定时 Cron 任务，触发 Cloudflare Worker /briefing；
 * 3. 支持随时在本地预览或立即试发一次今日早报。
 */
@Service
public class DailyBriefingService {

    private static final Logger log = LoggerFactory.getLogger(DailyBriefingService.class);
    private static final String SNAPSHOT_KEY = "actiduo:briefing:snapshot";
    private static final String CONFIG_KEY = "actiduo:briefing:config";
    private static final Pattern SCHEDULE_ID_PATTERN = Pattern.compile("\"scheduleId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern RESULT_PATTERN = Pattern.compile("\"result\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

    private final TaskRepository taskRepository;
    private final AiAssistantService aiAssistantService;
    private final WechatReminderService wechatReminderService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Value("${reminder.qstash.token:}")
    private String qstashToken;

    @Value("${reminder.qstash.base-url:https://qstash-eu-central-1.upstash.io}")
    private String qstashBaseUrl;

    @Value("${reminder.qstash.relay-url:}")
    private String qstashRelayUrl;

    @Value("${reminder.redis.rest-url:}")
    private String redisRestUrl;

    @Value("${reminder.redis.rest-token:}")
    private String redisRestToken;

    @Value("${reminder.wechat.provider:pushplus}")
    private String wechatProvider;

    @Value("${reminder.wechat.channel:clawbot}")
    private String wechatChannel;

    @Value("${reminder.wechat.token:}")
    private String wechatToken;

    public DailyBriefingService(
            TaskRepository taskRepository,
            AiAssistantService aiAssistantService,
            WechatReminderService wechatReminderService
    ) {
        this.taskRepository = taskRepository;
        this.aiAssistantService = aiAssistantService;
        this.wechatReminderService = wechatReminderService;
    }

    public boolean isCloudBriefingReady() {
        return qstashToken != null && !qstashToken.isBlank()
                && qstashRelayUrl != null && !qstashRelayUrl.isBlank()
                && redisRestUrl != null && !redisRestUrl.isBlank()
                && redisRestToken != null && !redisRestToken.isBlank()
                && wechatToken != null && !wechatToken.isBlank();
    }

    /**
     * 启动时及每次任务/项目增删改后调用：把当前未完成任务同步写入 Upstash Redis 快照。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional(readOnly = true)
    public void syncBriefingSnapshot() {
        if (redisRestUrl == null || redisRestUrl.isBlank() || redisRestToken == null || redisRestToken.isBlank()) {
            return;
        }
        try {
            List<Task> activeTasks = taskRepository.findAll().stream()
                    .filter(t -> !"DONE".equalsIgnoreCase(t.getStatus()))
                    .toList();

            StringBuilder itemsJson = new StringBuilder("[");
            for (int i = 0; i < activeTasks.size(); i++) {
                Task t = activeTasks.get(i);
                if (i > 0) itemsJson.append(",");
                itemsJson.append(String.format(
                        "{\"id\":%d,\"title\":\"%s\",\"project\":\"%s\",\"status\":\"%s\",\"dueDate\":%s,\"wechatRemindAt\":%s,\"description\":%s}",
                        t.getId(),
                        escapeJson(t.getTitle()),
                        escapeJson(t.getProject() != null ? t.getProject().getName() : "未分类"),
                        escapeJson(t.getStatus()),
                        t.getDueDate() != null ? "\"" + escapeJson(t.getDueDate()) + "\"" : "null",
                        t.getWechatRemindAt() != null ? "\"" + escapeJson(t.getWechatRemindAt()) + "\"" : "null",
                        (t.getDescription() != null && !t.getDescription().isBlank())
                                ? "\"" + escapeJson(t.getDescription()) + "\""
                                : "null"
                ));
            }
            itemsJson.append("]");

            String snapshotJson = String.format(
                    "{\"updatedAt\":\"%s\",\"tasks\":%s}",
                    LocalDateTime.now(ZoneId.of("Asia/Shanghai")).toString(),
                    itemsJson
            );
            redisSet(SNAPSHOT_KEY, snapshotJson);
            // 启动时顺便同步当前早报时间到 WechatReminderService，以便新任务自动错峰
            Map<String, Object> cfg = getConfig();
            wechatReminderService.setActiveBriefingTime(Boolean.TRUE.equals(cfg.get("enabled")) ? (String) cfg.get("time") : null);
        } catch (Exception e) {
            log.warn("同步每日早报快照到 Redis 失败", e);
        }
    }

    /**
     * 读取每日早报当前配置（默认关闭，时间 08:30）。
     */
    public Map<String, Object> getConfig() {
        boolean enabled = false;
        String time = "08:30";
        String city = "";
        String scheduleId = null;

        String raw = redisGet(CONFIG_KEY);
        if (raw != null && !raw.isBlank()) {
            enabled = raw.contains("\"enabled\":true");
            String parsedTime = extractJsonString(raw, "time");
            if (parsedTime != null && parsedTime.matches("\\d{2}:\\d{2}")) {
                time = parsedTime;
            }
            String parsedCity = extractJsonString(raw, "city");
            if (parsedCity != null) {
                city = parsedCity;
            }
            scheduleId = extractJsonString(raw, "scheduleId");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", enabled);
        result.put("time", time);
        result.put("city", city);
        result.put("scheduleId", scheduleId);
        result.put("cloudReady", isCloudBriefingReady());
        return result;
    }

    /**
     * 更新每日早报开关、发送时间与天气城市，并在 QStash 同步创建或删除定时 Cron 调度。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> updateConfig(boolean enabled, String time, String city) {
        String normalizedTime = (time != null && time.matches("\\d{2}:\\d{2}")) ? time : "08:30";
        String normalizedCity = city != null ? city.trim() : "";
        Map<String, Object> current = getConfig();
        String oldScheduleId = (String) current.get("scheduleId");

        // 先彻底清理所有指向 /briefing 的旧 Cron Schedule（含历史遗留孤儿任务），杜绝重复连发
        deleteAllBriefingSchedules(oldScheduleId);

        String newScheduleId = null;
        if (enabled) {
            if (!isCloudBriefingReady()) {
                throw new IllegalStateException("云端早报所需配置不完整，请先确认 QStash、Redis、Relay 与微信密钥");
            }
            syncBriefingSnapshot();
            newScheduleId = createQstashSchedule(normalizedTime, normalizedCity);
        }

        String configJson = String.format(
                "{\"enabled\":%s,\"time\":\"%s\",\"city\":\"%s\",\"scheduleId\":%s}",
                enabled,
                normalizedTime,
                escapeJson(normalizedCity),
                newScheduleId != null ? "\"" + escapeJson(newScheduleId) + "\"" : "null"
        );
        redisSet(CONFIG_KEY, configJson);
        wechatReminderService.setActiveBriefingTime(enabled ? normalizedTime : null);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", enabled);
        result.put("time", normalizedTime);
        result.put("city", normalizedCity);
        result.put("scheduleId", newScheduleId);
        result.put("cloudReady", isCloudBriefingReady());
        return result;
    }

    /**
     * 立即生成今日 AI 管家早报（含实时天气与逾期/进行中/即将到期分类），并按需试发到微信。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> runBriefingNow(boolean sendToWechat, String cityOverride) {
        List<Task> activeTasks = taskRepository.findAll().stream()
                .filter(t -> !"DONE".equalsIgnoreCase(t.getStatus()))
                .toList();

        String city = (cityOverride != null && !cityOverride.isBlank())
                ? cityOverride.trim()
                : (String) getConfig().getOrDefault("city", "");
        String weatherSummary = fetchWeatherSummary(city);

        String content = aiAssistantService.generateDailyBriefing(activeTasks, weatherSummary);
        boolean sent = false;
        if (sendToWechat) {
            sent = wechatReminderService.sendDirectMessage("☀️ ActiDuo 今日管家早报", content);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("content", content);
        res.put("sent", sent);
        res.put("taskCount", activeTasks.size());
        return res;
    }

    /**
     * 通过免费的 Open-Meteo 接口查询城市今日天气（无需 API Key，失败时静默降级）。
     */
    private String fetchWeatherSummary(String city) {
        if (city == null || city.isBlank()) {
            return null;
        }
        try {
            String encoded = URLEncoder.encode(city.trim(), StandardCharsets.UTF_8);
            String geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=" + encoded + "&count=1&language=zh";
            HttpRequest geoReq = HttpRequest.newBuilder().uri(URI.create(geoUrl)).timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> geoRes = httpClient.send(geoReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (geoRes.statusCode() != 200) return null;

            String lat = extractJsonNumber(geoRes.body(), "latitude");
            String lon = extractJsonNumber(geoRes.body(), "longitude");
            if (lat == null || lon == null) return null;

            String forecastUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                    + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=Asia%2FShanghai&forecast_days=1";
            HttpRequest wReq = HttpRequest.newBuilder().uri(URI.create(forecastUrl)).timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> wRes = httpClient.send(wReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (wRes.statusCode() != 200) return null;

            String codeStr = extractFirstArrayNumber(wRes.body(), "weather_code");
            String tMax = extractFirstArrayNumber(wRes.body(), "temperature_2m_max");
            String tMin = extractFirstArrayNumber(wRes.body(), "temperature_2m_min");
            String rainProb = extractFirstArrayNumber(wRes.body(), "precipitation_probability_max");
            if (tMax == null || tMin == null) return null;

            int code = codeStr != null ? (int) Double.parseDouble(codeStr) : 0;
            String desc = mapWeatherCode(code);
            return String.format("%s，%s，%s°C ~ %s°C%s",
                    city.trim(), desc, tMin, tMax,
                    rainProb != null ? "，降水概率 " + rainProb + "%" : "");
        } catch (Exception e) {
            log.debug("查询天气失败，跳过天气段落: {}", e.getMessage());
            return null;
        }
    }

    private static String extractJsonNumber(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static String extractFirstArrayNumber(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\\[\\s*(-?\\d+(?:\\.\\d+)?)").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static String mapWeatherCode(int code) {
        if (code == 0) return "晴朗";
        if (code <= 3) return "多云";
        if (code <= 48) return "有雾";
        if (code <= 57) return "毛毛雨";
        if (code <= 67) return "降雨";
        if (code <= 77) return "降雪";
        if (code <= 82) return "阵雨";
        if (code >= 95) return "雷阵雨";
        return "阴天";
    }

    private String createQstashSchedule(String time, String city) {
        try {
            String[] parts = time.split(":");
            int hour = Integer.parseInt(parts[0]);
            int minute = Integer.parseInt(parts[1]);
            String cronExpr = String.format("CRON_TZ=Asia/Shanghai %d %d * * *", minute, hour);

            String destination = stripTrailingSlash(qstashRelayUrl.trim()) + "/briefing";
            String url = stripTrailingSlash(qstashBaseUrl.trim()) + "/v2/schedules/" + destination;

            String targetUrl = "serverchan".equalsIgnoreCase(wechatProvider)
                    ? "https://sctapi.ftqq.com/" + wechatToken.trim() + ".send"
                    : "https://www.pushplus.plus/send";
            String channel = (wechatChannel == null || wechatChannel.isBlank()) ? "wechat" : wechatChannel.trim();

            String payload = String.format(
                    "{\"targetUrl\":\"%s\",\"wechatProvider\":\"%s\",\"wechatChannel\":\"%s\",\"wechatToken\":\"%s\",\"city\":\"%s\"}",
                    escapeJson(targetUrl), escapeJson(wechatProvider), escapeJson(channel),
                    escapeJson(wechatToken.trim()), escapeJson(city != null ? city : "")
            );

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + qstashToken.trim())
                    .header("Content-Type", "application/json")
                    .header("Upstash-Forward-Content-Type", "application/json")
                    .header("Upstash-Cron", cronExpr)
                    .header("Upstash-Retries", "0")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                Matcher m = SCHEDULE_ID_PATTERN.matcher(response.body());
                if (m.find()) {
                    log.info("已创建每日 AI 早报云端定时任务: time={}, scheduleId={}", time, m.group(1));
                    return m.group(1);
                }
            }
            throw new RuntimeException("QStash 创建定时早报失败: status=" + response.statusCode() + ", body=" + response.body());
        } catch (Exception e) {
            throw new RuntimeException("创建每日早报定时失败: " + e.getMessage(), e);
        }
    }

    private void deleteAllBriefingSchedules(String knownScheduleId) {
        java.util.Set<String> idsToDelete = new java.util.LinkedHashSet<>();
        if (knownScheduleId != null && !knownScheduleId.isBlank()) {
            idsToDelete.add(knownScheduleId);
        }
        if (qstashToken != null && !qstashToken.isBlank()) {
            try {
                String listUrl = stripTrailingSlash(qstashBaseUrl.trim()) + "/v2/schedules";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(listUrl))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + qstashToken.trim())
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null) {
                    // 匹配所有 destination 指向 /briefing 的 scheduleId
                    Pattern entryPattern = Pattern.compile("\\{[^{}]*\"scheduleId\"\\s*:\\s*\"([^\"]+)\"[^{}]*\\}");
                    Matcher m = entryPattern.matcher(resp.body());
                    while (m.find()) {
                        String obj = m.group(0);
                        if (obj.contains("/briefing")) {
                            idsToDelete.add(m.group(1));
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("列举 QStash 定时任务以清理残留早报失败", e);
            }
        }
        for (String id : idsToDelete) {
            deleteQstashSchedule(id);
        }
    }

    private void deleteQstashSchedule(String scheduleId) {
        if (qstashToken == null || qstashToken.isBlank()) return;
        try {
            String url = stripTrailingSlash(qstashBaseUrl.trim()) + "/v2/schedules/" + scheduleId;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + qstashToken.trim())
                    .DELETE()
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("删除旧每日早报 Schedule 失败: scheduleId={}", scheduleId, e);
        }
    }

    private void redisSet(String key, String value) {
        if (redisRestUrl == null || redisRestUrl.isBlank() || redisRestToken == null || redisRestToken.isBlank()) {
            return;
        }
        try {
            String url = stripTrailingSlash(redisRestUrl.trim());
            String commandBody = String.format("[\"SET\",\"%s\",\"%s\"]", escapeJson(key), escapeJson(value));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + redisRestToken.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(commandBody, StandardCharsets.UTF_8))
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("写入 Redis key={} 失败", key, e);
        }
    }

    private String redisGet(String key) {
        if (redisRestUrl == null || redisRestUrl.isBlank() || redisRestToken == null || redisRestToken.isBlank()) {
            return null;
        }
        try {
            String url = stripTrailingSlash(redisRestUrl.trim()) + "/get/" + key;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + redisRestToken.trim())
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                Matcher m = RESULT_PATTERN.matcher(res.body());
                if (m.find()) {
                    return unescapeJson(m.group(1));
                }
            }
        } catch (Exception e) {
            log.warn("读取 Redis key={} 失败", key, e);
        }
        return null;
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

    private static String unescapeJson(String s) {
        if (s == null) return null;
        return s.replace("\\\"", "\"")
                .replace("\\n", "\n")
                .replace("\\\\", "\\");
    }

    private static String extractJsonString(String json, String key) {
        Pattern p = Pattern.compile("\"" + key + "\"\\s*:\\s*(null|\"((?:\\\\.|[^\"\\\\])*)\")");
        Matcher m = p.matcher(json);
        if (!m.find() || "null".equals(m.group(1))) {
            return null;
        }
        return unescapeJson(m.group(2));
    }
}
