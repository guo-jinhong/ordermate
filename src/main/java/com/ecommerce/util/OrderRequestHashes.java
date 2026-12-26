package com.ecommerce.util;

import com.ecommerce.dto.CreateOrderDTO;
import com.ecommerce.dto.OrderItemDTO;
import com.ecommerce.exception.BusinessException;
import java.util.Comparator;
import java.util.Objects;
import java.util.stream.Collectors;

/** 与既有订单幂等键使用同一规范化摘要，v2 恢复不得另写宽松的商品匹配规则。 */
public final class OrderRequestHashes {
    private OrderRequestHashes() { }

    public static String hash(CreateOrderDTO request) {
        if (request.getItems() == null || request.getItems().isEmpty()) {
            throw new BusinessException("Order must contain at least one item");
        }
        String items = request.getItems().stream().sorted(Comparator.comparing(OrderItemDTO::getProductId))
                .map(i -> i.getProductId() + ":" + i.getQuantity()).collect(Collectors.joining(","));
        if (request.getItems().stream().map(OrderItemDTO::getProductId).distinct().count() != request.getItems().size()) {
            throw new BusinessException("Duplicate product in order");
        }
        String remark = Objects.toString(request.getRemark(), "");
        String method = Objects.toString(request.getPaymentMethod(), "");
        String payload = request.getAddressId() + "|" + method.length() + ":" + method + "|"
                + remark.length() + ":" + remark + "|" + items;
        return V2Hashes.sha256Hex(payload);
    }
}
