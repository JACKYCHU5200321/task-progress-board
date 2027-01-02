package com.example.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 默认 OpenAI 兼容协议 Tool Calling 网关（对接千问 / OpenAI 兼容接口，全程使用 Jackson 3 序列化与解析）。
 */
@Component
public class OpenAiButlerLlmClient implements ButlerLlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiButlerLlmClient.class);

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    @Value("${ai.api-key:}")
    private String apiKey;

    @Value("${ai.base-url:https://cn-beijing.maas.qianwenaiapi.com/compatible-mode/v1/chat/completions}")
    private String baseUrl;

    @Value("${ai.model:qwen3.8-flash}")
    private String model;

    public OpenAiButlerLlmClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }

    @Override
    public LlmResponse chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
        if (!isConfigured()) {
            throw new IllegalStateException("未配置 ai.api-key，无法调用管家大模型");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.3);
        body.put("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }

        try {
            String requestJson = objectMapper.writeValueAsString(body);
            String cleanKey = apiKey.trim().replaceFirst("(?i)^Bearer\\s+", "");

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl.trim()))
                    .timeout(Duration.ofSeconds(45))
                    .header("Authorization", "Bearer " + cleanKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.error("Butler LLM 调用失败: status={}, body={}", response.statusCode(), response.body());
                throw new RuntimeException("大模型接口返回状态码 " + response.statusCode());
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new RuntimeException("大模型未返回有效 choices");
            }

            JsonNode message = choices.get(0).path("message");
            String rawContent = message.path("content").isNull() ? "" : message.path("content").asString("");
            String cleanContent = rawContent.replaceAll("(?s)<think>.*?</think>\\s*", "").trim();

            List<LlmToolCall> toolCalls = new ArrayList<>();
            JsonNode toolCallsNode = message.path("tool_calls");
            if (toolCallsNode.isArray()) {
                for (JsonNode tc : toolCallsNode) {
                    String id = tc.path("id").asString("");
                    JsonNode fn = tc.path("function");
                    String name = fn.path("name").asString("");
                    JsonNode argsNode = fn.path("arguments");
                    String argsJson;
                    if (argsNode.isMissingNode() || argsNode.isNull()) {
                        argsJson = "{}";
                    } else if (argsNode.isString()) {
                        argsJson = argsNode.asString("{}");
                    } else {
                        argsJson = objectMapper.writeValueAsString(argsNode);
                    }
                    if (!name.isBlank()) {
                        toolCalls.add(new LlmToolCall(id.isBlank() ? "call_" + toolCalls.size() : id, name, argsJson));
                    }
                }
            }

            return new LlmResponse(cleanContent, toolCalls);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("调用管家大模型异常: " + e.getMessage(), e);
        }
    }
}
