package com.example.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 微信公众平台（含测试号）API 客户端：
 * 1. 内存缓存 access_token（提前 5 分钟刷新 + 并发加锁防刷爆配额）；
 * 2. 通过官方客服消息接口向用户主动下发纯文本回复（自动安全分段，遇 40001/42001 自动刷新重试一次）；
 * 3. 所有外发地址严格锁定官方 https://api.weixin.qq.com（零 SSRF），JSON 全程使用 Jackson 3。
 */
@Service
public class WechatMpService implements WechatMpClient {

    private static final Logger log = LoggerFactory.getLogger(WechatMpService.class);
    private static final String OFFICIAL_WECHAT_API_BASE = "https://api.weixin.qq.com";
    private static final int MAX_CHUNK_CHARS = 600;
    private static final long EARLY_REFRESH_SECONDS = 300L;

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final Object tokenLock = new Object();
    private volatile String cachedAccessToken;
    private volatile Instant tokenExpiresAt = Instant.EPOCH;

    @Value("${wechat.mp.app-id:}")
    private String appId;

    @Value("${wechat.mp.app-secret:}")
    private String appSecret;

    public WechatMpService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean isAppIdConfigured() {
        return appId != null && !appId.isBlank();
    }

    @Override
    public boolean isConfigured() {
        return isAppIdConfigured() && appSecret != null && !appSecret.isBlank();
    }

    /**
     * 获取有效的微信 access_token（内存缓存 + 提前 5 分钟刷新 + 双重检查锁）。
     */
    public String getAccessToken(boolean forceRefresh) {
        if (!isConfigured()) {
            throw new IllegalStateException("未配置 WECHAT_MP_APP_ID 或 WECHAT_MP_APP_SECRET");
        }
        Instant now = Instant.now();
        if (!forceRefresh && cachedAccessToken != null && now.isBefore(tokenExpiresAt)) {
            return cachedAccessToken;
        }
        synchronized (tokenLock) {
            now = Instant.now();
            if (!forceRefresh && cachedAccessToken != null && now.isBefore(tokenExpiresAt)) {
                return cachedAccessToken;
            }
            try {
                String url = OFFICIAL_WECHAT_API_BASE + "/cgi-bin/token?grant_type=client_credential&appid="
                        + URLEncoder.encode(appId.trim(), StandardCharsets.UTF_8)
                        + "&secret=" + URLEncoder.encode(appSecret.trim(), StandardCharsets.UTF_8);

                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build();
                HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (res.statusCode() < 200 || res.statusCode() >= 300) {
                    throw new RuntimeException("微信 token 接口返回 HTTP " + res.statusCode());
                }
                JsonNode root = objectMapper.readTree(res.body());
                String token = root.path("access_token").asString("");
                if (token.isBlank()) {
                    int errcode = root.path("errcode").asInt(-1);
                    String errmsg = root.path("errmsg").asString("unknown");
                    throw new RuntimeException("获取微信 access_token 失败: errcode=" + errcode + ", errmsg=" + errmsg);
                }
                long expiresIn = root.path("expires_in").asLong(7200L);
                long effectiveTtl = Math.max(60L, expiresIn - EARLY_REFRESH_SECONDS);
                cachedAccessToken = token;
                tokenExpiresAt = Instant.now().plusSeconds(effectiveTtl);
                return token;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("请求微信 access_token 异常: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public boolean sendCustomTextMessage(String openId, String text) {
        if (!isConfigured() || openId == null || openId.isBlank() || text == null || text.isBlank()) {
            return false;
        }
        List<String> chunks = splitText(text.trim(), MAX_CHUNK_CHARS);
        boolean allOk = true;
        for (String chunk : chunks) {
            if (!sendSingleChunkWithRetry(openId.trim(), chunk)) {
                allOk = false;
            }
        }
        return allOk;
    }

    private boolean sendSingleChunkWithRetry(String openId, String chunk) {
        try {
            String token = getAccessToken(false);
            int errcode = postCustomText(token, openId, chunk);
            if (errcode == 0) {
                return true;
            }
            // access_token 失效或过期（40001 / 42001）：强制刷新并重试一次
            if (errcode == 40001 || errcode == 42001) {
                log.warn("微信 access_token 失效 (errcode={})，正在刷新并重试发送客服消息", errcode);
                String refreshed = getAccessToken(true);
                return postCustomText(refreshed, openId, chunk) == 0;
            }
            log.warn("发送微信客服消息失败: errcode={}", errcode);
            return false;
        } catch (Exception e) {
            log.error("发送微信客服消息异常: {}", e.getMessage());
            return false;
        }
    }

    private int postCustomText(String accessToken, String openId, String content) throws Exception {
        String url = OFFICIAL_WECHAT_API_BASE + "/cgi-bin/message/custom/send?access_token="
                + URLEncoder.encode(accessToken, StandardCharsets.UTF_8);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("touser", openId);
        body.put("msgtype", "text");
        body.put("text", Map.of("content", content));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            return -1;
        }
        JsonNode root = objectMapper.readTree(res.body());
        return root.path("errcode").asInt(-1);
    }

    static List<String> splitText(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return List.of(text);
        }
        List<String> result = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + maxChars, text.length());
            if (end < text.length()) {
                int lastNewline = text.lastIndexOf('\n', end);
                if (lastNewline > start + maxChars / 2) {
                    end = lastNewline + 1;
                }
            }
            result.add(text.substring(start, end).trim());
            start = end;
        }
        return result;
    }
}
