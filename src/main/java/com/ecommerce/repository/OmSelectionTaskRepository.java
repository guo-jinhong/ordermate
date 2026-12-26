package com.ecommerce.repository;

import com.ecommerce.entity.OmSelectionTask;
import com.ecommerce.entity.RecommendationMode;
import com.ecommerce.entity.SelectionTaskStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface OmSelectionTaskRepository extends JpaRepository<OmSelectionTask, String> {

    Optional<OmSelectionTask> findByIdAndUserId(String id, Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM OmSelectionTask t WHERE t.id = :id AND t.userId = :userId")
    Optional<OmSelectionTask> findForUpdate(@Param("id") String id, @Param("userId") Long userId);

    Optional<OmSelectionTask> findByConversationIdAndCreateRequestId(String conversationId, String createRequestId);

    /** 只取会话 ID，避免在加锁前把任务实体读进持久化上下文造成陈旧版本。 */
    @Query("SELECT t.conversationId FROM OmSelectionTask t WHERE t.id = :id AND t.userId = :userId")
    Optional<String> findConversationId(@Param("id") String id, @Param("userId") Long userId);

    /** 只读视图：读取时已持有任务行锁，可直接读完整实体。 */
    @Query("SELECT t FROM OmSelectionTask t WHERE t.id = :id AND t.userId = :userId")
    Optional<OmSelectionTask> findOwned(@Param("id") String id, @Param("userId") Long userId);

    /** 方案版本号原子自增：调用方已持有该任务行锁，自增结果与加锁读一致。 */
    @Modifying(clearAutomatically = true)
    @Query(value = "UPDATE om_selection_tasks SET next_plan_version = next_plan_version + 1 WHERE id = :id "
            + "AND next_plan_version = :expected", nativeQuery = true)
    int incrementNextPlanVersion(@Param("id") String id, @Param("expected") int expected);

    /**
     * 分配下一个方案版本号：单条原子自增（行锁内求值）+ 同事务回读自己的新值，
     * 返回值即本次写入前的值。读取必须走加锁读（current read），
     * 否则 REPEATABLE READ 的旧快照会让两个并发槽位拿到同一个版本号。
     */
    @Transactional
    default int nextPlanVersion(String id) {
        if (bumpNextPlanVersion(id) != 1) {
            throw new IllegalStateException("任务不存在: " + id);
        }
        Integer after = findNextPlanVersion(id);
        if (after == null) {
            throw new IllegalStateException("任务不存在: " + id);
        }
        return after - 1;
    }

    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE om_selection_tasks SET next_plan_version = next_plan_version + 1 WHERE id = :id",
            nativeQuery = true)
    int bumpNextPlanVersion(@Param("id") String id);

    @Query(value = "SELECT next_plan_version FROM om_selection_tasks WHERE id = :id FOR UPDATE",
            nativeQuery = true)
    Integer findNextPlanVersion(@Param("id") String id);

    interface ModeProjection {
        String getId();

        RecommendationMode getRecommendationMode();
    }

    /** 创建幂等重放与激活接口只取模式，不进入持久化上下文。 */
    @Query("SELECT t.id AS id, t.recommendationMode AS recommendationMode "
            + "FROM OmSelectionTask t WHERE t.id = :id AND t.userId = :userId")
    Optional<ModeProjection> findModeByIdAndUserId(@Param("id") String id, @Param("userId") Long userId);

    /** 归档时只取会话下未终结的任务，终态任务保持原记录。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM OmSelectionTask t WHERE t.conversationId = :conversationId "
            + "AND t.status NOT IN :terminalStatuses ORDER BY t.createdAt ASC, t.id ASC")
    List<OmSelectionTask> findOpenTasksForUpdate(@Param("conversationId") String conversationId,
                                                 @Param("terminalStatuses") Collection<SelectionTaskStatus> terminalStatuses);
}
