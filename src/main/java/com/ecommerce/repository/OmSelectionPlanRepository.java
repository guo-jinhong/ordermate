package com.ecommerce.repository;

import com.ecommerce.entity.OmSelectionPlan;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface OmSelectionPlanRepository extends JpaRepository<OmSelectionPlan, String> {

    Optional<OmSelectionPlan> findByTaskIdAndCreateRequestId(String taskId, String createRequestId);

    Optional<OmSelectionPlan> findByIdAndTaskId(String id, String taskId);

    List<OmSelectionPlan> findByTaskIdOrderByPlanVersionDesc(String taskId);
}
