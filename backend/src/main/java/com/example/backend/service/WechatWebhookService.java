package com.example.backend.service;

import com.example.backend.entity.ChatMessage;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 微信公众平台（测试号）双向 Webhook 核心服务：
 * 1. SHA-1 + 常量时间比对零信任验签；
 * 2. 严格禁用 XXE 外部实体的 XML 解析；
 * 3. OpenID 白名单访问控制；
 * 4. MsgId 10 分钟 TTL 原子幂等去重；
 * 5. 有界线程池异步调用 AgentService("WECHAT") 并通过客服消息主动回复，确保 HTTP 主线程 < 200ms 极速 Ack。
 */
@Service
public class WechatWebhookService {

    private static final Logger log = LoggerFactory.getLogger(WechatWebhookService.class);
    private static final Duration DEDUP_TTL = Duration.ofMinutes(10);
    private static final int MAX_DEDUP_ENTRIES = 2000;
    private static final String WELCOME_MESSAGE =
            "你好！我是 ActiDuo 私人日程管家。\n"
                    + "直接发文字即可查询任务、检查日程冲突或安排待办；\n"
                    + "当有待确认提案时，回复「1」或「确认」立即执行，回复「2」或「取消」放弃。";

    private final AgentService agentService;
    private final WechatMpClient wechatMpClient;
    private final ConcurrentHashMap<String, Instant> processedMsgIds = new ConcurrentHashMap<>();
    private final ExecutorService asyncExecutor;

    @Value("${wechat.mp.token:}")
    private String mpToken;

    @Value("${wechat.mp.allowed-openids:}")
    private String allowedOpenIdsRaw;

