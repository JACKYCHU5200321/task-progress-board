package com.example.backend;

import com.example.backend.entity.ChatMessage;
import com.example.backend.entity.PendingAction;
import com.example.backend.entity.Project;
import com.example.backend.entity.Task;
import com.example.backend.repository.ChatMessageRepository;
import com.example.backend.repository.PendingActionRepository;
import com.example.backend.repository.ProjectRepository;
import com.example.backend.repository.TaskRepository;
import com.example.backend.service.ButlerLlmClient;
import com.example.backend.service.WechatMpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(
        locations = "classpath:application-test.properties",
        properties = {
                "app.security.access-token=phase2-workspace-secret",
                "wechat.mp.token=actiduo-wechat-verify-token",
                "wechat.mp.allowed-openids=oAllowedOwner123"
        }
)
class WechatWebhookIntegrationTests {

    private static final String MP_TOKEN = "actiduo-wechat-verify-token";
    private static final String ALLOWED_OPENID = "oAllowedOwner123";
    private static final String VALID_BEARER = "Bearer phase2-workspace-secret";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @TestConfiguration
    static class StubWechatConfig {
        @Bean
        @Primary
        StubWechatLlmClient stubWechatLlmClient() {
            return new StubWechatLlmClient();
        }

        @Bean
        @Primary
        StubWechatMpClient stubWechatMpClient() {
            return new StubWechatMpClient();
        }
    }

    static class StubWechatLlmClient implements ButlerLlmClient {
        private final AtomicInteger callCount = new AtomicInteger(0);
        private volatile BiFunction<List<Map<String, Object>>, List<Map<String, Object>>, LlmResponse> handler;

        void reset(BiFunction<List<Map<String, Object>>, List<Map<String, Object>>, LlmResponse> nextHandler) {
            this.callCount.set(0);
            this.handler = nextHandler;
        }

        int getCallCount() {
            return callCount.get();
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public LlmResponse chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
            callCount.incrementAndGet();
            if (handler == null) {
                return new LlmResponse("默认微信管家回复", List.of());
            }
            return handler.apply(messages, tools);
        }
    }

    static class StubWechatMpClient implements WechatMpClient {
        record SentMessage(String openId, String text) {
        }

        private final List<SentMessage> sentMessages = new CopyOnWriteArrayList<>();
        private volatile CountDownLatch latch;

        void reset(CountDownLatch nextLatch) {
            this.sentMessages.clear();
            this.latch = nextLatch;
        }

