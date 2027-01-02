package com.example.backend.controller;

import com.example.backend.repository.ProjectRepository;
import com.example.backend.service.AiAssistantService;
import com.example.backend.service.DailyBriefingService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * AI 助手接口：提供自然语言建任务、大任务步骤拆解及每日早报配置与试发。
 */
@RestController
@RequestMapping("/api/ai")
public class AiController {

    private final AiAssistantService aiAssistantService;
    private final DailyBriefingService dailyBriefingService;
    private final ProjectRepository projectRepository;

    public AiController(
            AiAssistantService aiAssistantService,
            DailyBriefingService dailyBriefingService,
            ProjectRepository projectRepository
    ) {
        this.aiAssistantService = aiAssistantService;
        this.dailyBriefingService = dailyBriefingService;
        this.projectRepository = projectRepository;
    }

    /**
     * 查询 AI 助手配置状态与当前使用的模型名称。
     *
     * @return 包含 configured 与 model 的状态对象
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of(
                "configured", aiAssistantService.isConfigured(),
                "model", aiAssistantService.getModel()
        );
    }

    /**
     * 自然语言 / 拍照图片批量解析任务：支持纯文本、纯图片（电影票/车票/预约单等）或图文结合解析。
     *
     * @param req 请求体，包含可选的 {@code prompt} 与可选的 {@code image}（Base64 Data URL）
     * @return 解析后的任务列表 {@code { "tasks": [...] }}
     */
    @PostMapping("/parse-task")
    public ResponseEntity<?> parseTask(@RequestBody Map<String, String> req) {
        String prompt = req.get("prompt");
        String image = req.get("image");
        boolean hasPrompt = prompt != null && !prompt.isBlank();
        boolean hasImage = image != null && !image.isBlank();
        if (!hasPrompt && !hasImage) {
            return ResponseEntity.badRequest().body(Map.of("error", "请输入任务描述或上传图片"));
        }
        try {
            return ResponseEntity.ok(Map.of("tasks", aiAssistantService.parseTasks(
                    hasPrompt ? prompt.trim() : "",
                    hasImage ? image.trim() : null,
                    projectRepository.findByDeletedAtIsNull()
            )));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "AI 解析失败：" + e.getMessage()));
        }
    }

    /**
     * 智能拆解大任务：根据标题和备注生成 3~5 条可执行步骤清单。
     *
     * @param req 请求体，包含 {@code title} 与可选的 {@code description}
     * @return 生成的步骤文本 {@code { "steps": "..." }}
     */
    @PostMapping("/breakdown")
    public ResponseEntity<?> breakdown(@RequestBody Map<String, String> req) {
        String title = req.get("title");
        String description = req.get("description");
        if (title == null || title.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "请先填写任务标题"));
        }
        try {
            String steps = aiAssistantService.breakdownTask(title.trim(), description);
            return ResponseEntity.ok(Map.of("steps", steps));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "AI 拆解失败：" + e.getMessage()));
        }
    }

    /**
     * 获取每日 AI 早报配置状态（是否启用、每日发送时间、云端就绪状态）。
     */
    @GetMapping("/briefing/config")
    public Map<String, Object> getBriefingConfig() {
        return dailyBriefingService.getConfig();
    }

    /**
     * 保存每日 AI 早报开关与时间，并自动在 QStash 同步创建或取消定时 Cron 任务。
     */
    @PutMapping("/briefing/config")
    public ResponseEntity<?> updateBriefingConfig(@RequestBody Map<String, Object> req) {
        boolean enabled = Boolean.TRUE.equals(req.get("enabled"));
        String time = req.get("time") != null ? req.get("time").toString() : "08:30";
        String city = req.get("city") != null ? req.get("city").toString() : "";
        try {
            return ResponseEntity.ok(dailyBriefingService.updateConfig(enabled, time, city));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 立即生成今日 AI 管家早报预览，支持按需立即试发到微信。
     */
    @PostMapping("/briefing/run")
    public ResponseEntity<?> runBriefingNow(@RequestBody(required = false) Map<String, Object> req) {
        boolean sendToWechat = req != null && Boolean.TRUE.equals(req.get("sendToWechat"));
        String city = (req != null && req.get("city") != null) ? req.get("city").toString() : "";
        try {
            return ResponseEntity.ok(dailyBriefingService.runBriefingNow(sendToWechat, city));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "生成早报失败：" + e.getMessage()));
        }
    }
}
