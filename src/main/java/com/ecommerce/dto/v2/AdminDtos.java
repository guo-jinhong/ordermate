package com.ecommerce.dto.v2;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.util.Map;

/** 管理员属性维护契约：条件更新，版本不匹配返回 409。 */
public final class AdminDtos {

    private AdminDtos() {
    }

    public record SchemaUpdateRequest(
            @NotNull @Min(0) Long expectedSchemaVersion,
            @NotNull Map<String, Object> attributeSchema) {
    }

    public record AttributesUpdateRequest(
            @NotNull @Min(0) Long expectedAttributesVersion,
            @NotNull Map<String, Object> attributes) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AttributesView(long productId, int attributesVersion, Map<String, Object> attributes) {
    }
}
