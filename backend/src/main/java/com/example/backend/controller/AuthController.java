package com.example.backend.controller;

import com.example.backend.config.ApiAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 访问口令鉴权接口：
 * - GET /api/auth/status: 查询是否开启口令保护及当前请求是否已认证（绝不泄露真实口令）
 * - POST /api/auth/verify: 校验用户输入的访问口令
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final ApiAuthFilter apiAuthFilter;

    public AuthController(ApiAuthFilter apiAuthFilter) {
        this.apiAuthFilter = apiAuthFilter;
    }

    @GetMapping("/status")
    public Map<String, Object> status(HttpServletRequest request) {
        boolean authRequired = apiAuthFilter.isAuthRequired();
        boolean authenticated = !authRequired || apiAuthFilter.verifyAuthorizationHeader(request.getHeader("Authorization"));
        return Map.of(
                "authRequired", authRequired,
                "authenticated", authenticated
        );
    }

    @PostMapping("/verify")
    public ResponseEntity<Map<String, Object>> verify(@RequestBody(required = false) Map<String, String> req) {
        String token = req != null ? req.get("token") : null;
        if (apiAuthFilter.verifyToken(token)) {
            return ResponseEntity.ok(Map.of("valid", true));
        }
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("valid", false));
    }
}
