package com.ecommerce.service.impl;

import com.ecommerce.dto.ProductDTO;
import com.ecommerce.entity.Product;
import com.ecommerce.entity.Category;
import com.ecommerce.exception.ResourceNotFoundException;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.CategoryRepository;
import com.ecommerce.service.ProductService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
public class ProductServiceImpl implements ProductService {
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;

    @Override
    public ProductDTO createProduct(ProductDTO productDTO) {
        Category category = null;
        if (productDTO.getCategoryId() != null) {
            category = categoryRepository.findById(productDTO.getCategoryId())
                    .orElseThrow(() -> new ResourceNotFoundException("Category not found"));
        }

        Product product = Product.builder()
                .name(productDTO.getName())
                .description(productDTO.getDescription())
                .price(productDTO.getPrice())
                .stock(productDTO.getStock())
                .imageUrl(productDTO.getImageUrl())
                .category(category)
                .build();

        Product savedProduct = productRepository.save(product);
        return convertToDTO(savedProduct);
    }

    @Override
    public ProductDTO updateProduct(Long productId, ProductDTO productDTO) {
        var identity = productRepository.findCatalogIdentity(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
        // 与属性维护统一为分类升序 → 商品锁，读取最新实体后再修改，避免覆盖并发属性更新。
        java.util.Map<Long, Category> lockedCategories = new java.util.HashMap<>();
        for (Long categoryId : java.util.stream.Stream.of(identity.getCategoryId(), productDTO.getCategoryId())
                .filter(java.util.Objects::nonNull).distinct().sorted().toList()) {
            lockedCategories.put(categoryId, categoryRepository.findByIdForUpdate(categoryId)
                    .orElseThrow(() -> new ResourceNotFoundException("Category not found")));
        }
        Product product = productRepository.findByIdForUpdate(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
        Long actualCategoryId = product.getCategory() == null ? null : product.getCategory().getId();
        if (!java.util.Objects.equals(actualCategoryId, identity.getCategoryId())) {
            throw new com.ecommerce.exception.BusinessException(409, "商品分类已变化，请重新读取后再修改");
        }

        if (productDTO.getName() != null) {
            product.setName(productDTO.getName());
        }
        if (productDTO.getDescription() != null) {
            product.setDescription(productDTO.getDescription());
        }
        if (productDTO.getPrice() != null) {
            product.setPrice(productDTO.getPrice());
        }
        if (productDTO.getStock() != null) {
            product.setStock(productDTO.getStock());
        }
        if (productDTO.getImageUrl() != null) {
            product.setImageUrl(productDTO.getImageUrl());
        }
        if (productDTO.getCategoryId() != null) {
            Category category = lockedCategories.get(productDTO.getCategoryId());
            boolean categoryChanged = product.getCategory() == null
                    || !product.getCategory().getId().equals(category.getId());
            product.setCategory(category);
            if (categoryChanged) {
                // 换分类后旧属性不再适用：清空并按版本递增，避免继续参与新分类的属性匹配。
                product.setAttributes(null);
                product.setAttributesVersion(product.getAttributesVersion() + 1);
            }
        }
        if (productDTO.getStatus() != null) {
            product.setStatus(productDTO.getStatus());
        }

        Product updatedProduct = productRepository.save(product);
        return convertToDTO(updatedProduct);
    }

    @Override
    @Transactional(readOnly = true)
    public ProductDTO getProductById(Long productId) {
        Product product = getProductEntityById(productId);
        return convertToDTO(product);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductDTO> getAllProducts() {
        return productRepository.findByStatus(1).stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductDTO> getProductsByCategory(Long categoryId) {
        return productRepository.findByStatusAndCategoryId(1, categoryId).stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductDTO> searchProducts(String keyword) {
        String safeKeyword = sanitizeKeyword(keyword);
        return productRepository.searchProducts(safeKeyword).stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ProductDTO> searchProducts(String keyword, int page, int size) {
        String safeKeyword = sanitizeKeyword(keyword);
        Pageable pageable = PageRequest.of(page, Math.min(size, 50));
        return productRepository.searchProductsPaged(safeKeyword, pageable)
                .map(this::convertToDTO);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ProductDTO> searchProducts(String keyword, int page, int size, BigDecimal minPrice, BigDecimal maxPrice, Boolean inStock, LocalDateTime createdAfter) {
        String safeKeyword = sanitizeKeyword(keyword);
        Pageable pageable = PageRequest.of(page, Math.min(size, 50));
        return productRepository.searchProductsWithFilters(safeKeyword, minPrice, maxPrice, inStock, createdAfter, pageable)
                .map(this::convertToDTO);
    }

    private String sanitizeKeyword(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return "";
        }
        String trimmed = keyword.trim();
        if (trimmed.length() > 50) {
            trimmed = trimmed.substring(0, 50);
        }
        return trimmed.replace("%", "\\%").replace("_", "\\_");
    }

    @Override
    public void deleteProduct(Long productId) {
        Product product = getProductEntityById(productId);
        product.setStatus(0);
        productRepository.save(product);
    }

    @Override
    @Transactional(readOnly = true)
    public Product getProductEntityById(Long productId) {
        return productRepository.findById(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
    }

    @Override
    public Product getProductEntityForUpdate(Long productId) {
        return productRepository.findByIdForUpdate(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
    }

    private ProductDTO convertToDTO(Product product) {
        return ProductDTO.builder()
                .id(product.getId())
                .name(product.getName())
                .description(product.getDescription())
                .price(product.getPrice())
                .stock(product.getStock())
                .imageUrl(product.getImageUrl())
                .categoryId(product.getCategory() != null ? product.getCategory().getId() : null)
                .status(product.getStatus())
                .createdAt(product.getCreatedAt())
                .updatedAt(product.getUpdatedAt())
                .build();
    }
}
