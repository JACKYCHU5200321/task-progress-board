package com.example.backend.service;

/**
 * 微信公众平台客服消息发送网关接口（便于在 JUnit 集成测试中零公网依赖 Stub 验证）。
 */
public interface WechatMpClient {

    boolean isConfigured();

    boolean isAppIdConfigured();

    boolean sendCustomTextMessage(String openId, String text);
}
