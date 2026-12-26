package com.ecommerce.dto.v2;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/** 商品候选与分类读取契约，金额为十进制字符串。 */
public final class CatalogDtos {

    private CatalogDtos() {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ProductCandidate(
            long productId,
            String name,
            String imageUrl,
            Long categoryId,
            String productType,
            String price,
            int stock,
            boolean inStock,
            Map<String, Object> attributes,
            int attributesVersion,
            int categorySchemaVersion) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ProductPage(List<ProductCandidate> products, int page, int size,
                              long totalElements, boolean hasMore) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CategoryView(long categoryId, String name, int schemaVersion,
                               List<String> productTypes, Map<String, Object> attributeSchema) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CategoryList(List<CategoryView> items) {
    }
}
