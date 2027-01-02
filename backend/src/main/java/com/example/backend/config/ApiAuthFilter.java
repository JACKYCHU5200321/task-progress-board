package com.example.backend.config;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * 全局访问口令鉴权过滤器：
 * - 当 app.security.access-token (APP_ACCESS_TOKEN) 为空时免密放行，并在启动时记录一次 WARN 日志；
 * - 当非空时，对除白名单外的所有 /api/** 请求强制使用常量时间比对校验 Authorization: Bearer &lt;token&gt;。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class ApiAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiAuthFilter.class);
    private static final String BEARER_PREFIX = "Bearer ";

    private final ObjectMapper objectMapper;

    @Value("${app.security.access-token:}")
    private String accessToken;

    public ApiAuthFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void logSecurityMode() {
        if (!isAuthRequired()) {
            log.warn("APP_ACCESS_TOKEN 未配置，当前处于本地免密开发模式（所有 /api/** 请求将直接放行）。生产环境请务必设置 APP_ACCESS_TOKEN。");
        }
    }

    public boolean isAuthRequired() {
        return accessToken != null && !accessToken.isBlank();
    }

    public boolean verifyToken(String candidate) {
        if (!isAuthRequired()) {
            return true;
        }
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        byte[] expectedBytes = accessToken.trim().getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = candidate.trim().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, providedBytes);
    }

    public boolean verifyAuthorizationHeader(String authHeader) {
        if (!isAuthRequired()) {
            return true;
        }
        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            return false;
        }
        String token = authHeader.substring(BEARER_PREFIX.length());
        return verifyToken(token);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!isAuthRequired()) {
            filterChain.doFilter(request, response);
            return;
        }

        String method = request.getMethod();
        String path = request.getRequestURI();

        if ("OPTIONS".equalsIgnoreCase(method) || isWhitelisted(method, path)) {
            filterChain.doFilter(request, response);
            return;
        }

        if (!path.startsWith("/api/")) {
            filterChain.doFilter(request, response);
            return;
        }

        String authHeader = request.getHeader("Authorization");
        if (verifyAuthorizationHeader(authHeader)) {
            filterChain.doFilter(request, response);
            return;
        }

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), Map.of(
                "error", "UNAUTHORIZED",
                "message", "访问口令无效或缺失"
        ));
    }

    private boolean isWhitelisted(String method, String path) {
        if ("GET".equalsIgnoreCase(method) && ("/".equals(path) || "/api/health".equals(path) || "/api/auth/status".equals(path))) {
            return true;
        }
        if ("POST".equalsIgnoreCase(method) && "/api/auth/verify".equals(path)) {
            return true;
        }
        return "/api/wechat/webhook".equals(path) || path.startsWith("/api/wechat/webhook/");
    }
}
