package com.example.backend.service;

import java.util.List;
import java.util.Map;

/**
 * 可测试的管家大模型调用接口（支持 OpenAI 兼容 Tool Calling 协议，便于在 JUnit 集成测试中零网络 Mock）。
 */
public interface ButlerLlmClient {

    boolean isConfigured();

    LlmResponse chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools);

    record LlmToolCall(String id, String name, String argumentsJson) {
    }

    record LlmResponse(String content, List<LlmToolCall> toolCalls) {
        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }
}
