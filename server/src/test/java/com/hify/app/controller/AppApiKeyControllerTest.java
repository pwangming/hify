package com.hify.app.controller;

import com.hify.app.dto.ApiKeyResponse;
import com.hify.app.service.AppApiKeyService;
import com.hify.infra.config.JacksonConfig;
import com.hify.infra.security.ApiKeyAuthenticator;
import com.hify.infra.security.CurrentUser;
import com.hify.infra.security.JwtService;
import com.hify.infra.security.RestAccessDeniedHandler;
import com.hify.infra.security.RestAuthenticationEntryPoint;
import com.hify.infra.security.SecurityConfig;
import com.hify.infra.security.SecurityResponseWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.OffsetDateTime;
import java.util.List;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AppApiKeyController.class)
@Import({SecurityConfig.class, JwtService.class, SecurityResponseWriter.class,
        RestAuthenticationEntryPoint.class, RestAccessDeniedHandler.class, JacksonConfig.class})
@TestPropertySource(properties = "hify.security.jwt.secret=test-secret-test-secret-test-secret-0123456789")
class AppApiKeyControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private AppApiKeyService apiKeyService;

    /** SecurityConfig 注入它（ObjectProvider），@WebMvcTest 切片里没有 app 的实现，需要补一个空壳。 */
    @MockitoBean
    private ApiKeyAuthenticator apiKeyAuthenticator;

    private String memberToken() {
        return jwtService.generateToken(new CurrentUser(7L, "bob", CurrentUser.ROLE_MEMBER));
    }

    @Test
    void 创建_返回明文token() throws Exception {
        when(apiKeyService.create(eq(10L), any(), any())).thenReturn(new ApiKeyResponse(
                99L, "生产环境", "hfy_abcdefgh", "hfy_abcdefghFULLTOKEN",
                OffsetDateTime.parse("2026-08-13T10:00:00+08:00")));

        mockMvc.perform(post("/api/v1/app/apps/10/api-keys")
                        .header("Authorization", "Bearer " + memberToken())
                        .contentType("application/json")
                        .content("{\"name\":\"生产环境\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value("99"))            // Long→string
                .andExpect(jsonPath("$.data.token").value("hfy_abcdefghFULLTOKEN"));
    }

    @Test
    void 列表_token字段为null_明文不可再次查看() throws Exception {
        when(apiKeyService.list(eq(10L), any())).thenReturn(List.of(listItem()));

        mockMvc.perform(get("/api/v1/app/apps/10/api-keys")
                        .header("Authorization", "Bearer " + memberToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].tokenPrefix").value("hfy_abcdefgh"))
                // api-standards §4：null 字段照常输出，所以断言"存在且为 null"，不是"不存在"
                .andExpect(jsonPath("$.data[0].token").value(nullValue()));
    }

    @Test
    void 创建_名称为空_400() throws Exception {
        mockMvc.perform(post("/api/v1/app/apps/10/api-keys")
                        .header("Authorization", "Bearer " + memberToken())
                        .contentType("application/json")
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001));
    }

    @Test
    void 删除_返回成功() throws Exception {
        mockMvc.perform(delete("/api/v1/app/apps/10/api-keys/99")
                        .header("Authorization", "Bearer " + memberToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void 未登录_401() throws Exception {
        mockMvc.perform(get("/api/v1/app/apps/10/api-keys")).andExpect(status().isUnauthorized());
    }

    /** 列表项：token 恒为 null（明文创建后不可再取）。 */
    private static ApiKeyResponse listItem() {
        return new ApiKeyResponse(99L, "生产环境", "hfy_abcdefgh", null,
                OffsetDateTime.parse("2026-08-13T10:00:00+08:00"));
    }
}
