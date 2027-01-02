package com.example.backend.controller;

import com.example.backend.service.BackupService;
import com.example.backend.service.DailyBriefingService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * 数据备份导入接口：支持导入前端导出的 { projects, tasks } JSON 备份并在事务提交后同步早报快照。
 */
@RestController
@RequestMapping("/api/backup")
public class BackupController {

    private final BackupService backupService;
    private final DailyBriefingService dailyBriefingService;

    public BackupController(BackupService backupService, DailyBriefingService dailyBriefingService) {
        this.backupService = backupService;
        this.dailyBriefingService = dailyBriefingService;
    }

    @PostMapping("/import")
    public ResponseEntity<?> importBackup(@RequestBody JsonNode payload) {
        try {
            Map<String, Object> result = backupService.importBackup(payload);
            dailyBriefingService.syncBriefingSnapshot();
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }
}
