package com.ecommerce.dto.v2;
import jakarta.validation.constraints.*;
import java.time.LocalDate;
public final class RecommendationDtos {
    public record SearchRequest(@NotNull @Min(1) Long requirementsVersion,
        @NotNull com.ecommerce.entity.OptionStrategy strategy, @NotNull java.util.UUID requirementId,
        String optionId, @Min(1) Long expectedOptionRevision, String basePlanId,
        OptionDtos.ReplacementKind kind, @jakarta.validation.Valid OptionDtos.ReplacementTarget target,
        Boolean replaceAllProducts, String after, @Min(1) @Max(50) Integer limit) { }

    public record ReleaseRequest(@NotNull @Min(0) Long expectedVersion, LocalDate releaseDate,
        @Pattern(regexp="MANUFACTURER|VERIFIED_DOCUMENT|DEMO") String sourceKind,
        @Size(max=500) String sourceRef) { }
}
