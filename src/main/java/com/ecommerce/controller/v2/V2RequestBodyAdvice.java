package com.ecommerce.controller.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.exception.V2ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

@ControllerAdvice(basePackages = "com.ecommerce.controller.v2")
@RequiredArgsConstructor
public class V2RequestBodyAdvice extends RequestBodyAdviceAdapter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AgentProperties properties;

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    /** 在 JSON 反序列化前按实际字节限流，覆盖 chunked；最多缓冲上限加一个字节。 */
    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter,
                                          Type targetType,
                                          Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        int limit = properties.getLimits().getMaxRequestBytes();
        byte[] body = input.getBody().readNBytes(Math.addExact(limit, 1));
        if (body.length > limit) {
            throw V2ApiException.invalidArgument("请求体超出上限");
        }
        // record 的字段就是 v2 请求白名单；不改变旧路由的 Jackson 兼容行为。
        if (parameter != null && parameter.getParameterType().isRecord()) {
            try {
                var root = JSON.readTree(body);
                if (root == null || !root.isObject()) {
                    throw V2ApiException.invalidArgument("请求体必须是 JSON 对象");
                }
                validateFields(root, JSON.constructType(targetType));
            } catch (JsonProcessingException e) {
                throw V2ApiException.invalidArgument("请求格式不正确");
            }
        }
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(body);
            }

            @Override
            public HttpHeaders getHeaders() {
                return input.getHeaders();
            }
        };
    }

    /** 递归检查嵌套 DTO，Map 内业务结构仍交由对应的 schema 校验器处理。 */
    private void validateFields(JsonNode node, JavaType type) {
        if (node == null || node.isNull()) return;
        Class<?> raw = type.getRawClass();
        if (raw.isRecord()) {
            if (!node.isObject()) throw V2ApiException.invalidArgument("请求字段必须是 JSON 对象");
            var fields = raw.getRecordComponents();
            Set<String> allowed = Arrays.stream(fields).map(java.lang.reflect.RecordComponent::getName)
                    .collect(Collectors.toSet());
            var keys = node.fieldNames();
            while (keys.hasNext()) {
                if (!allowed.contains(keys.next())) throw V2ApiException.invalidArgument("请求体含未定义字段");
            }
            for (var field : fields) {
                validateFields(node.get(field.getName()), JSON.constructType(field.getGenericType()));
            }
        } else if (type.isCollectionLikeType()) {
            if (!node.isArray()) throw V2ApiException.invalidArgument("请求字段必须是数组");
            for (JsonNode entry : node) validateFields(entry, type.getContentType());
        } else if ((raw == String.class || raw == java.util.UUID.class || raw.isEnum()) && !node.isTextual()
                || (raw == Integer.class || raw == Long.class || raw == int.class || raw == long.class) && !node.isIntegralNumber()
                || (raw == Boolean.class || raw == boolean.class) && !node.isBoolean()) {
            throw V2ApiException.invalidArgument("请求字段类型不正确，禁止隐式类型转换");
        }
    }
}
