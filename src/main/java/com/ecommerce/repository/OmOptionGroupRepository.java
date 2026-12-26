package com.ecommerce.repository;

import com.ecommerce.entity.OmOptionGroup;
import com.ecommerce.entity.OptionGroupStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface OmOptionGroupRepository extends JpaRepository<OmOptionGroup, String> {

    /** 加锁前只取归属与需求版本，避免把组实体提前读进持久化上下文。 */
    @Query("SELECT g.taskId FROM OmOptionGroup g WHERE g.id = :id AND g.taskId = :taskId AND g.userId = :userId")
    Optional<String> findTaskIdForOwnership(@Param("id") String id, @Param("taskId") String taskId,
                                            @Param("userId") Long userId);

    @Query("SELECT g.taskId FROM OmOptionGroup g WHERE g.id = :id AND g.userId = :userId")
    Optional<String> findTaskIdForOwnership(@Param("id") String id, @Param("userId") Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM OmOptionGroup g WHERE g.id = :id AND g.taskId = :taskId AND g.userId = :userId")
    Optional<OmOptionGroup> findForUpdate(@Param("id") String id, @Param("taskId") String taskId,
                                          @Param("userId") Long userId);

    /** 已知任务与归属锁序时的加锁读取：任务行已锁，归属由任务行保证。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM OmOptionGroup g WHERE g.id = :id AND g.taskId = :taskId")
    Optional<OmOptionGroup> findForUpdate(@Param("id") String id, @Param("taskId") String taskId);

    Optional<OmOptionGroup> findByIdAndUserId(String id, Long userId);

    Optional<OmOptionGroup> findByTaskIdAndRequirementsVersion(String taskId, Long requirementsVersion);

    @Query("SELECT g.id FROM OmOptionGroup g WHERE g.taskId = :taskId AND g.requirementsVersion = :requirementsVersion")
    Optional<String> findIdByTaskIdAndRequirementsVersion(@Param("taskId") String taskId,
                                                          @Param("requirementsVersion") Long requirementsVersion);

    List<OmOptionGroup> findAllByTaskIdOrderByCreatedAtAscIdAsc(String taskId);

    List<OmOptionGroup> findAllByTaskIdAndStatusOrderByCreatedAtAscIdAsc(String taskId, OptionGroupStatus status);
}
