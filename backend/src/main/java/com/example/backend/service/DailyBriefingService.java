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
import java.time.format.DateTimeFormatter;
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

    @Value("${weather.qweather.api-key:}")
    private String qweatherApiKey;

    @Value("${weather.qweather.api-host:}")
    private String qweatherApiHost;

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
     * 三级智能天气查询：
     * 1. 香港 / Hong Kong / HK -> 直连香港天文台（HKO）官方免费开放 API（最权威准确）
     * 2. 其他城市若配置了 QWEATHER_API_KEY -> 调用和风天气（中国气象局权威数据）
     * 3. 兜底 -> 优化版 Open-Meteo（附当前实况气温与预计降水量 mm）
     */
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
            String todayYmd = LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                    .format(DateTimeFormatter.ofPattern("yyyyMMdd"));

            // 1. 本港地区当日天气预报（flw）：永远对应“今日”权威预报文案
            String flwDesc = null;
            try {
                HttpRequest flwReq = HttpRequest.newBuilder()
                        .uri(URI.create("https://data.weather.gov.hk/weatherAPI/opendata/weather.php?dataType=flw&lang=sc"))
                        .timeout(Duration.ofSeconds(6)).GET().build();
                HttpResponse<String> flwRes = httpClient.send(flwReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (flwRes.statusCode() == 200 && flwRes.body() != null) {
                    flwDesc = extractJsonString(flwRes.body(), "forecastDesc");
                }
            } catch (Exception ignored) {
            }

            // 2. 当前实况气温（rhrread）：取“香港天文台”站实时温度
            String currentTemp = null;
            try {
                HttpRequest rhrReq = HttpRequest.newBuilder()
                        .uri(URI.create("https://data.weather.gov.hk/weatherAPI/opendata/weather.php?dataType=rhrread&lang=sc"))
                        .timeout(Duration.ofSeconds(6)).GET().build();
                HttpResponse<String> rhrRes = httpClient.send(rhrReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (rhrRes.statusCode() == 200 && rhrRes.body() != null) {
                    Matcher tm = Pattern.compile("\"place\"\\s*:\\s*\"香港天文台\"[^{}]*\"value\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)")
                            .matcher(rhrRes.body());
                    if (tm.find()) {
                        currentTemp = tm.group(1);
                    }
                }
            } catch (Exception ignored) {
            }

            // 3. 九天预报（fnd）：严格核对 forecastDate == todayYmd，避免中午前后滚动成“明天”的气温
            String minTemp = null;
            String maxTemp = null;
            String psr = null;
            String fndWeather = null;
            try {
                HttpRequest fndReq = HttpRequest.newBuilder()
                        .uri(URI.create("https://data.weather.gov.hk/weatherAPI/opendata/weather.php?dataType=fnd&lang=sc"))
                        .timeout(Duration.ofSeconds(6)).GET().build();
                HttpResponse<String> fndRes = httpClient.send(fndReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (fndRes.statusCode() == 200 && fndRes.body() != null) {
                    String dateMarker = "\"forecastDate\":\"" + todayYmd + "\"";
                    int idx = fndRes.body().indexOf(dateMarker);
                    if (idx < 0) {
                        Matcher dm = Pattern.compile("\"forecastDate\"\\s*:\\s*\"" + todayYmd + "\"").matcher(fndRes.body());
                        if (dm.find()) idx = dm.start();
                    }
                    if (idx >= 0) {
                        String todaySlice = fndRes.body().substring(idx, Math.min(fndRes.body().length(), idx + 900));
                        fndWeather = extractJsonString(todaySlice, "forecastWeather");
                        psr = extractJsonString(todaySlice, "PSR");
                        maxTemp = extractNestedNumber(todaySlice, "forecastMaxtemp", "value");
                        minTemp = extractNestedNumber(todaySlice, "forecastMintemp", "value");
                    }
                }
            } catch (Exception ignored) {
            }

            if (flwDesc == null && maxTemp == null && currentTemp == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder("香港（香港天文台官方今日预报）");
            if (currentTemp != null) {
                sb.append("，当前实况 ").append(currentTemp).append("°C");
            }
            if (minTemp != null && maxTemp != null) {
                sb.append("，今日气温 ").append(minTemp).append("°C ~ ").append(maxTemp).append("°C");
            }
            if (flwDesc != null && !flwDesc.isBlank()) {
                sb.append("，").append(flwDesc.trim());
            } else if (fndWeather != null && !fndWeather.isBlank()) {
                sb.append("，").append(fndWeather.trim());
            }
            if (psr != null && !psr.isBlank()) {
                sb.append("，降雨概率：").append(psr);
            }
            return sb.toString();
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

            int locIdx = geoJson.indexOf("\"location\"");
            if (locIdx < 0) return null;
            String locSection = geoJson.substring(locIdx);
            String locationId = extractJsonString(locSection, "id");
            String cityName = extractJsonString(locSection, "name");
            if (locationId == null || locationId.isBlank()) return null;

            String dailyJson = fetchTextWithGzip(weatherBase + "/3d?location=" + locationId, key);
            if (dailyJson == null) return null;
            int dailyIdx = dailyJson.indexOf("\"daily\"");
            if (dailyIdx < 0) return null;
            String day0 = dailyJson.substring(dailyIdx);

            String tMin = extractJsonString(day0, "tempMin");
            String tMax = extractJsonString(day0, "tempMax");
            String textDay = extractJsonString(day0, "textDay");
            String textNight = extractJsonString(day0, "textNight");
            String precip = extractJsonString(day0, "precip");
            if (tMin == null || tMax == null) return null;

            String weatherDesc = (textDay != null && textNight != null && !textDay.equals(textNight))
                    ? "白天" + textDay + "、夜间" + textNight
                    : (textDay != null ? textDay : "未知");

            StringBuilder sb = new StringBuilder();
            sb.append(cityName != null ? cityName : city)
              .append("（和风天气），")
              .append(weatherDesc)
              .append("，").append(tMin).append("°C ~ ").append(tMax).append("°C");
            if (precip != null && !precip.isBlank() && !"0.0".equals(precip)) {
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
            try (java.util.zip.GZIPInputStream gis = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(res.body()))) {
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

            String lat = extractJsonNumber(geoRes.body(), "latitude");
            String lon = extractJsonNumber(geoRes.body(), "longitude");
            if (lat == null || lon == null) return null;

            String forecastUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                    + "&current=temperature_2m&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum&timezone=Asia%2FShanghai&forecast_days=1";
            HttpRequest wReq = HttpRequest.newBuilder().uri(URI.create(forecastUrl)).timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> wRes = httpClient.send(wReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (wRes.statusCode() != 200) return null;

            String codeStr = extractFirstArrayNumber(wRes.body(), "weather_code");
            String tMax = extractFirstArrayNumber(wRes.body(), "temperature_2m_max");
            String tMin = extractFirstArrayNumber(wRes.body(), "temperature_2m_min");
            String rainProb = extractFirstArrayNumber(wRes.body(), "precipitation_probability_max");
            String precipSum = extractFirstArrayNumber(wRes.body(), "precipitation_sum");
            if (tMax == null || tMin == null) return null;

            int code = codeStr != null ? (int) Double.parseDouble(codeStr) : 0;
            String desc = mapWeatherCode(code);
            StringBuilder sb = new StringBuilder();
            sb.append(city).append("，").append(desc).append("，").append(tMin).append("°C ~ ").append(tMax).append("°C");
            if (rainProb != null) {
                sb.append("，降水概率 ").append(rainProb).append("%");
            }
            if (precipSum != null) {
                sb.append("，预计降水量 ").append(precipSum).append("mm");
            }
            return sb.toString();
        } catch (Exception e) {
            log.debug("查询天气失败，跳过天气段落: {}", e.getMessage());
            return null;
        }
    }

    private static String extractNestedNumber(String json, String outerKey, String innerKey) {
        Matcher m = Pattern.compile("\"" + outerKey + "\"\\s*:\\s*\\{[^{}]*\"" + innerKey + "\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").matcher(json);
        return m.find() ? m.group(1) : null;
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
