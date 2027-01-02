package com.example.backend.repository;

import com.example.backend.entity.Task;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 任务数据访问层：继承 JpaRepository 后自动拥有增删改查能力，所有活跃查询均过滤软删除任务与已软删项目下的任务。
 */
public interface TaskRepository extends JpaRepository<Task, Long> {

    // 按项目查询所有任务（含软删，供项目软删/永久删除时取消云端提醒）
    List<Task> findByProject_Id(Long projectId);

    // 活跃任务列表（排除已软删任务及归属已软删项目的任务）
    List<Task> findByDeletedAtIsNullAndProject_DeletedAtIsNull();

    // 按项目查询活跃任务
    List<Task> findByProject_IdAndDeletedAtIsNullAndProject_DeletedAtIsNull(Long projectId);

    // 查询单个活跃任务
    Optional<Task> findByIdAndDeletedAtIsNullAndProject_DeletedAtIsNull(Long id);

    // 查询单个活跃任务并预加载所属项目（供事务外同步云端提醒使用）
    @Query("SELECT t FROM Task t JOIN FETCH t.project p WHERE t.id = :id AND t.deletedAt IS NULL AND p.deletedAt IS NULL")
    Optional<Task> findActiveByIdWithProject(@Param("id") Long id);

    // 查询所有活跃任务并预加载所属项目（供事务外生成早报与同步 Redis 快照使用）
    @Query("SELECT t FROM Task t JOIN FETCH t.project p WHERE t.deletedAt IS NULL AND p.deletedAt IS NULL")
    List<Task> findActiveTasksWithProject();

    // 回收站中已软删的任务（按删除时间倒序）
    List<Task> findByDeletedAtIsNotNullOrderByDeletedAtDesc();

    // 统计同一分钟内已预约的活跃云端微信提醒数量，用于自动错峰防限流
    long countByWechatRemindAtAndWechatRemindStatusAndDeletedAtIsNullAndProject_DeletedAtIsNull(
            String wechatRemindAt,
            String wechatRemindStatus
    );

    // 查询指定提醒状态的活跃任务并预加载所属项目（用于远期排期自动入云）
    @Query("SELECT t FROM Task t JOIN FETCH t.project p WHERE t.wechatRemindStatus = :status AND t.deletedAt IS NULL AND p.deletedAt IS NULL")
    List<Task> findActiveByWechatRemindStatusWithProject(@Param("status") String status);
}
