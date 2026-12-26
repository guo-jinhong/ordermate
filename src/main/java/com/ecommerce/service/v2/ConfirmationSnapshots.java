package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.ConfirmationDtos;
import com.ecommerce.entity.Address;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 确认快照工具：token 生成、地址规范化摘要、脱敏展示与快照摘要。
 * 地址原文只进入 Java 快照与订单必要字段，公共展示只使用脱敏片段。
 */
final class ConfirmationSnapshots {

    /** v2 token 前缀，与旧确认 token 命名空间隔离。 */
    static final String TOKEN_PREFIX = "om2_";

    /** 完整匹配才进入 Java v2 确认路径，旧随机 token 即使同前缀也不会误路由。 */
    static final Pattern TOKEN_PATTERN = Pattern.compile("^om2_[A-Za-z0-9_-]{43}$");

    private static final SecureRandom RANDOM = new SecureRandom();

    private ConfirmationSnapshots() {
    }

    /** om2_ + 32 字节安全随机数的 base64url（无填充），共 47 字符。 */
    static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static boolean isV2Token(String token) {
        return token != null && TOKEN_PATTERN.matcher(token).matches();
    }

    /** 地址快照：保存下单所需的原文，仅存于确认与订单。 */
    static Map<String, Object> addressSnapshot(Address address) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("name", address.getName());
        snapshot.put("phone", address.getPhone());
        snapshot.put("province", address.getProvince());
        snapshot.put("city", address.getCity());
        snapshot.put("district", address.getDistrict());
        snapshot.put("address", address.getAddress());
        return snapshot;
    }

    /**
     * 规范化地址摘要：固定字段顺序并用长度前缀消除分隔符歧义，
     * 地址任一字段变化都会使旧确认失效。
     */
    static String addressHash(Address address) {
        return SelectionCanonical.hash(List.of(
                field(address.getName()),
                field(address.getPhone()),
                field(address.getProvince()),
                field(address.getCity()),
                field(address.getDistrict()),
                field(address.getAddress())));
    }

    private static String field(String value) {
        String text = value == null ? "" : value;
        return text.length() + ":" + text;
    }

    /** 快照摘要：账号、会话、任务、方案、商品价格与数量、地址、支付方式及备注。 */
    static String snapshotHash(Long userId, String conversationId, String taskId, String planId,
                               List<Map<String, Object>> items, String addressHash,
                               String paymentMethod, String remark) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("userId", userId);
        root.put("conversationId", conversationId);
        root.put("taskId", taskId);
        root.put("planId", planId);
        root.put("items", items);
        root.put("addressHash", addressHash);
        root.put("paymentMethod", paymentMethod);
        root.put("remark", remark == null ? "" : remark);
        return SelectionCanonical.hash(root);
    }

    /** 脱敏展示：只保留识别所需片段，不含完整门牌与完整电话。 */
    static ConfirmationDtos.ShippingSummary shippingSummary(Map<String, Object> snapshot) {
        String province = text(snapshot.get("province"));
        String city = text(snapshot.get("city"));
        String district = text(snapshot.get("district"));
        String detail = text(snapshot.get("address"));
        String region = province + city + district;
        String maskedDetail = detail.length() <= 6 ? "****"
                : detail.substring(0, 6) + "****";
        return new ConfirmationDtos.ShippingSummary(
                maskName(text(snapshot.get("name"))),
                maskPhone(text(snapshot.get("phone"))),
                region + maskedDetail);
    }

    private static String maskName(String name) {
        if (name.isEmpty()) {
            return "*";
        }
        return name.charAt(0) + "**";
    }

    private static String maskPhone(String phone) {
        if (phone.length() < 7) {
            return "****";
        }
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
