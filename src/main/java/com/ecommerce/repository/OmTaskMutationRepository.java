package com.ecommerce.repository;

import com.ecommerce.entity.OmTaskMutation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface OmTaskMutationRepository extends JpaRepository<OmTaskMutation, Long> {

    Optional<OmTaskMutation> findByTaskIdAndClientRequestId(String taskId, String clientRequestId);

    Optional<OmTaskMutation> findByTaskIdAndOperationAndClientRequestId(String taskId, String operation,
                                                                        String clientRequestId);
}
