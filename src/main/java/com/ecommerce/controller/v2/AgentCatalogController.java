package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.CatalogDtos;
import com.ecommerce.service.v2.AgentCatalogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

/** v2 商品候选与分类读取，供 Agent 在有界候选内做组合。 */
@Tag(name = "Agent v2 Catalog", description = "商品候选与分类接口")
@RestController
@RequestMapping("/v2/agent/catalog")
@RequiredArgsConstructor
public class AgentCatalogController {

    private final AgentCatalogService catalogService;

    @Operation(summary = "分页检索候选商品，按价格与 ID 稳定排序")
    @GetMapping("/products")
    public ApiResponse<CatalogDtos.ProductPage> products(
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String productType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) BigDecimal minPrice,
            @RequestParam(required = false) BigDecimal maxPrice,
            @RequestParam(required = false) Boolean inStock,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return ApiResponse.success(catalogService.products(categoryId, productType, keyword,
                minPrice, maxPrice, inStock, page, size));
    }

    @Operation(summary = "分类、属性 schema、版本与允许的 productType")
    @GetMapping("/categories")
    public ApiResponse<CatalogDtos.CategoryList> categories() {
        return ApiResponse.success(catalogService.categories());
    }
}
