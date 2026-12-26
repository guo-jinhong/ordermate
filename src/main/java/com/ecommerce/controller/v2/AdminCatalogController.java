package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.AdminDtos;
import com.ecommerce.dto.v2.CatalogDtos;
import com.ecommerce.service.v2.AdminCatalogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员属性维护入口：路径沿用 /admin/**（JWT ADMIN 角色），
 * 服务层再按数据库当前角色复核，错误体与 v2 一致。
 */
@Tag(name = "Admin Catalog v2", description = "分类属性 schema 与商品属性维护")
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminCatalogController {

    private final AdminCatalogService adminCatalogService;

    @Operation(summary = "按版本更新分类属性 schema")
    @PutMapping("/categories/{categoryId}/attribute-schema")
    public ApiResponse<CatalogDtos.CategoryView> updateSchema(
            Authentication authentication,
            @PathVariable Long categoryId,
            @Valid @RequestBody AdminDtos.SchemaUpdateRequest request) {
        return ApiResponse.success(adminCatalogService.updateSchema(userId(authentication), categoryId, request));
    }

    @Operation(summary = "按版本更新商品属性")
    @PutMapping("/products/{productId}/attributes")
    public ApiResponse<AdminDtos.AttributesView> updateAttributes(
            Authentication authentication,
            @PathVariable Long productId,
            @Valid @RequestBody AdminDtos.AttributesUpdateRequest request) {
        return ApiResponse.success(
                adminCatalogService.updateAttributes(userId(authentication), productId, request));
    }

    private Long userId(Authentication authentication) {
        return (Long) authentication.getPrincipal();
    }
}
