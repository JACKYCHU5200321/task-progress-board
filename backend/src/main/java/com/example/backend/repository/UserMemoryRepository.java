package com.example.backend.repository;

import com.example.backend.entity.UserMemory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * 用户长期记忆数据访问层。
 */
public interface UserMemoryRepository extends JpaRepository<UserMemory, Long> {

    List<UserMemory> findAllByOrderByUpdatedAtDescIdDesc();

    Optional<UserMemory> findFirstByContentIgnoreCase(String content);
}
