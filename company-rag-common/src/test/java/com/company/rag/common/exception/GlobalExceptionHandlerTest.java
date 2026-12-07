package com.company.rag.common.exception;

import com.company.rag.common.model.R;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpMethod;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 租户 fail-closed 契约的错误码归一化：缺必需请求头必须是 400，不能落到兜底分支变成 500。
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/session/list");

    private MissingRequestHeaderException missingTenantHeader() {
        MethodParameter parameter = new MethodParameter(
                ReflectionUtils.findMethod(SampleController.class, "list", Long.class), 0);
        return new MissingRequestHeaderException("X-Tenant-Id", parameter);
    }

    @Test
    void missingTenantHeaderShouldReturn400WithHeaderName() {
        R<Void> r = handler.handleMissingRequestHeader(missingTenantHeader(), request);

        assertThat(r.getCode()).isEqualTo(400);
        assertThat(r.getMsg()).contains("X-Tenant-Id");
    }

    @Test
    void illegalArgumentShouldStay400() {
        // 与 requireTenantId() 抛出的分支保持同一错误码，避免不同入口 400/500 不一致
        R<Void> r = handler.handleIllegalArgumentException(
                new IllegalArgumentException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置"), request);

        assertThat(r.getCode()).isEqualTo(400);
        assertThat(r.getMsg()).contains("租户 ID 不能为空");
    }

    @Test
    void unknownPathShouldReturn404Not500() {
        // 未匹配到 Controller 的请求会抛 NoResourceFoundException，
        // 若落到兜底分支会变成 500，掩盖“路径写错”这类客户端问题
        MockHttpServletRequest unknown = new MockHttpServletRequest("GET", "/api/rag/sessions");
        R<Void> r = handler.handleNoResourceFound(
                new NoResourceFoundException(HttpMethod.GET, "api/rag/sessions"), unknown);

        assertThat(r.getCode()).isEqualTo(404);
        assertThat(r.getMsg()).contains("/api/rag/sessions");
    }

    @Test
    void unreadableBodyShouldStay400Not500() {
        // import-canvas 声明 @RequestBody Map，客户端发数组/字符串时 Jackson 抛此异常；
        // 不单列就会落到 RuntimeException 兜底变成 500，把客户端错误记成服务端故障。
        HttpMessageNotReadableException ex = new HttpMessageNotReadableException(
                "Cannot deserialize value of type java.util.LinkedHashMap from Array",
                new MockHttpInputMessage(new byte[0]));
        R<Void> r = handler.handleUnreadableBody(ex, request);

        assertThat(r.getCode()).isEqualTo(400);
        assertThat(r.getMsg()).contains("请求体");
    }

    @Test
    void unexpectedExceptionShouldStay500() {
        // 边界：非请求参数类异常仍必须走兜底 500，不能被新分支吞掉
        R<Void> r = handler.handleException(new IllegalStateException("boom"), request);

        assertThat(r.getCode()).isEqualTo(500);
    }

    static class SampleController {
        public void list(Long tenantId) {
        }
    }
}
