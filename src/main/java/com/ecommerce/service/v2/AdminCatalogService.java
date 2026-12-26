package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.AdminDtos;
import com.ecommerce.dto.v2.CatalogDtos;
import com.ecommerce.entity.Category;
import com.ecommerce.entity.Product;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.CategoryRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理员属性维护：schema 与商品属性都走条件更新，版本递增由 Java 维护。
 * 先锁分类再锁商品，重新核对商品仍属于该分类；角色以数据库当前值为准。
 */
@Service
@RequiredArgsConstructor
@Transactional
public class AdminCatalogService {

    private final UserRepository users;
    private final CategoryRepository categories;
    private final ProductRepository products;

    /** 更新分类 schema：先校验结构，再核对现有商品属性仍合法，最后递增版本。 */
    public CatalogDtos.CategoryView updateSchema(Long adminUserId, Long categoryId,
                                                 AdminDtos.SchemaUpdateRequest request) {
        V2Users.requireAdmin(users, adminUserId);
        Category category = categories.findByIdForUpdate(categoryId)
                .orElseThrow(() -> V2ApiException.notFound("分类不存在"));
        if (category.getAttributeSchemaVersion() != request.expectedSchemaVersion().intValue()) {
            throw V2ApiException.conflict("VERSION_CONFLICT", "分类属性版本已变化，请重新读取");
        }

        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseSubmitted(request.attributeSchema());
        AttributeSchemaSupport.validateSchema(schema);

        List<Product> related = products.findByCategoryId(categoryId);
        for (Product product : related) {
            if (product.getAttributes() == null || product.getAttributes().isEmpty()) {
                continue;
            }
            try {
                AttributeSchemaSupport.validateProductAttributes(schema, product.getAttributes());
            } catch (V2ApiException e) {
                throw V2ApiException.invalidArgument(
                        "现有商品 " + product.getId() + " 的属性不符合新 schema: " + e.getMessage());
            }
        }

        int newVersion = category.getAttributeSchemaVersion() + 1;
        category.setAttributeSchema(AttributeSchemaSupport.toStorageMap(schema, newVersion));
        category.setAttributeSchemaVersion(newVersion);
        return toView(category, schema, newVersion);
    }

    /** 更新商品属性：分类与商品都加锁，商品改分类后旧属性不再参与匹配。 */
    public AdminDtos.AttributesView updateAttributes(Long adminUserId, Long productId,
                                                     AdminDtos.AttributesUpdateRequest request) {
        V2Users.requireAdmin(users, adminUserId);
        Long categoryId = products.findCategoryIdById(productId)
                .orElseThrow(() -> V2ApiException.notFound("商品不存在"));
        if (categoryId == null) {
            throw V2ApiException.invalidArgument("商品没有分类，无法维护属性");
        }
        Category category = categories.findByIdForUpdate(categoryId)
                .orElseThrow(() -> V2ApiException.notFound("分类不存在"));
        Product product = products.findByIdForUpdate(productId)
                .orElseThrow(() -> V2ApiException.notFound("商品不存在"));
        if (product.getCategory() == null || !categoryId.equals(product.getCategory().getId())) {
            throw V2ApiException.conflict("VERSION_CONFLICT", "商品分类已变化，请重新读取");
        }
        if (product.getAttributesVersion() != request.expectedAttributesVersion().intValue()) {
            throw V2ApiException.conflict("VERSION_CONFLICT", "商品属性版本已变化，请重新读取");
        }

        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseStored(category.getAttributeSchema());
        AttributeSchemaSupport.validateProductAttributes(schema, request.attributes());

        product.setAttributes(new LinkedHashMap<>(request.attributes()));
        product.setAttributesVersion(product.getAttributesVersion() + 1);
        return new AdminDtos.AttributesView(product.getId(), product.getAttributesVersion(),
                product.getAttributes());
    }

    private CatalogDtos.CategoryView toView(Category category, AttributeSchemaSupport.Schema schema,
                                            int version) {
        Map<String, Object> stored = new LinkedHashMap<>(AttributeSchemaSupport.toStorageMap(schema, version));
        return new CatalogDtos.CategoryView(category.getId(), category.getName(), version,
                AttributeSchemaSupport.declaredTypes(schema), stored);
    }
}
