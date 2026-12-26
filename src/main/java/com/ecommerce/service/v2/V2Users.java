package com.ecommerce.service.v2;

import com.ecommerce.entity.User;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.UserRepository;

/** v2 写入口统一的用户行锁与账号状态检查，锁顺序为用户行优先。 */
final class V2Users {

    private V2Users() {
    }

    static User lockActive(UserRepository users, Long userId) {
        User user = users.findByIdForUpdate(userId)
                .orElseThrow(() -> V2ApiException.forbidden("ACCOUNT_DISABLED", "账号不可用"));
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw V2ApiException.forbidden("ACCOUNT_DISABLED", "账号不可用");
        }
        return user;
    }

    static void requireAdmin(UserRepository users, Long userId) {
        User user = users.findById(userId)
                .orElseThrow(() -> V2ApiException.forbidden("ADMIN_REQUIRED", "需要管理员权限"));
        if (user.getRole() == null || user.getRole() != 1 || user.getStatus() == null
                || user.getStatus() != 1) {
            throw V2ApiException.forbidden("ADMIN_REQUIRED", "需要管理员权限");
        }
    }
}
