package com.example.backend.repository;

import com.example.backend.entity.Project;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * 项目数据访问层：继承 JpaRepository 后自动拥有增删改查能力，支持软删除过滤与回收站查询。
 */
public interface ProjectRepository extends JpaRepository<Project, Long> {

    List<Project> findByDeletedAtIsNull();

    Optional<Project> findByIdAndDeletedAtIsNull(Long id);

    List<Project> findByDeletedAtIsNotNullOrderByDeletedAtDesc();
}
