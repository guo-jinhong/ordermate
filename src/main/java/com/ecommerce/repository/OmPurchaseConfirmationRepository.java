package com.ecommerce.repository;

import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.OmPurchaseConfirmation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

@Repository
public interface OmPurchaseConfirmationRepository extends JpaRepository<OmPurchaseConfirmation, String> {

    Optional<OmPurchaseConfirmation> findByToken(String token);

    interface TokenIdentity {
        String getId();

        Long getUserId();

        String getTaskId();
    }

    /**
     * 只取 token 的归属字段。加锁前若把实体读进持久化上下文，
     * 后续 findByIdForUpdate 会返回一级缓存里的旧快照，导致并发批准读到 PENDING。
     */
    @Query("SELECT c.id AS id, c.userId AS userId, c.taskId AS taskId "
            + "FROM OmPurchaseConfirmation c WHERE c.token = :token")
    Optional<TokenIdentity> findIdentityByToken(@Param("token") String token);

    /** 历史卡片仅存 confirmationId，恢复读取仍须经过完整归属与行锁校验。 */
    @Query("SELECT c.id AS id, c.userId AS userId, c.taskId AS taskId "
            + "FROM OmPurchaseConfirmation c WHERE c.id = :id")
    Optional<TokenIdentity> findIdentityById(@Param("id") String id);

    /** 批准与核实按确认行加锁，锁顺序在任务行之后、地址行之前。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM OmPurchaseConfirmation c WHERE c.id = :id")
    Optional<OmPurchaseConfirmation> findByIdForUpdate(@Param("id") String id);

    /**
     * 任务改版、取消与归档时把待确认快照收敛到终态。
     * 只作用于 PENDING，已执行的确认保留原订单结果。
     */
    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE OmPurchaseConfirmation c SET c.status = :target, c.decidedAt = :now "
            + "WHERE c.taskId = :taskId AND c.status = com.ecommerce.entity.ConfirmationStatus.PENDING")
    int closePendingConfirmations(@Param("taskId") String taskId,
                                  @Param("target") ConfirmationStatus target,
                                  @Param("now") Instant now);

    /** 切换选择、更新已选中套和选中套失效时只收敛该套的待确认，不误伤其他候选。 */
    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE OmPurchaseConfirmation c SET c.status = :target, c.decidedAt = :now "
            + "WHERE c.taskId = :taskId AND c.optionId = :optionId "
            + "AND c.status = com.ecommerce.entity.ConfirmationStatus.PENDING")
    int closePendingConfirmationsForOption(@Param("taskId") String taskId,
                                           @Param("optionId") String optionId,
                                           @Param("target") ConfirmationStatus target,
                                           @Param("now") Instant now);

    /**
     * LEGACY 激活 MULTI 时把待确认绑到兼容槽位：旧确认原本 option_id 为空，
     * 不绑定会在 MULTI 核验里被当成「选择已变化」而错误失效。
     */
    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE OmPurchaseConfirmation c SET c.optionId = :optionId, c.optionRevision = :revision "
            + "WHERE c.taskId = :taskId AND c.planId = :planId "
            + "AND c.status = com.ecommerce.entity.ConfirmationStatus.PENDING")
    int bindPendingToOption(@Param("taskId") String taskId,
                            @Param("planId") String planId,
                            @Param("optionId") String optionId,
                            @Param("revision") int revision);

    /** 只取某套的待确认摘要，用于选择指针的恢复读取。 */
    @Query("SELECT c.id AS id, c.status AS status, c.expiresAt AS expiresAt "
            + "FROM OmPurchaseConfirmation c WHERE c.taskId = :taskId AND c.optionId = :optionId "
            + "AND c.status = com.ecommerce.entity.ConfirmationStatus.PENDING ORDER BY c.createdAt DESC, c.id DESC")
    java.util.List<PendingBrief> findPendingByOption(@Param("taskId") String taskId, @Param("optionId") String optionId);

    interface PendingBrief {
        String getId();

        ConfirmationStatus getStatus();

        Instant getExpiresAt();
    }
}
