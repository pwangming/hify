package com.hify.workflow.controller;

import com.hify.infra.config.JacksonConfig;
import com.hify.infra.security.ApiKeyAuthenticator;
import com.hify.infra.security.ApiKeyIdentity;
import com.hify.infra.security.CurrentUser;
import com.hify.infra.security.JwtService;
import com.hify.infra.security.RestAccessDeniedHandler;
import com.hify.infra.security.RestAuthenticationEntryPoint;
import com.hify.infra.security.SecurityConfig;
import com.hify.infra.security.SecurityResponseWriter;
import com.hify.workflow.dto.ExternalRunResponse;
import com.hify.workflow.service.ExternalWorkflowService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 对外 API 的端到端协议行为（spec §4.1/§4.2）。
 * 覆盖三条安全断言：不吃 JWT、无 Key 401、响应体不泄露 nodeRuns。
 */
@WebMvcTest(ExternalWorkflowController.class)
@Import({SecurityConfig.class, JwtService.class, SecurityResponseWriter.class,
        RestAuthenticationEntryPoint.class, RestAccessDeniedHandler.class, JacksonConfig.class})
@TestPropertySource(properties = "hify.security.jwt.secret=test-secret-test-secret-test-secret-0123456789")
class ExternalWorkflowControllerTest {

    private static final String APP_KEY = "0123456789abcdef0123456789abcdef";
    private static final String EXTERNAL_ID = "aaaabbbbccccddddeeeeffff00001111";
    private static final String TOKEN = "hfy_validtoken";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private ExternalWorkflowService externalService;

    @MockitoBean
    private ApiKeyAuthenticator apiKeyAuthenticator;

    private void stubValidKey() {
        when(apiKeyAuthenticator.authenticate(eq(APP_KEY), eq(TOKEN))).thenReturn(Optional.of(
                new ApiKeyIdentity(42L, new CurrentUser(7L, "apikey:hfy_valid", CurrentUser.ROLE_MEMBER))));
    }

    @Test
    @DisplayName("触发成功：runId 是 32 位十六进制，响应体不含 nodeRuns")
    void 触发成功且不泄露节点日志() throws Exception {
        stubValidKey();
        when(externalService.run(eq(APP_KEY), any(), any())).thenReturn(sample());

        mockMvc.perform(post("/v1/apps/" + APP_KEY + "/workflows/run")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType("application/json")
                        .content("{\"inputs\":{\"topic\":\"x\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.runId").value(EXTERNAL_ID))
                .andExpect(jsonPath("$.data.elapsedMs").value("1234"))     // Long→string
                // 画布内部结构绝不出现在对外响应里（spec 决策 9）
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("nodeRuns"))));
    }

    @Test
    @DisplayName("无 Authorization → 401，且不进业务")
    void 无凭证401() throws Exception {
        mockMvc.perform(post("/v1/apps/" + APP_KEY + "/workflows/run")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(10002))
                .andExpect(jsonPath("$.message").value("凭证无效"));
    }

    @Test
    @DisplayName("带站内 JWT 调对外 API → 401（对外族不吃 JWT）")
    void 站内JWT调不通对外API() throws Exception {
        String jwt = jwtService.generateToken(new CurrentUser(7L, "bob", CurrentUser.ROLE_ADMIN));

        mockMvc.perform(post("/v1/apps/" + APP_KEY + "/workflows/run")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("凭证无效"));
    }

    @Test
    @DisplayName("查询运行详情")
    void 查询运行详情() throws Exception {
        stubValidKey();
        when(externalService.getRun(APP_KEY, EXTERNAL_ID)).thenReturn(sample());

        mockMvc.perform(get("/v1/apps/" + APP_KEY + "/workflows/runs/" + EXTERNAL_ID)
                        .header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("succeeded"));
    }

    @Test
    @DisplayName("空 body 也能触发（无输入的工作流）")
    void 空body可触发() throws Exception {
        stubValidKey();
        when(externalService.run(eq(APP_KEY), any(), any())).thenReturn(sample());

        mockMvc.perform(post("/v1/apps/" + APP_KEY + "/workflows/run")
                        .header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk());
    }

    private static ExternalRunResponse sample() {
        return new ExternalRunResponse(EXTERNAL_ID, "succeeded", Map.of("text", "ok"), null, 1234L,
                OffsetDateTime.parse("2026-08-13T10:00:00+08:00"));
    }
}
