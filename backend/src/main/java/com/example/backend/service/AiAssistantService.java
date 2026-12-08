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

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }

    public String getModel() {
        return model;
    }

    /**
     * 将自然语言拆解为 1 至多个结构化任务对象（支持批量输入，如用分号隔开多件事）。
     *
     * @param prompt   用户输入的自然语言指令
     * @param projects 当前工作区所有项目列表（用于 AI 自动匹配归属项目）
     * @return 解析后的任务字典列表
     */
    public List<Map<String, Object>> parseTasks(String prompt, List<Project> projects) {
        if (!isConfigured()) {
            throw new IllegalStateException("未配置 ai.api-key");
        }

        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        String projectListText = projects.stream()
                .map(p -> p.getId() + ":" + p.getName())
                .collect(Collectors.joining(", "));

        String systemPrompt = """
                你是 ActiDuo 任务看板智能解析助手。当前本地时间是 %s（星期%s）。
                可用项目列表（id:名称）：[%s]。
                用户可能会在一句话里写 1 个或多个独立的任务/日程（常用分号、句号、换行或不同日期分隔）。
                请拆分成对应数量的独立任务，并严格返回一个合法的 JSON 数组（不要输出任何 markdown 代码块或多余解释），数组每个元素包含以下字段：
                - title: 简明任务标题（字符串）
                - description: 该条任务自己的补充备注细节（字符串或 null，不要把其他独立任务塞进备注里）
                - dueDate: 该条任务的截止/发生时间，格式 yyyy-MM-dd'T'HH:mm（如未提及具体时间点但提及日期，默认 09:00；完全未提及则为 null）
                - wechatRemindAt: 该条任务的微信提醒时间，格式 yyyy-MM-dd'T'HH:mm（如未提及则为 null）
                - projectId: 最匹配的项目数字 ID（无法判断则选第一个项目 ID，没有项目则为 null）
                """.formatted(now.format(FMT), now.getDayOfWeek().getValue(), projectListText);

        String raw = callChatCompletion(systemPrompt, prompt);
        String json = stripCodeFences(raw);

        List<Map<String, Object>> results = new ArrayList<>();
        for (String objJson : splitJsonObjects(json)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", extractJsonString(objJson, "title"));
            item.put("description", extractJsonString(objJson, "description"));
            item.put("dueDate", extractJsonString(objJson, "dueDate"));
            item.put("wechatRemindAt", extractJsonString(objJson, "wechatRemindAt"));
            item.put("projectId", extractJsonLong(objJson, "projectId"));
            if (item.get("title") != null) {
                results.add(item);
            }
        }
        return results;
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

        for (Task t : sorted) {
            String proj = t.getProject() != null ? t.getProject().getName() : "未分类";
            String desc = (t.getDescription() != null && !t.getDescription().isBlank())
                    ? "（备注：" + t.getDescription().trim() + "）" : "";
            LocalDateTime due = null;
            if (t.getDueDate() != null && !t.getDueDate().isBlank()) {
                try {
                    due = LocalDateTime.parse(t.getDueDate(), FMT);
                } catch (Exception ignored) {
                }
            }

            if (due != null && due.isBefore(now)) {
                long overdueHours = Math.max(1, Duration.between(due, now).toHours());
                String overdueTag = overdueHours >= 24
                        ? "已逾期" + (overdueHours / 24) + "天"
                        : "已逾期" + overdueHours + "小时";
                overdueLines.add(String.format("• [%s] %s（截止 %s，%s）%s",
                        proj, t.getTitle(), t.getDueDate().replace('T', ' '), overdueTag, desc));
            } else if ("IN_PROGRESS".equalsIgnoreCase(t.getStatus())) {
                String dueTag = t.getDueDate() != null ? "，截止 " + t.getDueDate().replace('T', ' ') : "";
                inProgressLines.add(String.format("• [%s] %s%s%s", proj, t.getTitle(), dueTag, desc));
            } else if (due != null && !due.isAfter(sevenDaysLater)) {
                long daysLeft = Duration.between(now.toLocalDate().atStartOfDay(), due.toLocalDate().atStartOfDay()).toDays();
                String leftTag = daysLeft <= 0 ? "今天到期" : (daysLeft == 1 ? "明天到期" : daysLeft + "天后到期");
                soonLines.add(String.format("• [%s] %s（截止 %s，%s）%s",
                        proj, t.getTitle(), t.getDueDate().replace('T', ' '), leftTag, desc));
            } else {
                String dueTag = t.getDueDate() != null ? "（截止 " + t.getDueDate().replace('T', ' ') + "）" : "（无截止时间）";
                laterLines.add(String.format("• [%s] %s%s%s", proj, t.getTitle(), dueTag, desc));
            }
        }

        StringBuilder structured = new StringBuilder();
        structured.append("当前北京时间：").append(todayHeader).append("\n");
        if (weatherSummary != null && !weatherSummary.isBlank()) {
            structured.append("今日当地天气：").append(weatherSummary).append("\n");
        }
        structured.append("\n【已逾期任务（共").append(overdueLines.size()).append("项）】\n")
                .append(overdueLines.isEmpty() ? "无\n" : String.join("\n", overdueLines) + "\n");
        structured.append("\n【正在进行中（共").append(inProgressLines.size()).append("项）】\n")
                .append(inProgressLines.isEmpty() ? "无\n" : String.join("\n", inProgressLines) + "\n");
        structured.append("\n【7天内即将到期（共").append(soonLines.size()).append("项）】\n")
                .append(soonLines.isEmpty() ? "无\n" : String.join("\n", soonLines) + "\n");
        structured.append("\n【远期与其他待办（共").append(laterLines.size()).append("项）】\n")
                .append(laterLines.isEmpty() ? "无\n" : String.join("\n", laterLines) + "\n");

        String systemPrompt = """
                你是 ActiDuo 贴心私人生活与工作管家。请根据已分类好的时间、天气和任务清单，写一份温暖、清晰、像真人管家一样的「每日早安简报」：
                1. 开头：温暖早安问候；若提供了天气信息，顺带给一句贴心的穿衣/带伞小提醒；
                2. 重点提醒「⚠️ 已逾期」：如果有已逾期任务，必须明确指出它“已经过期了”，提醒用户尽快收尾、改期或清理，绝对不要把已逾期说成“最近期”；
                3. 梳理「🔥 正在进行中」与「⏳ 近期即将到期」：按清晰小节列出，保留带年份的截止时间（如 2026-12-08 18:00），同一项目合并表达、不要写“提醒时间”；
                4. 远期任务一两句轻轻带过即可；
                5. 结尾：给出 2 句具体可落地的「💡 管家今日建议」（先做什么、再做什么）。
                要求：纯文本排版（可用少量 emoji 和 • 分条，不要用 markdown 的 ** 或 #），适合手机微信阅读，字数控制在 260~360 字。
                """;

        return callChatCompletion(systemPrompt, structured.toString()).trim();
    }

    /**
     * 通用 OpenAI 兼容协议 Chat Completions 调用封装。
     */
    @SuppressWarnings("unchecked")
    private String callChatCompletion(String systemPrompt, String userPrompt) {
        Map<String, Object> body = Map.of(
                "model", model,
                "temperature", 0.2,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)
                )
        );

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
