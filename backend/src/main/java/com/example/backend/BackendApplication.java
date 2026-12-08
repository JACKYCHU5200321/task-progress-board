package com.example.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * ActiDuo 后端应用入口。
 * <p>
 * 启用 {@link EnableScheduling} 以支持后台定时扫描远期提醒（{@code QUEUED_LOCAL}），
 * 当任务距离提醒时间进入 7 天云端窗口时自动推进至云端调度队列。
 */
@SpringBootApplication
@EnableScheduling
public class BackendApplication {

	public static void main(String[] args) {
		SpringApplication.run(BackendApplication.class, args);
	}

}
