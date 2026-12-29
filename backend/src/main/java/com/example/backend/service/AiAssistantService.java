package com.example.backend.service;

import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 云端 AI 助手服务：通过 OpenAI 兼容协议调用 QwenCloud（通义千问），
 * 实现自然语言解析任务与大任务步骤拆解，零本地模型占用。
 */
@Service
public class AiAssistantService {

    private static final Logger log = LoggerFactory.getLogger(AiAssistantService.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");

    private final RestClient restClient = RestClient.create();

    @Value("${ai.api-key:}")
    private String apiKey;

    @Value("${ai.base-url:https://api.siliconflow.cn/v1/chat/completions}")
    private String baseUrl;

    @Value("${ai.model:deepseek-ai/DeepSeek-V4.1-Flash}")
    private String model;

    @Value("${ai.vision-model:Qwen/Qwen2.5-VL-72B-Instruct}")
    private String visionModel;

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }

    public String getModel() {
        return model;
    }

    /**
     * 将自然语言或票据/截图拆解为 1 至多个标准化任务对象（统一标题、结构化备注与智能默认提醒时间）。
     */
    public List<Map<String, Object>> parseTasks(String prompt, List<Project> projects) {
        return parseTasks(prompt, null, projects);
    }

    public List<Map<String, Object>> parseTasks(String prompt, String imageDataUrl, List<Project> projects) {
        if (!isConfigured()) {
            throw new IllegalStateException("未配置 ai.api-key");
        }

        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        String[] cnWeek = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        StringBuilder calendarRef = new StringBuilder();
        DateTimeFormatter dayFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd");
        for (int i = 0; i < 14; i++) {
            LocalDateTime d = now.plusDays(i);
            String prefix = i == 0 ? "今天" : (i == 1 ? "明天" : (i == 2 ? "后天" : ("+" + i + "天")));
            if (i > 0) calendarRef.append("，");
            calendarRef.append(prefix).append("=").append(d.format(dayFmt))
                    .append("(").append(cnWeek[d.getDayOfWeek().getValue()]).append(")");
        }

        String projectListText = projects.stream()
                .map(p -> p.getId() + ":" + p.getName())
                .collect(Collectors.joining(", "));

        String systemPrompt = """
                你是 ActiDuo 日程与票据结构化解析引擎。
                当前精确北京时间：%s（%s）。
                未来14天公历对照表：[%s]。
                可用项目列表（id:名称）：[%s]。

                请从用户的文字描述或上传的图片（如电影票、演出票、车票机票、预约单、活动海报、聊天截图）中提取 1 个或多个独立日程，并严格只输出一个合法 JSON 数组（禁止输出 markdown 代码块或任何解释文字）。
                数组每个对象必须遵循以下【统一输出规范】：
                1. "title"（字符串，必填）：
                   - 剔除“明天/晚上8点/记得提醒我/去”等时间与口语冗余，统一提炼为干净精炼的「核心事项名称」。
                   - 示例："看电影《破·地狱》"、"健身房练腿"、"团队周会"、"深圳港大医院洗牙"。
                2. "description"（字符串或 null）：
                   - 若图片或文字包含具体场地、座位、场次、取票码、预约号或明确注意事项，严格按固定键值与 ` ｜ ` 分隔拼接（仅保留实际存在的项，绝不编造）：
                     例如："地点：英皇戏院 ｜ 座位：3号厅 F排08座" 或 "地点：深圳港大医院 ｜ 凭证：预约号 8821"。
                   - 若普通一句话日程没有任何额外场地或细节，必须输出 null（严禁复读标题，严禁自行编造“记得带水杯”之类的废话）。
                3. "dueDate"（字符串或 null，格式严格为 yyyy-MM-dd'T'HH:mm）：
                   - 事项开始/开场/发车/截止时间（电影票/车票/预约单取开场或发车时间）。
                   - 若只提到日期未提具体几点，默认设为当天 09:00；完全未提日期则为 null。
                4. "wechatRemindAt"（字符串或 null，格式严格为 yyyy-MM-dd'T'HH:mm）：
                   - 若用户明确说了提醒时间（如“提前2小时提醒”“明早9点提醒”），严格按用户指定计算；
                   - 若用户明确写“不提醒/不用提醒”，输出 null；
                   - 若用户未提及提醒时间但有明确的 dueDate，请按统一规则自动推算默认提醒时间：
                     • 航班 / 高铁 / 火车出行：比 dueDate 提前 2 小时；
                     • 看电影 / 演出 / 聚餐 / 健身 / 剪发 / 医院看诊等需出门事项：比 dueDate 提前 1 小时；
                     • 线上会议 / 交作业报告 / 抢票 / 打电话等节点事项：比 dueDate 提前 30 分钟；
                     • 纯日期型事项（dueDate 为 09:00 且无具体时刻）：设为当天 09:00。
                5. "projectId"（数字或 null）：
                   - 从可用项目列表中匹配最贴切的数字 ID；无法判断则选第一个项目 ID；列表为空则为 null。
                """.formatted(
                now.format(FMT),
                cnWeek[now.getDayOfWeek().getValue()],
                calendarRef,
                projectListText
        );

        boolean hasImage = imageDataUrl != null && !imageDataUrl.isBlank();
        String userText = (prompt == null || prompt.isBlank())
                ? "请识别这张图片中的票据或日程信息，按统一规范提取任务并自动推算提醒时间。"
                : prompt;

        String raw = hasImage
                ? callVisionChatCompletion(systemPrompt, userText, imageDataUrl)
                : callChatCompletion(systemPrompt, userText, 0.1);
        String json = stripCodeFences(raw);

        List<Map<String, Object>> results = new ArrayList<>();
        for (String objJson : splitJsonObjects(json)) {
            String title = extractJsonString(objJson, "title");
            if (title == null || title.isBlank()) {
                continue;
            }
            String description = extractJsonString(objJson, "description");
            String dueDate = normalizeParsedDateTime(extractJsonString(objJson, "dueDate"));
            String remindAt = normalizeParsedDateTime(extractJsonString(objJson, "wechatRemindAt"));
            remindAt = adjustPastReminderIfDueFuture(dueDate, remindAt, now);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", title.trim());
            item.put("description", (description != null && !description.isBlank()) ? description.trim() : null);
            item.put("dueDate", dueDate);
            item.put("wechatRemindAt", remindAt);
            item.put("projectId", extractJsonLong(objJson, "projectId"));
            results.add(item);
        }
        return results;
    }

