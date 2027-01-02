package com.example.backend.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 健康检查接口：同时映射 GET / 与 GET /api/health，供云平台探活与前端检测使用。
 */
@RestController
public class HealthController {

    @GetMapping({"/", "/api/health"})
    public Map<String, String> health() {
        return Map.of(
                "status", "ok",
                "service", "ActiDuo Backend"
        );
    }
}
