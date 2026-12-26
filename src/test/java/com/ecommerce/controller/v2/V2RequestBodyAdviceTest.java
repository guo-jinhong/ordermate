package com.ecommerce.controller.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.exception.V2ApiException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.core.MethodParameter;
import com.ecommerce.dto.v2.RunDtos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class V2RequestBodyAdviceTest {
    private V2RequestBodyAdvice advice(int maxBytes) {
        AgentProperties properties = new AgentProperties();
        properties.getLimits().setMaxRequestBytes(maxBytes);
        return new V2RequestBodyAdvice(properties);
    }

    @Test
    void rejectsOversizedBodyWithoutContentLength() {
        var input = new MockHttpInputMessage("x".repeat(65).getBytes(StandardCharsets.UTF_8));
        assertThat(input.getHeaders().getContentLength()).isEqualTo(-1);
        assertThatThrownBy(() -> advice(64).beforeBodyRead(input, null, null, null))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void countsActualBytesEvenWhenDeclaredLengthIsSmall() {
        var input = new MockHttpInputMessage("中".repeat(22).getBytes(StandardCharsets.UTF_8));
        input.getHeaders().setContentLength(1);
        assertThatThrownBy(() -> advice(64).beforeBodyRead(input, null, null, null))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void keepsExactLimitBodyReadableByJsonConverter() throws Exception {
        byte[] body = "x".repeat(64).getBytes(StandardCharsets.UTF_8);
        var input = new MockHttpInputMessage(body);
        var bounded = advice(64).beforeBodyRead(input, null, null, null);
        assertThat(bounded.getBody().readAllBytes()).isEqualTo(body);
    }

    @Test
    void rejectsUndeclaredRequestFieldsInsteadOfSilentlyIgnoringThem() throws Exception {
        var method = V2RequestBodyAdviceTest.class.getDeclaredMethod("runBody", RunDtos.StartRequest.class);
        var parameter = new MethodParameter(method, 0);
        var input = new MockHttpInputMessage("{\"text\":\"test\",\"userId\":2}".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> advice(256).beforeBodyRead(input, parameter, RunDtos.StartRequest.class, null))
                .isInstanceOf(V2ApiException.class);
    }

    private void runBody(RunDtos.StartRequest request) { }

    @Test
    void planItemsRejectUndeclaredPrices() throws Exception {
        var parameter = new MethodParameter(V2RequestBodyAdviceTest.class.getDeclaredMethod("planBody",
                com.ecommerce.dto.v2.PlanDtos.CreateRequest.class), 0);
        var input = new MockHttpInputMessage("{\"items\":[{\"productId\":1,\"unitPrice\":\"0.01\"}]}"
                .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> advice(256).beforeBodyRead(input, parameter,
                com.ecommerce.dto.v2.PlanDtos.CreateRequest.class, null)).isInstanceOf(V2ApiException.class);
    }

    private void planBody(com.ecommerce.dto.v2.PlanDtos.CreateRequest request) { }
}