    public WechatWebhookService(AgentService agentService, WechatMpClient wechatMpClient) {
        this.agentService = agentService;
        this.wechatMpClient = wechatMpClient;
        this.asyncExecutor = new ThreadPoolExecutor(
                2,
                4,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(100),
                r -> {
                    Thread t = new Thread(r, "wechat-webhook-worker");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    @PreDestroy
    void shutdownExecutor() {
        asyncExecutor.shutdown();
        try {
            if (!asyncExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                asyncExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            asyncExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public boolean isWebhookEnabled() {
        return mpToken != null && !mpToken.isBlank();
    }

    public boolean isWhitelistConfigured() {
        return !parseAllowedOpenIds().isEmpty();
    }

    public Map<String, Object> getStatus() {
        boolean tokenConfigured = isWebhookEnabled();
        boolean mpConfigured = wechatMpClient.isConfigured();
        return Map.of(
                "configured", tokenConfigured && mpConfigured,
                "webhookTokenConfigured", tokenConfigured,
                "appIdConfigured", wechatMpClient.isAppIdConfigured(),
                "whitelistConfigured", isWhitelistConfigured()
        );
    }

    /**
     * 按微信公众平台规范计算 SHA-1(sort(token, timestamp, nonce))，并使用常量时间字节比对防止计时攻击。
     */
    public boolean verifySignature(String signature, String timestamp, String nonce) {
        if (!isWebhookEnabled()
                || signature == null || signature.isBlank()
                || timestamp == null || timestamp.isBlank()
                || nonce == null || nonce.isBlank()) {
            return false;
        }
        try {
            String[] parts = {mpToken.trim(), timestamp.trim(), nonce.trim()};
            Arrays.sort(parts);
            String joined = parts[0] + parts[1] + parts[2];

            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest(joined.getBytes(StandardCharsets.UTF_8));
            String expectedHex = HexFormat.of().formatHex(digest).toLowerCase(Locale.ROOT);
            String providedHex = signature.trim().toLowerCase(Locale.ROOT);

            return MessageDigest.isEqual(
                    expectedHex.getBytes(StandardCharsets.UTF_8),
                    providedHex.getBytes(StandardCharsets.UTF_8)
            );
        } catch (Exception e) {
            log.warn("计算微信 SHA-1 签名异常: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 处理微信 POST 推送的明文 XML 消息：XXE 防护解析 -> OpenID 白名单 -> MsgId 幂等 -> 异步投递。
     *
     * @return true 表示合法请求已受理（返回 "success"）；false 表示 XML 畸形或触发 XXE 防护（返回 400）。
     */
    public boolean handleIncomingXml(String xmlBody) {
        if (xmlBody == null || xmlBody.isBlank()) {
            return false;
        }

        IncomingWechatMessage msg;
        try {
            msg = parseXmlSafely(xmlBody);
        } catch (Exception e) {
            log.warn("解析微信 XML 失败（可能为畸形 XML 或 XXE 注入载荷）: {}", e.getMessage());
            return false;
        }

        if (msg.fromUser == null || msg.fromUser.isBlank() || msg.msgType == null || msg.msgType.isBlank()) {
            return false;
        }

        // 1. OpenID 白名单校验：非白名单用户礼貌静默忽略，绝不调用 AgentService 或泄露任何日程
        if (!isOpenIdAllowed(msg.fromUser)) {
            log.warn("拦截到未在 WECHAT_ALLOWED_OPENIDS 白名单内的微信消息（OpenID={}）。如需接入，请将该 OpenID 加入环境变量 WECHAT_ALLOWED_OPENIDS。",
                    maskOpenId(msg.fromUser));
            return true;
        }

        // 2. 幂等去重键（文本消息用 MsgId，事件消息用 FromUserName + CreateTime + Event）
        String dedupKey = (msg.msgId != null && !msg.msgId.isBlank())
                ? "msg:" + msg.msgId
                : "evt:" + msg.fromUser + ":" + msg.createTime + ":" + msg.event;
        if (isDuplicateAndRecord(dedupKey)) {
            log.debug("命中微信消息幂等去重，直接返回 success: key={}", dedupKey);
            return true;
        }

        // 3. 异步投递，HTTP 主线程在 < 200ms 内立即返回 "success"
        if ("text".equalsIgnoreCase(msg.msgType)) {
            if (msg.content == null || msg.content.isBlank()) {
                return true;
            }
            submitAsync(() -> processTextMessage(msg.fromUser, msg.content.trim()));
        } else if ("event".equalsIgnoreCase(msg.msgType) && "subscribe".equalsIgnoreCase(msg.event)) {
            submitAsync(() -> wechatMpClient.sendCustomTextMessage(msg.fromUser, WELCOME_MESSAGE));
        }

        return true;
    }

    private void processTextMessage(String openId, String content) {
        try {
            Map<String, Object> result = agentService.chat(content, "WECHAT");
            Object assistantObj = result.get("assistantMessage");
            String replyText = (assistantObj instanceof ChatMessage cm && cm.getContent() != null && !cm.getContent().isBlank())
                    ? cm.getContent()
                    : "已收到你的消息。";
            wechatMpClient.sendCustomTextMessage(openId, replyText);
        } catch (Exception e) {
            log.error("异步处理微信管家消息异常: {}", e.getMessage());
            try {
                wechatMpClient.sendCustomTextMessage(openId, "抱歉，管家处理消息时遇到异常，请稍后再试。");
            } catch (Exception ignored) {
            }
        }
    }

    private void submitAsync(Runnable task) {
        try {
            asyncExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            log.warn("微信异步处理队列已满，丢弃本次后台任务以保护 Webhook 快速响应");
        }
    }

    private boolean isOpenIdAllowed(String openId) {
        Set<String> allowed = parseAllowedOpenIds();
        if (allowed.isEmpty()) {
            return true;
        }
        return allowed.contains(openId.trim());
    }

    private Set<String> parseAllowedOpenIds() {
        if (allowedOpenIdsRaw == null || allowedOpenIdsRaw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(allowedOpenIdsRaw.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toSet());
    }

    private boolean isDuplicateAndRecord(String dedupKey) {
        Instant now = Instant.now();
        if (processedMsgIds.size() >= MAX_DEDUP_ENTRIES) {
            processedMsgIds.entrySet().removeIf(e -> Duration.between(e.getValue(), now).compareTo(DEDUP_TTL) > 0);
        }
        AtomicBoolean duplicate = new AtomicBoolean(false);
        processedMsgIds.compute(dedupKey, (k, existingTs) -> {
            if (existingTs != null && Duration.between(existingTs, now).compareTo(DEDUP_TTL) <= 0) {
                duplicate.set(true);
                return existingTs;
            }
            return now;
        });
        return duplicate.get();
    }

    /**
     * 严格禁用 XXE（DOCTYPE 与外部实体）解析微信标准明文 XML。
     */
    private IncomingWechatMessage parseXmlSafely(String xmlBody) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

        DocumentBuilder builder = dbf.newDocumentBuilder();
        Document doc = builder.parse(new InputSource(new StringReader(xmlBody)));

        return new IncomingWechatMessage(
                extractTag(doc, "FromUserName"),
                extractTag(doc, "ToUserName"),
                extractTag(doc, "MsgType"),
                extractTag(doc, "Content"),
                extractTag(doc, "MsgId"),
                extractTag(doc, "Event"),
                extractTag(doc, "CreateTime")
        );
    }

    private String extractTag(Document doc, String tagName) {
        NodeList nodes = doc.getElementsByTagName(tagName);
        if (nodes == null || nodes.getLength() == 0 || nodes.item(0) == null) {
            return null;
        }
        String text = nodes.item(0).getTextContent();
        return text != null ? text.trim() : null;
    }

    private String maskOpenId(String openId) {
        if (openId == null || openId.length() <= 8) {
            return "***";
        }
        return openId.substring(0, 4) + "***" + openId.substring(openId.length() - 4);
    }

    private record IncomingWechatMessage(
            String fromUser,
            String toUser,
            String msgType,
            String content,
            String msgId,
            String event,
            String createTime
    ) {
    }
}
