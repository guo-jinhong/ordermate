package com.ecommerce.repository;

import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.OmConversation;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface OmConversationRepository extends JpaRepository<OmConversation, String> {

    Optional<OmConversation> findByIdAndUserId(String id, Long userId);

    /** 会话写入口统一按 user_id + id 加行锁；跨账号查询直接为空。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM OmConversation c WHERE c.id = :id AND c.userId = :userId")
    Optional<OmConversation> findForUpdate(@Param("id") String id, @Param("userId") Long userId);

    long countByUserIdAndStatus(Long userId, ConversationStatus status);

    @Query("SELECT c FROM OmConversation c WHERE c.userId = :userId "
            + "ORDER BY c.updatedAt DESC, c.id DESC")
    List<OmConversation> findFirstPage(@Param("userId") Long userId, Pageable pageable);

    /** 键集分页：时间与 id 同时参与比较，避免同一微秒内的重复或漏项。 */
    @Query("SELECT c FROM OmConversation c WHERE c.userId = :userId "
            + "AND (c.updatedAt < :beforeUpdatedAt OR (c.updatedAt = :beforeUpdatedAt AND c.id < :beforeId)) "
            + "ORDER BY c.updatedAt DESC, c.id DESC")
    List<OmConversation> findPageBefore(@Param("userId") Long userId,
                                        @Param("beforeUpdatedAt") Instant beforeUpdatedAt,
                                        @Param("beforeId") String beforeId,
                                        Pageable pageable);

    /**
     * 归档满保留期且无有效 run 的会话，供 30 天物理清理分批删除。
     * 消息、任务、方案项与确认由外键 ON DELETE CASCADE 一并删除，原订单保留。
     */
    @Query("SELECT c.id FROM OmConversation c WHERE c.status = com.ecommerce.entity.ConversationStatus.ARCHIVED "
            + "AND c.archivedAt IS NOT NULL AND c.archivedAt < :cutoff AND c.activeRunId IS NULL "
            + "ORDER BY c.archivedAt ASC, c.id ASC")
    List<String> findPurgeableIds(@Param("cutoff") Instant cutoff, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM OmConversation c WHERE c.id IN :ids")
    int deleteByIds(@Param("ids") List<String> ids);
}
