package com.example.backend.service;

import com.example.backend.entity.Task;
import com.example.backend.repository.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * 每日 AI 早报服务：
 * 1. 将未完成且未软删的任务快照同步至 Upstash Redis，使云端在本地关机后仍能读取最新任务清单；
 * 2. 通过 Upstash QStash Schedules 创建/更新/删除每日定时 Cron 任务，触发 Cloudflare Worker /briefing；
 * 3. 支持随时在本地预览或立即试发一次今日早报。
 */
@Service
public class DailyBriefingService {

    private static final Logger log = LoggerFactory.getLogger(DailyBriefingService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String SNAPSHOT_KEY = "actiduo:briefing:snapshot";
    private static final String CONFIG_KEY = "actiduo:briefing:config";

    private final TaskRepository taskRepository;
    private final AiAssistantService aiAssistantService;
    private final WechatReminderService wechatReminderService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Value("${reminder.qstash.token:}")
    private String qstashToken;

    @Value("${reminder.qstash.base-url:https://qstash-eu-central-1.upstash.io}")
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

    @Value("${reminder.wechat.channel:clawbot}")
    private String wechatChannel;

    @Value("${reminder.wechat.token:}")
    private String wechatToken;

    @Value("${weather.qweather.api-key:}")
    private String qweatherApiKey;

    @Value("${weather.qweather.api-host:}")
    private String qweatherApiHost;

    public DailyBriefingService(
            TaskRepository taskRepository,
            AiAssistantService aiAssistantService,
            WechatReminderService wechatReminderService,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate
    ) {
        this.taskRepository = taskRepository;
        this.aiAssistantService = aiAssistantService;
        this.wechatReminderService = wechatReminderService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    public boolean isCloudBriefingReady() {
        return qstashToken != null && !qstashToken.isBlank()
                && qstashRelayUrl != null && !qstashRelayUrl.isBlank()
                && redisRestUrl != null && !redisRestUrl.isBlank()
                && redisRestToken != null && !redisRestToken.isBlank()
                && wechatToken != null && !wechatToken.isBlank();
    }

    /**
     * 启动时及每次任务/项目增删改后调用：把当前未完成且未软删的任务同步写入 Upstash Redis 快照。
     * 严禁在持有 DB 事务期间发起外部 HTTP 请求：先在短只读事务内构建快照数据，再在事务外写入 Redis。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void syncBriefingSnapshot() {
        if (redisRestUrl == null || redisRestUrl.isBlank() || redisRestToken == null || redisRestToken.isBlank()) {
            return;
        }
        try {
            List<Map<String, Object>> taskItems = transactionTemplate.execute(status -> {
                List<Task> activeTasks = taskRepository.findActiveTasksWithProject().stream()
                        .filter(t -> !"DONE".equalsIgnoreCase(t.getStatus()))
                        .toList();
                List<Map<String, Object>> items = new ArrayList<>(activeTasks.size());
                for (Task t : activeTasks) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", t.getId());
                    item.put("title", t.getTitle());
                    item.put("project", t.getProject() != null ? t.getProject().getName() : "未分类");
                    item.put("status", t.getStatus());
                    item.put("dueDate", t.getDueDate());
                    item.put("wechatRemindAt", t.getWechatRemindAt());
                    item.put("description", (t.getDescription() != null && !t.getDescription().isBlank()) ? t.getDescription() : null);
                    items.add(item);
                }
                return items;
            });

            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("updatedAt", LocalDateTime.now(SHANGHAI).toString());
            snapshot.put("tasks", taskItems != null ? taskItems : List.of());

            redisSet(SNAPSHOT_KEY, objectMapper.writeValueAsString(snapshot));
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
            try {
                JsonNode root = objectMapper.readTree(raw);
                enabled = root.path("enabled").asBoolean(false);
                String parsedTime = root.path("time").asString("");
                if (parsedTime.matches("\\d{2}:\\d{2}")) {
                    time = parsedTime;
                }
                if (root.has("city") && !root.get("city").isNull()) {
                    city = root.get("city").asString("");
                }
                if (root.has("scheduleId") && !root.get("scheduleId").isNull()) {
                    String parsedId = root.get("scheduleId").asString("");
                    if (!parsedId.isBlank()) {
                        scheduleId = parsedId;
                    }
                }
            } catch (Exception e) {
                log.warn("解析 Redis 中的早报配置 JSON 失败", e);
            }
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
    public Map<String, Object> updateConfig(boolean enabled, String time, String city) {
        String normalizedTime = (time != null && time.matches("\\d{2}:\\d{2}")) ? time : "08:30";
        String normalizedCity = city != null ? city.trim() : "";
        Map<String, Object> current = getConfig();
        String oldScheduleId = (String) current.get("scheduleId");

        deleteAllBriefingSchedules(oldScheduleId);

        String newScheduleId = null;
        if (enabled) {
            if (!isCloudBriefingReady()) {
                throw new IllegalStateException("云端早报所需配置不完整，请先确认 QStash、Redis、Relay 与微信密钥");
            }
            syncBriefingSnapshot();
            newScheduleId = createQstashSchedule(normalizedTime, normalizedCity);
        }

        Map<String, Object> configObj = new LinkedHashMap<>();
        configObj.put("enabled", enabled);
        configObj.put("time", normalizedTime);
        configObj.put("city", normalizedCity);
        configObj.put("scheduleId", newScheduleId);
        redisSet(CONFIG_KEY, objectMapper.writeValueAsString(configObj));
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
     * 先在短只读事务内预加载活跃任务及项目，再在事务外调用天气、LLM 与推送接口。
     */
    public Map<String, Object> runBriefingNow(boolean sendToWechat, String cityOverride) {
        List<Task> activeTasks = transactionTemplate.execute(status ->
                taskRepository.findActiveTasksWithProject().stream()
                        .filter(t -> !"DONE".equalsIgnoreCase(t.getStatus()))
                        .toList()
        );
        List<Task> safeTasks = activeTasks != null ? activeTasks : List.of();

        String city = (cityOverride != null && !cityOverride.isBlank())
                ? cityOverride.trim()
                : (String) getConfig().getOrDefault("city", "");
        String weatherSummary = fetchWeatherSummary(city);

        String content = aiAssistantService.generateDailyBriefing(safeTasks, weatherSummary);
        boolean sent = false;
        if (sendToWechat) {
            sent = wechatReminderService.sendDirectMessage("☀️ ActiDuo 今日管家早报", content);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("content", content);
        res.put("sent", sent);
        res.put("taskCount", safeTasks.size());
        return res;
    }

    private String fetchWeatherSummary(String city) {
        if (city == null || city.isBlank()) {
            return null;
        }
        String trimmed = city.trim();
        if (isHongKong(trimmed)) {
            String hko = fetchHkoWeather();
            if (hko != null && !hko.isBlank()) {
                return hko;
            }
        }
        if (qweatherApiKey != null && !qweatherApiKey.isBlank()) {
            String qw = fetchQWeather(trimmed);
            if (qw != null && !qw.isBlank()) {
                return qw;
            }
        }
        return fetchOpenMeteoWeather(trimmed);
    }

    private static boolean isHongKong(String city) {
        String lower = city.toLowerCase();
        return lower.equals("香港") || lower.equals("hong kong") || lower.equals("hongkong") || lower.equals("hk");
    }

    private String fetchHkoWeather() {
        try {
            String fndUrl = "https://data.weather.gov.hk/weatherAPI/opendata/weather.php?dataType=fnd&lang=sc";
            HttpRequest fndReq = HttpRequest.newBuilder().uri(URI.create(fndUrl)).timeout(Duration.ofSeconds(6)).GET().build();
            HttpResponse<String> fndRes = httpClient.send(fndReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (fndRes.statusCode() != 200 || fndRes.body() == null) return null;

            JsonNode root = objectMapper.readTree(fndRes.body());
            JsonNode today = root.path("weatherForecast").path(0);
            if (today.isMissingNode()) return null;

            JsonNode maxNode = today.path("forecastMaxtemp").path("value");
            JsonNode minNode = today.path("forecastMintemp").path("value");
            if (!maxNode.isMissingNode() && !minNode.isMissingNode() && !maxNode.isNull() && !minNode.isNull()) {
                String forecastWeather = today.path("forecastWeather").asString("");
                String psr = today.path("PSR").asString("");
                StringBuilder sb = new StringBuilder("香港（香港天文台官方预报），");
                if (!forecastWeather.isBlank()) {
                    sb.append(forecastWeather).append("，");
                }
                sb.append(minNode.asString("")).append("°C ~ ").append(maxNode.asString("")).append("°C");
                if (!psr.isBlank()) {
                    sb.append("，降雨概率：").append(psr);
                }
                return sb.toString();
            }
        } catch (Exception e) {
            log.debug("查询香港天文台天气失败，降级其他数据源: {}", e.getMessage());
        }
        return null;
    }

    private String fetchQWeather(String city) {
        try {
            String key = qweatherApiKey.trim();
            String customHost = (qweatherApiHost != null ? qweatherApiHost.trim() : "")
                    .replaceFirst("^https?://", "")
                    .replaceAll("/+$", "");
            String geoBase = customHost.isEmpty() ? "https://geoapi.qweather.com/v2/city/lookup" : "https://" + customHost + "/geo/v2/city/lookup";
            String weatherBase = customHost.isEmpty() ? "https://devapi.qweather.com/v7/weather" : "https://" + customHost + "/v7/weather";

            String encoded = URLEncoder.encode(city, StandardCharsets.UTF_8);
            String geoJson = fetchTextWithGzip(geoBase + "?location=" + encoded + "&number=1", key);
            if (geoJson == null) return null;

            JsonNode loc = objectMapper.readTree(geoJson).path("location").path(0);
            String locationId = loc.path("id").asString("");
            String cityName = loc.path("name").asString("");
            if (locationId.isBlank()) return null;

            String dailyJson = fetchTextWithGzip(weatherBase + "/3d?location=" + locationId, key);
            if (dailyJson == null) return null;
            JsonNode day0 = objectMapper.readTree(dailyJson).path("daily").path(0);
            if (day0.isMissingNode()) return null;

            String tMin = day0.path("tempMin").asString("");
            String tMax = day0.path("tempMax").asString("");
            if (tMin.isBlank() || tMax.isBlank()) return null;

            String textDay = day0.path("textDay").asString("");
            String textNight = day0.path("textNight").asString("");
            String precip = day0.path("precip").asString("");

            String weatherDesc = (!textDay.isBlank() && !textNight.isBlank() && !textDay.equals(textNight))
                    ? "白天" + textDay + "、夜间" + textNight
                    : (!textDay.isBlank() ? textDay : "未知");

            StringBuilder sb = new StringBuilder();
            sb.append(!cityName.isBlank() ? cityName : city)
              .append("（和风天气），")
              .append(weatherDesc)
              .append("，").append(tMin).append("°C ~ ").append(tMax).append("°C");
            if (!precip.isBlank() && !"0.0".equals(precip)) {
                sb.append("，预计降水量 ").append(precip).append("mm");
            }
            return sb.toString();
        } catch (Exception e) {
            log.debug("查询和风天气失败，降级 Open-Meteo: {}", e.getMessage());
            return null;
        }
    }

    private String fetchTextWithGzip(String url, String qweatherKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(6))
                .header("X-QW-Api-Key", qweatherKey)
                .header("Accept-Encoding", "gzip")
                .GET()
                .build();
        HttpResponse<byte[]> res = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (res.statusCode() != 200 || res.body() == null) return null;
        boolean isGzip = res.headers().firstValue("Content-Encoding")
                .map(v -> v.toLowerCase().contains("gzip")).orElse(false);
        if (isGzip || (res.body().length >= 2 && res.body()[0] == (byte) 0x1f && res.body()[1] == (byte) 0x8b)) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(res.body()))) {
                return new String(gis.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return new String(res.body(), StandardCharsets.UTF_8);
    }

    private String fetchOpenMeteoWeather(String city) {
        try {
            String encoded = URLEncoder.encode(city, StandardCharsets.UTF_8);
            String geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=" + encoded + "&count=1&language=zh";
            HttpRequest geoReq = HttpRequest.newBuilder().uri(URI.create(geoUrl)).timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> geoRes = httpClient.send(geoReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (geoRes.statusCode() != 200) return null;

            JsonNode loc = objectMapper.readTree(geoRes.body()).path("results").path(0);
            if (loc.isMissingNode() || loc.path("latitude").isMissingNode() || loc.path("longitude").isMissingNode()) {
                return null;
            }
            String lat = loc.path("latitude").asString("");
            String lon = loc.path("longitude").asString("");

            String forecastUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                    + "&current=temperature_2m&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum&timezone=Asia%2FShanghai&forecast_days=1";
            HttpRequest wReq = HttpRequest.newBuilder().uri(URI.create(forecastUrl)).timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> wRes = httpClient.send(wReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (wRes.statusCode() != 200) return null;

            JsonNode daily = objectMapper.readTree(wRes.body()).path("daily");
            JsonNode tMaxNode = daily.path("temperature_2m_max").path(0);
            JsonNode tMinNode = daily.path("temperature_2m_min").path(0);
            if (tMaxNode.isMissingNode() || tMinNode.isMissingNode()) return null;

            int code = daily.path("weather_code").path(0).asInt(0);
            String desc = mapWeatherCode(code);
            StringBuilder sb = new StringBuilder();
            sb.append(city).append("，").append(desc).append("，")
              .append(tMinNode.asString("")).append("°C ~ ").append(tMaxNode.asString("")).append("°C");

            JsonNode rainProbNode = daily.path("precipitation_probability_max").path(0);
            if (!rainProbNode.isMissingNode() && !rainProbNode.isNull()) {
                sb.append("，降水概率 ").append(rainProbNode.asString("")).append("%");
            }
            JsonNode precipSumNode = daily.path("precipitation_sum").path(0);
            if (!precipSumNode.isMissingNode() && !precipSumNode.isNull()) {
                sb.append("，预计降水量 ").append(precipSumNode.asString("")).append("mm");
            }
            return sb.toString();
        } catch (Exception e) {
            log.debug("查询天气失败，跳过天气段落: {}", e.getMessage());
            return null;
        }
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

            String channel = (wechatChannel == null || wechatChannel.isBlank()) ? "wechat" : wechatChannel.trim();
            Map<String, Object> payloadMap = new LinkedHashMap<>();
            payloadMap.put("wechatProvider", wechatProvider != null ? wechatProvider.trim() : "pushplus");
            payloadMap.put("wechatChannel", channel);
            payloadMap.put("wechatToken", wechatToken.trim());
            payloadMap.put("city", city != null ? city : "");
            String payload = objectMapper.writeValueAsString(payloadMap);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + qstashToken.trim())
                    .header("Content-Type", "application/json")
                    .header("Upstash-Forward-Content-Type", "application/json")
                    .header("Upstash-Cron", cronExpr)
                    .header("Upstash-Retries", "0");

            if (qstashRelaySecret != null && !qstashRelaySecret.isBlank()) {
                reqBuilder.header("Upstash-Forward-X-Relay-Secret", qstashRelaySecret.trim());
            }

            HttpRequest req = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                String scheduleId = objectMapper.readTree(response.body()).path("scheduleId").asString("");
                if (!scheduleId.isBlank()) {
                    log.info("已创建每日 AI 早报云端定时任务: time={}, scheduleId={}", time, scheduleId);
                    return scheduleId;
                }
            }
            throw new RuntimeException("QStash 创建定时早报失败: status=" + response.statusCode() + ", body=" + response.body());
        } catch (Exception e) {
            throw new RuntimeException("创建每日早报定时失败: " + e.getMessage(), e);
        }
    }

    private void deleteAllBriefingSchedules(String knownScheduleId) {
        Set<String> idsToDelete = new LinkedHashSet<>();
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
                    JsonNode arr = objectMapper.readTree(resp.body());
                    if (arr.isArray()) {
                        for (JsonNode item : arr) {
                            String dest = item.path("destination").asString("");
                            String id = item.path("scheduleId").asString("");
                            if (dest.contains("/briefing") && !id.isBlank()) {
                                idsToDelete.add(id);
                            }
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
            String commandBody = objectMapper.writeValueAsString(List.of("SET", key, value));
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
            if (res.statusCode() >= 200 && res.statusCode() < 300 && res.body() != null) {
                JsonNode resultNode = objectMapper.readTree(res.body()).path("result");
                if (!resultNode.isMissingNode() && !resultNode.isNull()) {
                    return resultNode.asString("");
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
}
