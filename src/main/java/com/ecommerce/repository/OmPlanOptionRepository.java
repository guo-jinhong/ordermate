package com.ecommerce.repository;

import com.ecommerce.entity.OmPlanOption;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface OmPlanOptionRepository extends JpaRepository<OmPlanOption, String> {

    @Query("SELECT o.taskId FROM OmPlanOption o WHERE o.id = :id")
    Optional<String> findTaskId(@Param("id") String id);

    @Query("SELECT o.groupId FROM OmPlanOption o WHERE o.id = :id AND o.taskId = :taskId")
    Optional<String> findGroupId(@Param("id") String id, @Param("taskId") String taskId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OmPlanOption o WHERE o.id = :id AND o.taskId = :taskId")
    Optional<OmPlanOption> findForUpdate(@Param("id") String id, @Param("taskId") String taskId);

    Optional<OmPlanOption> findByIdAndTaskId(String id, String taskId);

    /** 按 uuid 升序加锁，避免同组多槽位并发时出现相反顺序。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OmPlanOption o WHERE o.id IN :ids ORDER BY o.id ASC")
    List<OmPlanOption> findByIdsForUpdate(@Param("ids") Collection<String> ids);

    List<OmPlanOption> findAllByGroupIdOrderBySlotNoAsc(String groupId);

    List<OmPlanOption> findAllByGroupIdInOrderByGroupIdAscSlotNoAsc(Collection<String> groupIds);

    @Query("SELECT o.id FROM OmPlanOption o WHERE o.groupId = :groupId")
    List<String> findIdsByGroupId(@Param("groupId") String groupId);

    Optional<OmPlanOption> findByGroupIdAndCurrentPlanId(String groupId, String currentPlanId);
}
