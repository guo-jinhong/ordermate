package com.ecommerce.security;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.V2ErrorBody;
import com.ecommerce.entity.User;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.util.SecurityUtils;
import com.ecommerce.util.V2Hashes;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;

/**
 * v2 范围的服务身份校验，在 Spring Security 完成 JWT 认证之后执行。
 * 只挂载在 /v2/agent/** 上，不改变旧路由、Filter 顺序和既有错误表达。
 */
@Component
@RequiredArgsConstructor
public class AgentServiceAuthInterceptor implements HandlerInterceptor {

    public static final String SERVICE_TOKEN_HEADER = "X-Agent-Service-Token";

    private final AgentProperties properties;
    private final UserRepository users;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!serviceTokenConfigured()) {
            return reject(response, 503, "SERVICE_AUTH_UNCONFIGURED", "服务通道尚未就绪", false);
        }
        String provided = request.getHeader(SERVICE_TOKEN_HEADER);
        if (provided == null || provided.isBlank()
                || !V2Hashes.constantTimeEquals(provided.trim(), properties.getServiceToken().trim())) {
            return reject(response, 403, "SERVICE_AUTH_INVALID", "服务身份校验失败", false);
        }

        Long userId = SecurityUtils.getCurrentUserId();
        if (userId == null) {
            return reject(response, 401, "AUTH_REQUIRED", "请先登录", false);
        }
        User user = users.findById(userId).orElse(null);
        if (user == null) {
            return reject(response, 401, "AUTH_REQUIRED", "请先登录", false);
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            return reject(response, 403, "ACCOUNT_DISABLED", "账号不可用", false);
        }

        long declaredLength = request.getContentLengthLong();
        if (declaredLength > properties.getLimits().getMaxRequestBytes()) {
            return reject(response, 400, "INVALID_ARGUMENT", "请求体超出上限", false);
        }
        return true;
    }

    private boolean serviceTokenConfigured() {
        String token = properties.getServiceToken();
        return token != null
                && token.trim().getBytes(StandardCharsets.UTF_8).length >= properties.getMinTokenBytes();
    }

    private boolean reject(HttpServletResponse response, int status, String errorCode, String message,
                           boolean retryable) throws Exception {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        ApiResponse<Object> body = ApiResponse.fail(status, message,
                V2ErrorBody.data(errorCode, retryable, MDC.get("traceId"), null));
        objectMapper.writeValue(response.getWriter(), body);
        return false;
    }
}
