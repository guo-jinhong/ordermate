package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.ConfirmationDtos;
import com.ecommerce.entity.Address;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 确认快照工具：token 命名空间、地址摘要稳定性与脱敏展示。 */
class ConfirmationSnapshotsTest {

    private Address address() {
        return Address.builder()
                .id(11L)
                .name("张三")
                .phone("13812345678")
                .province("广东省")
                .city("深圳市")
                .district("南山区")
                .address("科技园南路 88 号 3 栋 501")
                .build();
    }

    @Test
    void tokenUsesV2NamespaceAndFullMatch() {
        String token = ConfirmationSnapshots.newToken();
        assertThat(token).startsWith("om2_").hasSize(47);
        assertThat(ConfirmationSnapshots.isV2Token(token)).isTrue();
        assertThat(ConfirmationSnapshots.newToken()).isNotEqualTo(token);
        assertThat(ConfirmationSnapshots.isV2Token("om2_short")).isFalse();
        assertThat(ConfirmationSnapshots.isV2Token(null)).isFalse();
        // 旧随机 token 即使带前缀也不进入 v2 路径。
        assertThat(ConfirmationSnapshots.isV2Token("om2_" + "a".repeat(42))).isFalse();
    }

    @Test
    void addressHashIsStableAndSensitiveToEveryField() {
        String baseline = ConfirmationSnapshots.addressHash(address());
        assertThat(baseline).hasSize(64);
        assertThat(ConfirmationSnapshots.addressHash(address())).isEqualTo(baseline);

        Address changed = address();
        changed.setPhone("13812345679");
        assertThat(ConfirmationSnapshots.addressHash(changed)).isNotEqualTo(baseline);

        Address detailChanged = address();
        detailChanged.setAddress("科技园南路 88 号 3 栋 502");
        assertThat(ConfirmationSnapshots.addressHash(detailChanged)).isNotEqualTo(baseline);
    }

    @Test
    void shippingSummaryMasksNamePhoneAndDetail() {
        ConfirmationDtos.ShippingSummary summary =
                ConfirmationSnapshots.shippingSummary(ConfirmationSnapshots.addressSnapshot(address()));
        assertThat(summary.name()).isEqualTo("张**");
        assertThat(summary.phone()).isEqualTo("138****5678");
        assertThat(summary.address()).contains("广东省深圳市南山区").doesNotContain("501");
        assertThat(summary.address()).endsWith("****");
    }

    @Test
    void snapshotHashBindsQuoteAddressAndIntent() {
        List<Map<String, Object>> items = List.of(Map.of("productId", 1L, "quantity", 1, "unitPrice", "799.00"));
        String baseline = ConfirmationSnapshots.snapshotHash(1L, "c", "t", "p", items, "hash", "DEMO", null);
        assertThat(ConfirmationSnapshots.snapshotHash(1L, "c", "t", "p", items, "hash", "DEMO", null))
                .isEqualTo(baseline);
        assertThat(ConfirmationSnapshots.snapshotHash(1L, "c", "t", "p", items, "hash", "DEMO", "备注"))
                .isNotEqualTo(baseline);
        assertThat(ConfirmationSnapshots.snapshotHash(1L, "c", "t", "p", items, "other", "DEMO", null))
                .isNotEqualTo(baseline);
    }

    @Test
    void shortDoorNumberIsActuallyMasked() {
        Address shortAddress = address();
        shortAddress.setAddress("501室");
        assertThat(ConfirmationSnapshots.shippingSummary(ConfirmationSnapshots.addressSnapshot(shortAddress)).address())
                .doesNotContain("501室").endsWith("****");
    }
}
