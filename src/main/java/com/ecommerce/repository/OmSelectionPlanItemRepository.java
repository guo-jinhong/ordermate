package com.ecommerce.repository;

import com.ecommerce.entity.OmSelectionPlanItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface OmSelectionPlanItemRepository extends JpaRepository<OmSelectionPlanItem, Long> {

    List<OmSelectionPlanItem> findByPlanIdOrderByProductIdAsc(String planId);
}
