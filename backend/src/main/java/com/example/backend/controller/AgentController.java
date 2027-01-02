package com.example.backend.controller;

import com.example.backend.entity.PendingAction;
import com.example.backend.entity.UserMemory;
import com.example.backend.service.AgentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 私人管家核心接口（全部归属 /api/agent/**，自动受 ApiAuthFilter 保护）：
 * - 对话流：POST /api/agent/chat, GET /api/agent/messages, DELETE /api/agent/messages
 * - 两阶段提案：GET /api/agent/actions/pending, POST /api/agent/actions/{id}/confirm, POST /api/agent/actions/{id}/reject
 * - 长期记忆：GET /api/agent/memories, POST /api/agent/memories, DELETE /api/agent/memories/{id}
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final AgentService agentService;

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    @PostMapping("/chat")
    public ResponseEntity<?> chat(@RequestBody(required = false) Map<String, String> req) {
        String message = req != null ? req.get("message") : null;
        String channel = req != null ? req.get("channel") : "WEB";
        if (message == null || message.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "消息内容不能为空"));
        }
        try {
            return ResponseEntity.ok(agentService.chat(message, channel));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (AgentService.ActionConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "管家处理失败：" + e.getMessage()));
        }
    }

    @GetMapping("/messages")
    public Map<String, Object> getMessages(@RequestParam(defaultValue = "50") int limit) {
        return agentService.getMessages(limit);
    }

    @DeleteMapping("/messages")
    public ResponseEntity<Void> clearMessages() {
        agentService.clearMessages();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/actions/pending")
    public List<PendingAction> getPendingActions() {
        return agentService.getPendingActions();
    }

    @PostMapping("/actions/{id}/confirm")
    public ResponseEntity<?> confirmAction(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, String> req
    ) {
        String channel = req != null ? req.get("channel") : "WEB";
        try {
            return ResponseEntity.ok(agentService.confirmAction(id, channel));
        } catch (AgentService.ActionNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        } catch (AgentService.ActionConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/actions/{id}/reject")
    public ResponseEntity<?> rejectAction(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, String> req
    ) {
        String channel = req != null ? req.get("channel") : "WEB";
        try {
            return ResponseEntity.ok(agentService.rejectAction(id, channel));
        } catch (AgentService.ActionNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        } catch (AgentService.ActionConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/memories")
    public List<UserMemory> getMemories() {
        return agentService.listMemories();
    }

    @PostMapping("/memories")
    public ResponseEntity<?> createMemory(@RequestBody(required = false) Map<String, String> req) {
        String category = req != null ? req.get("category") : "GENERAL";
        String content = req != null ? req.get("content") : null;
        if (content == null || content.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "记忆内容不能为空"));
        }
        UserMemory saved = agentService.saveMemory(category, content, "MANUAL");
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    @DeleteMapping("/memories/{id}")
    public ResponseEntity<Void> deleteMemory(@PathVariable Long id) {
        if (!agentService.deleteMemory(id)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.noContent().build();
    }
}
