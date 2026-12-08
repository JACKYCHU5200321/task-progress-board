package com.example.backend.service;

import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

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

    @Value("${ai.model:Qwen/Qwen3.8-27B}")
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
     * 根据当前未完成任务列表生成今日行动早报（包含逾期提醒、今日聚焦与未来7天预告）。
     *
     * @param activeTasks 所有未完成的任务
     * @return 适合微信阅读的纯文本早报内容
     */
    public String generateDailyBriefing(List<Task> activeTasks) {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        if (activeTasks == null || activeTasks.isEmpty()) {
            return "☀️ 早安！今天暂无待办任务，祝你拥有轻松高效的一天！";
        }

        if (!isConfigured()) {
            throw new IllegalStateException("未配置 ai.api-key");
        }

        Map<String, List<Task>> byProject = activeTasks.stream()
                .collect(Collectors.groupingBy(
                        t -> t.getProject() != null ? t.getProject().getName() : "未分类",
                        LinkedHashMap::new,
                        Collectors.toList()
                ));

        StringBuilder groupedText = new StringBuilder();
        byProject.forEach((projName, list) -> {
            groupedText.append("【").append(projName).append("】\n");
            for (Task t : list) {
                String due = (t.getDueDate() != null && !t.getDueDate().isBlank())
                        ? t.getDueDate().replace('T', ' ')
                        : "无截止";
                groupedText.append("• ").append(t.getTitle()).append(" (").append(due).append(")");
                if (t.getDescription() != null && !t.getDescription().isBlank()) {
                    groupedText.append(" - ").append(t.getDescription().trim());
                }
                groupedText.append("\n");
            }
        });

        String systemPrompt = """
                你是 ActiDuo 贴心效率助手。现在是 %s。
                请根据已按项目分好组的待办任务，写一份有温度、适合手机微信窄屏阅读的「每日早安行动简报」，严格包含以下三部分：
                1. 开头：用一句温暖自然的早安问候开场（结合今天日期和任务情况，不要生硬）；
                2. 中间：按【项目名】分组列出任务，每组内按时间从近到远排序；每行用 • 开头并附完整截止日期时间（如 2026-12-02 09:00），不要重复写项目名，也不要写“提醒时间”；
                3. 结尾：给出一句具体、贴心的「💡 今日小建议」（比如哪件事最临近、今天可以提前准备什么）。
                要求：纯文本排版（不要用 markdown 的 ** 或 #），总字数控制在 220 字以内。
                """.formatted(now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));

        return callChatCompletion(systemPrompt, groupedText.toString()).trim();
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

        Map<String, Object> response = restClient.post()
                .uri(baseUrl.trim())
                .header("Authorization", "Bearer " + apiKey.trim())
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
