package com.ecommerce.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 方案明细：真实商品快照 + 权威价格 + 属性版本 + 需求分配。
 * 同一方案内相同商品只出现一次，数量为聚合值。
 */
@Entity
@Table(name = "om_selection_plan_items")
@Getter
@Setter
@NoArgsConstructor
public class OmSelectionPlanItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "plan_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String planId;

    @Column(name = "product_id", nullable = false)
    private Long productId;

    @Column(name = "category_id", nullable = false)
    private Long categoryId;

    @Column(name = "product_name", nullable = false, length = 255)
    private String productName;

    @Column(name = "image_url", length = 500)
    private String imageUrl;

    @Column(name = "quantity", nullable = false)
    private int quantity;

    @Column(name = "unit_price", nullable = false, precision = 10, scale = 2)
    private BigDecimal unitPrice;

    @Column(name = "line_amount", nullable = false, precision = 10, scale = 2)
    private BigDecimal lineAmount;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "attributes_snapshot", nullable = false, columnDefinition = "json")
    private Map<String, Object> attributesSnapshot;

    @Column(name = "attributes_version", nullable = false)
    private int attributesVersion;

    @Column(name = "category_schema_version", nullable = false)
    private int categorySchemaVersion;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "requirement_allocations", nullable = false, columnDefinition = "json")
    private List<Map<String, Object>> requirementAllocations;
}
