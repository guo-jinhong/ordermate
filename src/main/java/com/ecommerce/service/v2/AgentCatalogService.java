package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.CatalogDtos;
import com.ecommerce.entity.Category;
import com.ecommerce.repository.CategoryRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 商品候选与分类读取。只返回上架商品与启用分类，按价格与 ID 稳定排序。
 * 属性与版本随候选返回，供 Agent 在候选范围内做有界组合。
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AgentCatalogService {

    private static final int MAX_PAGE_SIZE = 50;

    private final JdbcTemplate jdbc;
    private final CategoryRepository categories;
    private final ObjectMapper objectMapper;

    public CatalogDtos.ProductPage products(Long categoryId, String productType, String keyword,
                                           BigDecimal minPrice, BigDecimal maxPrice, Boolean inStock,
                                           Integer page, Integer size) {
        int pageIndex = page == null ? 0 : page;
        if (pageIndex < 0) {
            throw com.ecommerce.exception.V2ApiException.invalidArgument("page 不能为负数");
        }
        int pageSize = size == null ? 20 : Math.min(size, MAX_PAGE_SIZE);
        if (pageSize < 1) {
            throw com.ecommerce.exception.V2ApiException.invalidArgument("size 必须为正整数");
        }
        if (categoryId != null && categoryId <= 0) {
            throw com.ecommerce.exception.V2ApiException.invalidArgument("categoryId 必须为正整数");
        }
        if (productType != null && !productType.isBlank()
                && !productType.matches("^[a-z][a-z0-9_]{0,39}$")) {
            throw com.ecommerce.exception.V2ApiException.invalidArgument("productType 格式不正确");
        }
        if (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0) {
            throw com.ecommerce.exception.V2ApiException.invalidArgument("minPrice 不能大于 maxPrice");
        }

        StringBuilder where = new StringBuilder(
                " FROM products p JOIN categories c ON c.id = p.category_id"
                        + " WHERE p.status = 1 AND c.status = 1");
        List<Object> args = new ArrayList<>();
        if (categoryId != null) {
            where.append(" AND p.category_id = ?");
            args.add(categoryId);
        }
        if (productType != null && !productType.isBlank()) {
            where.append(" AND JSON_UNQUOTE(JSON_EXTRACT(p.attributes, '$.product_type')) = ?");
            args.add(productType);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND p.name LIKE ?");
            args.add("%" + keyword.trim().replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (minPrice != null) {
            where.append(" AND p.price >= ?");
            args.add(minPrice);
        }
        if (maxPrice != null) {
            where.append(" AND p.price <= ?");
            args.add(maxPrice);
        }
        if (Boolean.TRUE.equals(inStock)) {
            where.append(" AND p.stock > 0");
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class, args.toArray());
        long totalElements = total == null ? 0 : total;

        List<Object> listArgs = new ArrayList<>(args);
        listArgs.add(pageSize);
        listArgs.add((long) pageIndex * pageSize);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.id AS product_id, p.name, p.image_url, p.category_id, p.price, p.stock,"
                        + " p.attributes, p.attributes_version, c.attribute_schema_version"
                        + where + " ORDER BY p.price ASC, p.id ASC LIMIT ? OFFSET ?",
                listArgs.toArray());

        List<CatalogDtos.ProductCandidate> items = rows.stream().map(this::toCandidate).toList();
        boolean hasMore = (long) (pageIndex + 1) * pageSize < totalElements;
        return new CatalogDtos.ProductPage(items, pageIndex, pageSize, totalElements, hasMore);
    }

    public CatalogDtos.CategoryList categories() {
        List<Category> active = categories.findByStatus(1);
        List<CatalogDtos.CategoryView> items = active.stream()
                .sorted(java.util.Comparator.comparing(Category::getId))
                .map(this::toCategoryView)
                .collect(Collectors.toList());
        return new CatalogDtos.CategoryList(items);
    }

    private CatalogDtos.ProductCandidate toCandidate(Map<String, Object> row) {
        Map<String, Object> attributes = parseAttributes((String) row.get("attributes"));
        Object productType = attributes.get(AttributeSchemaSupport.PRODUCT_TYPE);
        BigDecimal price = (BigDecimal) row.get("price");
        int stock = ((Number) row.get("stock")).intValue();
        return new CatalogDtos.ProductCandidate(
                ((Number) row.get("product_id")).longValue(),
                (String) row.get("name"),
                (String) row.get("image_url"),
                row.get("category_id") == null ? null : ((Number) row.get("category_id")).longValue(),
                productType instanceof String text ? text : null,
                SelectionMoney.text(price),
                stock,
                stock > 0,
                attributes,
                ((Number) row.get("attributes_version")).intValue(),
                ((Number) row.get("attribute_schema_version")).intValue());
    }

    private Map<String, Object> parseAttributes(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {
            });
        } catch (JsonProcessingException e) {
            throw com.ecommerce.exception.V2ApiException.internal("商品属性读取失败");
        }
    }

    private CatalogDtos.CategoryView toCategoryView(Category category) {
        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseStored(category.getAttributeSchema());
        Map<String, Object> stored = category.getAttributeSchema() == null
                ? null : new LinkedHashMap<>(category.getAttributeSchema());
        return new CatalogDtos.CategoryView(
                category.getId(),
                category.getName(),
                category.getAttributeSchemaVersion(),
                AttributeSchemaSupport.declaredTypes(schema),
                stored);
    }
}