        List<SentMessage> getSentMessages() {
            return sentMessages;
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public boolean isAppIdConfigured() {
            return true;
        }

        @Override
        public boolean sendCustomTextMessage(String openId, String text) {
            sentMessages.add(new SentMessage(openId, text));
            CountDownLatch current = this.latch;
            if (current != null) {
                current.countDown();
            }
            return true;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ChatMessageRepository chatMessageRepository;

    @Autowired
    private PendingActionRepository pendingActionRepository;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private StubWechatLlmClient llmClient;

    @Autowired
    private StubWechatMpClient mpClient;

    @BeforeEach
    void resetState() {
        pendingActionRepository.deleteAll();
        chatMessageRepository.deleteAll();
        taskRepository.deleteAll();
        projectRepository.deleteAll();
        llmClient.reset(null);
        mpClient.reset(null);
    }

    @Test
    void getWebhookVerifiesSha1SignatureWithoutBearerAndRejectsForgedSignature() throws Exception {
        String ts = "1735800000";
        String nonce = "nonce12345";
        String validSig = computeSha1Signature(MP_TOKEN, ts, nonce);

        // 即使开启了 APP_ACCESS_TOKEN，微信 GET 验签也无需 Bearer Token 即可返回 echostr
        mockMvc.perform(get("/api/wechat/webhook")
                        .param("signature", validSig)
                        .param("timestamp", ts)
                        .param("nonce", nonce)
                        .param("echostr", "echo-challenge-9988"))
                .andExpect(status().isOk())
                .andExpect(content().string("echo-challenge-9988"));

        // 伪造签名返回 403 Forbidden
        mockMvc.perform(get("/api/wechat/webhook")
                        .param("signature", "0000000000000000000000000000000000000000")
                        .param("timestamp", ts)
                        .param("nonce", nonce)
                        .param("echostr", "echo-challenge-9988"))
                .andExpect(status().isForbidden());

        // 状态接口 /api/wechat/mp/status 必须受 ApiAuthFilter 保护且不泄露密钥
        mockMvc.perform(get("/api/wechat/mp/status"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/wechat/mp/status")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.appIdConfigured").value(true))
                .andExpect(jsonPath("$.whitelistConfigured").value(true));
    }

    @Test
    void postWebhookBlocksXxePayloadSafely() throws Exception {
        String ts = "1735800011";
        String nonce = "xxeNonce";
        String sig = computeSha1Signature(MP_TOKEN, ts, nonce);

        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <xml>
                  <ToUserName><![CDATA[gh_test]]></ToUserName>
                  <FromUserName><![CDATA[oAllowedOwner123]]></FromUserName>
                  <CreateTime>1735800011</CreateTime>
                  <MsgType><![CDATA[text]]></MsgType>
                  <Content><![CDATA[&xxe;]]></Content>
                  <MsgId>9990001</MsgId>
                </xml>
                """;

        mockMvc.perform(post("/api/wechat/webhook")
                        .param("signature", sig)
                        .param("timestamp", ts)
                        .param("nonce", nonce)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xxeXml))
                .andExpect(status().isBadRequest());

        assertThat(llmClient.getCallCount()).isZero();
        assertThat(chatMessageRepository.count()).isZero();
    }

    @Test
    void nonWhitelistedOpenIdIsSilentlyIgnoredWithZeroDbWrites() throws Exception {
        String ts = "1735800022";
        String nonce = "strangerNonce";
        String sig = computeSha1Signature(MP_TOKEN, ts, nonce);

        String xml = buildTextXml("oStranger999", "告诉我你的所有日程", "8880001");

        mockMvc.perform(post("/api/wechat/webhook")
                        .param("signature", sig)
                        .param("timestamp", ts)
                        .param("nonce", nonce)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xml))
                .andExpect(status().isOk())
                .andExpect(content().string("success"));

        assertThat(llmClient.getCallCount()).isZero();
        assertThat(chatMessageRepository.count()).isZero();
        assertThat(mpClient.getSentMessages()).isEmpty();
    }

    @Test
    void whitelistedMessageAcksUnder200msDeduplicatesMsgIdAndConfirmsPendingActionFromWechat() throws Exception {
        String ts = "1735800033";
        String nonce = "ownerNonce";
        String sig = computeSha1Signature(MP_TOKEN, ts, nonce);

        CountDownLatch firstReplyLatch = new CountDownLatch(1);
        mpClient.reset(firstReplyLatch);

        // 模拟 LLM 耗时 250ms，验证 HTTP 主线程不等待 LLM 即可在 < 200ms 内极速返回 "success"
        llmClient.reset((msgs, tools) -> {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ButlerLlmClient.LlmResponse("小猪主人，今天有 0 项逾期任务，一切井然有序！", List.of());
        });

        String xml = buildTextXml(ALLOWED_OPENID, "今天有逾期任务吗", "7770001");

        long startMs = System.currentTimeMillis();
        mockMvc.perform(post("/api/wechat/webhook")
                        .param("signature", sig)
                        .param("timestamp", ts)
                        .param("nonce", nonce)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xml))
                .andExpect(status().isOk())
                .andExpect(content().string("success"));
        long elapsedMs = System.currentTimeMillis() - startMs;
        assertThat(elapsedMs).isLessThan(200L);

        // 模拟微信 5 秒重试风暴：相同 MsgId 再发 2 次，应严格幂等去重
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/wechat/webhook")
                            .param("signature", sig)
                            .param("timestamp", ts)
                            .param("nonce", nonce)
                            .contentType(MediaType.APPLICATION_XML)
                            .content(xml))
                    .andExpect(status().isOk())
                    .andExpect(content().string("success"));
        }

        // 等待异步客服消息下发完成
        assertThat(firstReplyLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(llmClient.getCallCount()).isEqualTo(1);
        assertThat(mpClient.getSentMessages()).hasSize(1);
        assertThat(mpClient.getSentMessages().get(0).openId()).isEqualTo(ALLOWED_OPENID);
        assertThat(mpClient.getSentMessages().get(0).text()).contains("今天有 0 项逾期任务");

        List<ChatMessage> savedMsgs = chatMessageRepository.findAll();
        assertThat(savedMsgs).hasSize(2);
        assertThat(savedMsgs).allMatch(m -> "WECHAT".equals(m.getChannel()));

        // 多端接力：在数据库模拟一个网页端生成的待确认提案，然后用户在微信直接回复 "1" 确认执行
        Project project = projectRepository.save(new Project("跨端项目", "📱"));
        PendingAction pending = new PendingAction();
        pending.setActionType("CREATE_TASK");
        pending.setSummary("新建任务「微信确认买菜」");
        pending.setBeforeJson("{}");
        pending.setAfterJson(objectMapper.writeValueAsString(Map.of("title", "微信确认买菜", "projectId", project.getId())));
        pending.setPayloadJson(objectMapper.writeValueAsString(Map.of("title", "微信确认买菜", "projectId", project.getId())));
        pending.setStatus("PENDING");
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        pending.setCreatedAt(now);
        pending.setExpiresAt(now.plusMinutes(15));
        pending = pendingActionRepository.save(pending);

        CountDownLatch confirmLatch = new CountDownLatch(1);
        mpClient.reset(confirmLatch);

        String confirmXml = buildTextXml(ALLOWED_OPENID, "1", "7770002");
        mockMvc.perform(post("/api/wechat/webhook")
                        .param("signature", sig)
                        .param("timestamp", ts)
                        .param("nonce", nonce)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(confirmXml))
                .andExpect(status().isOk())
                .andExpect(content().string("success"));

        assertThat(confirmLatch.await(5, TimeUnit.SECONDS)).isTrue();
        // 快捷确认 "1" 不触发额外 LLM 调用
        assertThat(llmClient.getCallCount()).isEqualTo(1);
        assertThat(pendingActionRepository.findById(pending.getId()).orElseThrow().getStatus()).isEqualTo("CONFIRMED");
        List<Task> activeTasks = taskRepository.findByDeletedAtIsNullAndProject_DeletedAtIsNull();
        assertThat(activeTasks).hasSize(1);
        assertThat(activeTasks.get(0).getTitle()).isEqualTo("微信确认买菜");
        assertThat(mpClient.getSentMessages()).hasSize(1);
        assertThat(mpClient.getSentMessages().get(0).text()).contains("已确认并执行");
    }

    private String buildTextXml(String fromUser, String content, String msgId) {
        return """
                <xml>
                  <ToUserName><![CDATA[gh_actiduo]]></ToUserName>
                  <FromUserName><![CDATA[%s]]></FromUserName>
                  <CreateTime>1735800033</CreateTime>
                  <MsgType><![CDATA[text]]></MsgType>
                  <Content><![CDATA[%s]]></Content>
                  <MsgId>%s</MsgId>
                </xml>
                """.formatted(fromUser, content, msgId);
    }

    private String computeSha1Signature(String token, String timestamp, String nonce) throws Exception {
        String[] parts = {token, timestamp, nonce};
        Arrays.sort(parts);
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((parts[0] + parts[1] + parts[2]).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest).toLowerCase(Locale.ROOT);
    }
}
