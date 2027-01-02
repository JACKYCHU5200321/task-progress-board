package com.example.backend.controller;

import com.example.backend.service.WechatWebhookService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 微信公众平台（测试号）双向 Webhook 与状态查询接口：
 * - GET  /api/wechat/webhook  : 微信服务器 URL 接入校验（SHA-1 常量时间验签，免 Bearer Token）
 * - POST /api/wechat/webhook  : 接收微信明文 XML 消息（SHA-1 验签 + XXE 防护 + 白名单 + MsgId 幂等 + <200ms 异步 Ack）
 * - GET  /api/wechat/mp/status: 查询微信双向管家就绪状态（受 ApiAuthFilter 保护，绝不泄露密钥）
 */
@RestController
@RequestMapping("/api/wechat")
public class WechatWebhookController {

    private final WechatWebhookService wechatWebhookService;

    public WechatWebhookController(WechatWebhookService wechatWebhookService) {
        this.wechatWebhookService = wechatWebhookService;
    }

    @GetMapping(value = "/webhook", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> verifyWebhook(
            @RequestParam(required = false) String signature,
            @RequestParam(required = false) String timestamp,
            @RequestParam(required = false) String nonce,
            @RequestParam(required = false) String echostr
    ) {
        if (!wechatWebhookService.isWebhookEnabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("WeChat webhook is not configured");
        }
        if (!wechatWebhookService.verifySignature(signature, timestamp, nonce)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("Invalid signature");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .body(echostr != null ? echostr : "");
    }

    @PostMapping(value = "/webhook", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> receiveWebhookMessage(
            @RequestParam(required = false) String signature,
            @RequestParam(required = false) String timestamp,
            @RequestParam(required = false) String nonce,
            @RequestBody(required = false) String xmlBody
    ) {
        if (!wechatWebhookService.isWebhookEnabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("WeChat webhook is not configured");
        }
        if (!wechatWebhookService.verifySignature(signature, timestamp, nonce)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("Invalid signature");
        }
        boolean accepted = wechatWebhookService.handleIncomingXml(xmlBody);
        if (!accepted) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("Invalid XML payload");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .body("success");
    }

    @GetMapping("/mp/status")
    public Map<String, Object> getMpStatus() {
        return wechatWebhookService.getStatus();
    }
}
