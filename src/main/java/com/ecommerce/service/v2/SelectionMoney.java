package com.ecommerce.service.v2;

import com.ecommerce.exception.V2ApiException;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 金额口径：十进制字符串、两位小数、范围检查。计算一律使用 BigDecimal。 */
final class SelectionMoney {

    static final BigDecimal MAX_AMOUNT = new BigDecimal("99999999.99");
    static final BigDecimal MIN_AMOUNT = new BigDecimal("0.01");

    private SelectionMoney() {
    }

    /** 请求中的金额只接受十进制字符串，拒绝指数、负数与超过两位小数。 */
    static BigDecimal parseBudget(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        if (!text.matches("^\\d{1,8}(\\.\\d{1,2})?$")) {
            throw V2ApiException.invalidArgument("预算必须是非指数形式的十进制数字，最多两位小数");
        }
        return requireBudget(new BigDecimal(text));
    }

    static BigDecimal requireBudget(BigDecimal budget) {
        if (budget == null) {
            return null;
        }
        if (budget.scale() > 2) {
            throw V2ApiException.invalidArgument("预算最多两位小数");
        }
        if (budget.compareTo(MIN_AMOUNT) < 0 || budget.compareTo(MAX_AMOUNT) > 0) {
            throw new V2ApiException(400, "AMOUNT_OUT_OF_RANGE", false,
                    "预算必须在 0.01 到 99999999.99 之间");
        }
        return budget.setScale(2, RoundingMode.UNNECESSARY);
    }

    static BigDecimal lineAmount(BigDecimal unitPrice, int quantity) {
        BigDecimal line = unitPrice.multiply(BigDecimal.valueOf(quantity)).setScale(2, RoundingMode.UNNECESSARY);
        if (line.compareTo(MAX_AMOUNT) > 0) {
            throw new V2ApiException(400, "AMOUNT_OUT_OF_RANGE", false, "单行金额超出订单范围");
        }
        return line;
    }

    static BigDecimal requireTotal(BigDecimal total) {
        if (total.compareTo(MAX_AMOUNT) > 0) {
            throw new V2ApiException(400, "AMOUNT_OUT_OF_RANGE", false, "订单总金额超出范围");
        }
        return total;
    }

    /** 金额统一以两位小数字符串对外，避免浮点与科学计数法。 */
    static String text(BigDecimal amount) {
        return amount == null ? null : amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    static String canonical(BigDecimal amount) {
        return amount == null ? "null" : amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }
}
