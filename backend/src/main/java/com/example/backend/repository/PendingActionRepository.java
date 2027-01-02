package com.example.backend.repository;

import com.example.backend.entity.PendingAction;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 两阶段提案状态机数据访问层。
 */
public interface PendingActionRepository extends JpaRepository<PendingAction, Long> {

    List<PendingAction> findByStatusOrderByCreatedAtDescIdDesc(String status);

    List<PendingAction> findByStatusAndExpiresAtBefore(String status, LocalDateTime cutoff);

    Optional<PendingAction> findFirstByStatusOrderByCreatedAtDescIdDesc(String status);
}
