package com.example.backend.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 根路径健康检查接口：
 * 供 Hugging Face Spaces / 云平台探活使用，确保 GET / 返回 200 OK。
 */
@RestController
public class HealthController {

    @GetMapping("/")
    public Map<String, String> health() {
        return Map.of(
                "status", "ok",
                "service", "ActiDuo Backend"
        );
    }
}
