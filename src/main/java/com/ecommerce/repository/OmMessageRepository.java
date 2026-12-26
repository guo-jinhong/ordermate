package com.ecommerce.repository;

import com.ecommerce.entity.OmMessage;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface OmMessageRepository extends JpaRepository<OmMessage, String> {

    List<OmMessage> findByConversationIdAndRequestIdOrderBySeqAsc(String conversationId, String requestId);

    Optional<OmMessage> findByConversationIdAndSeq(String conversationId, Long seq);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM OmMessage m WHERE m.id = :id AND m.conversationId = :conversationId")
    Optional<OmMessage> findForUpdate(@Param("id") String id, @Param("conversationId") String conversationId);

    /** 最新一页：先按 seq 倒序取近端，再由服务层翻转为升序返回。 */
    @Query("SELECT m FROM OmMessage m WHERE m.conversationId = :conversationId ORDER BY m.seq DESC")
    List<OmMessage> findLatest(@Param("conversationId") String conversationId, Pageable pageable);

    @Query("SELECT m FROM OmMessage m WHERE m.conversationId = :conversationId AND m.seq < :beforeSeq "
            + "ORDER BY m.seq DESC")
    List<OmMessage> findBefore(@Param("conversationId") String conversationId,
                               @Param("beforeSeq") Long beforeSeq,
                               Pageable pageable);
}
