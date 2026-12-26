package com.ecommerce.controller.v2;

import com.ecommerce.dto.v2.OptionDtos;
import org.junit.jupiter.api.Test;
import jakarta.validation.Validation;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.assertThat;

class MultiOptionContractTest {
    @Test
    void selectedConfirmationUsesIndependentVersionsAndRequestIdentity() {
        assertThat(Arrays.stream(OptionDtos.SelectedConfirmationRequest.class.getRecordComponents())
                .map(c -> c.getName()).toList()).containsExactly("clientRequestId",
                "expectedRequirementsVersion", "expectedSelectionVersion", "planId", "addressId",
                "paymentMethod", "remark");
    }

    @Test
    void requirementsVersionHasNoSlotCountUpperBound() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var request = new OptionDtos.GroupCreateRequest(java.util.UUID.randomUUID().toString(),
                    4L, java.util.List.of());
            assertThat(factory.getValidator().validate(request).stream()
                    .filter(v -> v.getPropertyPath().toString().equals("expectedRequirementsVersion")))
                    .isEmpty();
        }
    }
}
