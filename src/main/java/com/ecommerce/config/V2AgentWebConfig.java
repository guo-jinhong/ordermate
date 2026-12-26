package com.ecommerce.config;

import com.ecommerce.security.AgentServiceAuthInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 把服务身份校验限制在 v2 Agent 路由上。
 * matcher 不含 context-path（/api），与 SecurityConfig 的写法保持一致。
 */
@Configuration
@RequiredArgsConstructor
public class V2AgentWebConfig implements WebMvcConfigurer {

    private final AgentServiceAuthInterceptor agentServiceAuthInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(agentServiceAuthInterceptor).addPathPatterns("/v2/agent/**");
    }
}
