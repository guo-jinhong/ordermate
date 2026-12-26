package com.ecommerce.security;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.V2ErrorBody;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

import java.nio.charset.StandardCharsets;

/**
 * v2 路由使用 401 + AUTH_REQUIRED，其余路由保持原有的 403 空响应，
 * 避免改变旧接口对未认证请求的表达。
 */
@RequiredArgsConstructor
public class V2AgentAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private static final String V2_AGENT_PREFIX = "/v2/agent/";

    private final ObjectMapper objectMapper;

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException authException) throws java.io.IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.startsWith(V2_AGENT_PREFIX)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), ApiResponse.fail(401, "请先登录",
                V2ErrorBody.data("AUTH_REQUIRED", false, MDC.get("traceId"), null)));
    }
}