    private String normalizeParsedDateTime(String raw) {
        if (raw == null || raw.isBlank() || "null".equalsIgnoreCase(raw.trim())) {
            return null;
        }
        String cleaned = raw.trim().replace(' ', 'T');
        if (cleaned.length() >= 16) {
            cleaned = cleaned.substring(0, 16);
        }
        try {
            LocalDateTime.parse(cleaned, FMT);
            return cleaned;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 若事项本身尚未开始（dueDate > now），但自动提前 1 小时算出的提醒时间已早于当前时刻，
     * 自动修正为开始前 10 分钟（或当前时间 +3 分钟），避免创建出已过期的无效提醒。
     */
    private String adjustPastReminderIfDueFuture(String dueDateStr, String remindAtStr, LocalDateTime now) {
        if (remindAtStr == null || dueDateStr == null) {
            return remindAtStr;
        }
        try {
            LocalDateTime due = LocalDateTime.parse(dueDateStr, FMT);
            LocalDateTime rem = LocalDateTime.parse(remindAtStr, FMT);
            if (due.isAfter(now.plusMinutes(3)) && !rem.isAfter(now)) {
                LocalDateTime candidate = due.minusMinutes(10);
                if (!candidate.isAfter(now)) {
                    candidate = now.plusMinutes(3);
                }
                return candidate.isBefore(due) ? candidate.format(FMT) : now.plusMinutes(2).format(FMT);
            }
        } catch (Exception ignored) {
        }
        return remindAtStr;
    }

    /**
     * 从 JSON 数组/混合文本中按括号深度安全切分出每个顶层 {...} 对象字符串。
     * （会跳过字符串引号内的花括号，避免备注里的符号干扰切分。）
     */
    private List<String> splitJsonObjects(String json) {
        List<String> objs = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return objs;
        }
        int depth = 0;
        int start = -1;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{') {
                if (depth == 0) {
                    start = i;
                }
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start != -1) {
                    objs.add(json.substring(start, i + 1));
                    start = -1;
                }
            }
        }
        return objs;
    }

    public String breakdownTask(String title, String description) {
        if (!isConfigured()) {
            throw new IllegalStateException("未配置 ai.api-key");
        }

        String systemPrompt = """
                你是高效任务拆解助手。请根据用户的任务标题和已有备注，将其拆解为 3 到 5 个清晰、可直接执行的步骤清单。
                直接输出纯文本编号列表（1. ... 2. ...），不要多余寒暄。
                """;
        String userContent = "任务标题：" + title +
                (description != null && !description.isBlank() ? "\n已有备注：" + description : "");
        return callChatCompletion(systemPrompt, userContent).trim();
    }

    /**
     * 根据当前未完成任务列表与今日天气，生成贴心私人管家风格的「每日早安行动简报」。
     * 明确区分「已逾期」「正在进行中」「即将到期」「其他待办」，避免 AI 把已过期任务误判为近期任务。
     */
    public String generateDailyBriefing(List<Task> activeTasks, String weatherSummary) {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        String[] weekDays = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        String todayHeader = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                + " " + weekDays[now.getDayOfWeek().getValue()];

        if (activeTasks == null || activeTasks.isEmpty()) {
            String weatherLine = (weatherSummary != null && !weatherSummary.isBlank())
                    ? "\n🌤 今日天气：" + weatherSummary : "";
            return "☀️ 早安！今天是 " + todayHeader + weatherLine + "\n\n目前所有待办都已经清空啦，好好享受轻松自在的一天吧！";
        }

        if (!isConfigured()) {
            throw new IllegalStateException("未配置 ai.api-key");
        }

        List<String> overdueLines = new ArrayList<>();
        List<String> inProgressLines = new ArrayList<>();
        List<String> soonLines = new ArrayList<>();
        List<String> laterLines = new ArrayList<>();

        LocalDateTime sevenDaysLater = now.plusDays(7);
        List<Task> sorted = activeTasks.stream()
                .sorted((a, b) -> {
                    String da = a.getDueDate() != null ? a.getDueDate() : "9999";
                    String db = b.getDueDate() != null ? b.getDueDate() : "9999";
                    return da.compareTo(db);
                })
                .toList();

        String[] cnWeekdays = {"", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期天"};
        for (Task t : sorted) {
            String proj = t.getProject() != null ? t.getProject().getName() : "未分类";
            String desc = (t.getDescription() != null && !t.getDescription().isBlank())
                    ? "（备注：" + t.getDescription().trim() + "）" : "";
            LocalDateTime due = null;
            String dueWithWeekday = null;
            if (t.getDueDate() != null && !t.getDueDate().isBlank()) {
                try {
                    due = LocalDateTime.parse(t.getDueDate(), FMT);
                    String wd = cnWeekdays[due.getDayOfWeek().getValue()];
                    dueWithWeekday = due.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) + " " + wd + " " + due.format(DateTimeFormatter.ofPattern("HH:mm"));
                } catch (Exception ignored) {
                    dueWithWeekday = t.getDueDate().replace('T', ' ');
                }
            }

            if (due != null && due.isBefore(now)) {
                long overdueHours = Math.max(1, Duration.between(due, now).toHours());
                String overdueTag = overdueHours >= 24
                        ? "已逾期" + (overdueHours / 24) + "天"
                        : "已逾期" + overdueHours + "小时";
                overdueLines.add(String.format("• %s（截止 %s，%s）[项目:%s]%s",
                        t.getTitle(), dueWithWeekday, overdueTag, proj, desc));
            } else if ("IN_PROGRESS".equalsIgnoreCase(t.getStatus())) {
                String dueTag = dueWithWeekday != null ? "（截止 " + dueWithWeekday + "）" : "";
                inProgressLines.add(String.format("• %s%s[项目:%s]%s", t.getTitle(), dueTag, proj, desc));
            } else if (due != null && !due.isAfter(sevenDaysLater)) {
                long daysLeft = Duration.between(now.toLocalDate().atStartOfDay(), due.toLocalDate().atStartOfDay()).toDays();
                String leftTag = daysLeft <= 0 ? "今天到期" : (daysLeft == 1 ? "明天到期" : daysLeft + "天后到期");
                soonLines.add(String.format("• %s（截止 %s，%s）[项目:%s]%s",
                        t.getTitle(), dueWithWeekday, leftTag, proj, desc));
            } else {
                String dueTag = dueWithWeekday != null ? "（截止 " + dueWithWeekday + "）" : "（无截止时间）";
                laterLines.add(String.format("• %s%s[项目:%s]%s", t.getTitle(), dueTag, proj, desc));
            }
        }

        StringBuilder structured = new StringBuilder();
        structured.append("当前北京时间：").append(todayHeader).append("\n");
        if (weatherSummary != null && !weatherSummary.isBlank()) {
            structured.append("今日当地天气：").append(weatherSummary).append("\n");
        }
        structured.append("\n【已逾期任务（共").append(overdueLines.size()).append("项）】\n")
                .append(overdueLines.isEmpty() ? "无\n" : String.join("\n", overdueLines) + "\n");
        structured.append("\n【进行中（共").append(inProgressLines.size()).append("项）】\n")
                .append(inProgressLines.isEmpty() ? "无\n" : String.join("\n", inProgressLines) + "\n");
        structured.append("\n【7天内到期（共").append(soonLines.size()).append("项）】\n")
                .append(soonLines.isEmpty() ? "无\n" : String.join("\n", soonLines) + "\n");
        structured.append("\n【远期与其他待办（共").append(laterLines.size()).append("项）】\n")
                .append(laterLines.isEmpty() ? "无\n" : String.join("\n", laterLines) + "\n");

        String systemPrompt = """
                你是 ActiDuo 私人生活与工作管家，你的主人叫「小猪」（自然亲切地称呼「小猪主人」或「小猪」即可）。
                注意：你发送这条早报的此刻就是输入里给出的「当前北京时间」，主人此刻正在看这条早报，请基于这个真实时间点给出自然、务实、像真人助理一样的早安简报（不要输出标题行，直接从问候开始）：

                🌤️ 1句自然简短的早安问候（带“小猪主人”或“小猪”，语气自然不做作）
                天气播报与穿衣/带伞小提醒（紧接在问候语下一行，中间不要空行；若无天气信息则省略此行）

                ⚠️ 已逾期：暂无（若有逾期任务则换行用 • 列出，必须明确标出已逾期，绝不要说成“最近期”；若无则直接写“暂无”，不要加多余废话）
                🔥 进行中：暂无（若有则换行用 • 列出；若无直接写“暂无”，与上一行之间不要空行）
                ⏳ 7天内到期：暂无（若有则换行用 • 列出；若无直接写“暂无”，与上一行之间不要空行）
                🌱 远期与其他待办：
                • 任务标题（截止 YYYY-MM-DD 星期X HH:mm）

                💡 管家今日建议：
                1. 结合此刻时间、天气或即将到来的日程给出1~2句真正有用的具体建议

                严格排版要求：
                - 任务列表里的每一条保持极简格式：`• 任务标题（截止 YYYY-MM-DD 星期X HH:mm）`（逾期项可加 `，已逾期X天`），不要把备注和项目名堆砌在任务条目后面，也不要写“提醒时间”；
                - 日期必须原样保留输入里提供的“YYYY-MM-DD 星期X HH:mm”（带年份与星期几）；
                - 四个状态栏（⚠️ / 🔥 / ⏳ / 🌱）之间**不要插入空行**，整体紧凑清晰；仅在天气段之后、以及 💡 管家今日建议 之前各空 1 行；
                - 纯文本输出，禁止使用 markdown 的 ** 或 #，字数控制在 200~300 字。
                """;

        return callChatCompletion(systemPrompt, structured.toString()).trim();
    }

    /**
     * 通用 OpenAI 兼容协议 Chat Completions 调用封装。
     */
    private String callChatCompletion(String systemPrompt, String userPrompt) {
        return callChatCompletion(systemPrompt, userPrompt, 0.2);
    }

    @SuppressWarnings("unchecked")
    private String callChatCompletion(String systemPrompt, String userPrompt, double temperature) {
        Map<String, Object> body = Map.of(
                "model", model,
                "temperature", temperature,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)
                )
        );
        return executeCompletionRequest(body);
    }

    /**
     * 多模态视觉模型调用封装（用于识别电影票、车票、预约截图等）；若首选视觉模型不可用则自动降级备用视觉模型。
     */
    private String callVisionChatCompletion(String systemPrompt, String userPrompt, String imageDataUrl) {
        List<Map<String, Object>> userContent = List.of(
                Map.of("type", "image_url", "image_url", Map.of("url", imageDataUrl)),
                Map.of("type", "text", "text", userPrompt)
        );
        String primaryVision = (visionModel != null && !visionModel.isBlank())
                ? visionModel.trim()
                : "Qwen/Qwen2.5-VL-72B-Instruct";
        try {
            return executeCompletionRequest(Map.of(
                    "model", primaryVision,
                    "temperature", 0.1,
                    "messages", List.of(
                            Map.of("role", "system", "content", systemPrompt),
                            Map.of("role", "user", "content", userContent)
                    )
            ));
        } catch (Exception firstErr) {
            String fallbackVision = "Qwen/Qwen2.5-VL-7B-Instruct";
            if (primaryVision.equals(fallbackVision)) {
                throw firstErr;
            }
            log.warn("首选视觉模型 {} 调用失败，尝试备用模型 {}: {}", primaryVision, fallbackVision, firstErr.getMessage());
            return executeCompletionRequest(Map.of(
                    "model", fallbackVision,
                    "temperature", 0.1,
                    "messages", List.of(
                            Map.of("role", "system", "content", systemPrompt),
                            Map.of("role", "user", "content", userContent)
                    )
            ));
        }
    }

    @SuppressWarnings("unchecked")
    private String executeCompletionRequest(Map<String, Object> body) {
        String cleanKey = apiKey.trim().replaceFirst("(?i)^Bearer\\s+", "");
        Map<String, Object> response = restClient.post()
                .uri(baseUrl.trim())
                .header("Authorization", "Bearer " + cleanKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(Map.class);

        if (response == null) {
            throw new RuntimeException("AI 接口返回为空");
        }
        List<Map<String, Object>> choices = (List<Map<String, Object>>) response.get("choices");
        if (choices == null || choices.isEmpty()) {
            log.error("AI 返回异常: {}", response);
            throw new RuntimeException("AI 未返回有效内容");
        }
        Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");
        String content = message != null && message.get("content") != null
                ? message.get("content").toString()
                : "";
        return content.replaceAll("(?s)<think>.*?</think>\\s*", "").trim();
    }

    private String stripCodeFences(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.startsWith("```")) {
            trimmed = trimmed.replaceFirst("^```[a-zA-Z]*\\s*", "");
            trimmed = trimmed.replaceFirst("\\s*```$", "");
        }
        return trimmed.trim();
    }

    private String extractJsonString(String json, String key) {
        Pattern p = Pattern.compile("\"" + key + "\"\\s*:\\s*(null|\"((?:\\\\.|[^\"\\\\])*)\")");
        Matcher m = p.matcher(json);
        if (!m.find() || "null".equals(m.group(1))) {
            return null;
        }
        String val = m.group(2);
        return val == null ? null : val.replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\");
    }

    private Long extractJsonLong(String json, String key) {
        Pattern p = Pattern.compile("\"" + key + "\"\\s*:\\s*(null|\\d+)");
        Matcher m = p.matcher(json);
        if (!m.find() || "null".equals(m.group(1))) {
            return null;
        }
        return Long.parseLong(m.group(1));
    }
}
