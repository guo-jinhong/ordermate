package com.ecommerce.security;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.entity.User;
import com.ecommerce.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentServiceAuthInterceptorTest {

    private static final String TOKEN = "0a1b2c3d4e5f60718293a4b5c6d7e8f9";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UserRepository users = mock(UserRepository.class);
    private AgentProperties properties;
    private AgentServiceAuthInterceptor interceptor;

    @BeforeEach
    void setUp() {
        properties = new AgentProperties();
        properties.setServiceToken(TOKEN);
        interceptor = new AgentServiceAuthInterceptor(properties, users, objectMapper);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returns503WhenServiceTokenUnconfigured() throws Exception {
        properties.setServiceToken("");
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = interceptor.preHandle(new MockHttpServletRequest(), response, new Object());
        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(errorCode(response)).isEqualTo("SERVICE_AUTH_UNCONFIGURED");
    }

    @Test
    void returns503WhenServiceTokenTooShort() throws Exception {
        properties.setServiceToken("short-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        interceptor.preHandle(new MockHttpServletRequest(), response, new Object());
        assertThat(response.getStatus()).isEqualTo(503);
    }

    @Test
    void rejectsWrongServiceToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(AgentServiceAuthInterceptor.SERVICE_TOKEN_HEADER, "wrong-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(errorCode(response)).isEqualTo("SERVICE_AUTH_INVALID");
    }

    @Test
    void rejectsMissingUserAuthentication() throws Exception {
        SecurityContextHolder.clearContext();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(AgentServiceAuthInterceptor.SERVICE_TOKEN_HEADER, TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(errorCode(response)).isEqualTo("AUTH_REQUIRED");
    }

    @Test
    void rejectsDisabledAccount() throws Exception {
        when(users.findById(anyLong())).thenReturn(Optional.of(User.builder().id(1L).status(0).build()));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(AgentServiceAuthInterceptor.SERVICE_TOKEN_HEADER, TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(errorCode(response)).isEqualTo("ACCOUNT_DISABLED");
    }

    @Test
    void allowsActiveUserWithValidToken() throws Exception {
        when(users.findById(anyLong())).thenReturn(Optional.of(User.builder().id(1L).status(1).build()));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(AgentServiceAuthInterceptor.SERVICE_TOKEN_HEADER, TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void rejectsOversizedBody() throws Exception {
        when(users.findById(anyLong())).thenReturn(Optional.of(User.builder().id(1L).status(1).build()));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(AgentServiceAuthInterceptor.SERVICE_TOKEN_HEADER, TOKEN);
        request.setContent(new byte[properties.getLimits().getMaxRequestBytes() + 1]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(errorCode(response)).isEqualTo("INVALID_ARGUMENT");
    }

    private String errorCode(MockHttpServletResponse response) throws Exception {
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        return body.path("data").path("errorCode").asText();
    }
}
