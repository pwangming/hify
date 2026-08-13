package com.hify.infra.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 对外 API 的 API Key 鉴权过滤器（spec 2026-08-13-external-api-design.md §4.1）。
 * 直接驱动过滤器，不起 Spring 上下文——鉴权判定是纯逻辑，不需要 web 环境。
 */
class ApiKeyAuthenticationFilterTest {

    private static final String PATH = "/v1/apps/abc123/workflows/run";

    private final ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
    private final SecurityResponseWriter responseWriter = new SecurityResponseWriter(new ObjectMapper());

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("无 Authorization 头 → 401，且不调用 authenticator")
    void 无认证头返回401() throws Exception {
        MockHttpServletResponse response = doFilter(request(PATH, null), filter(authenticator));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"code\":10002");
        verify(authenticator, never()).authenticate(anyString(), anyString());
    }

    @Test
    @DisplayName("非 Bearer 前缀 → 401")
    void 非Bearer前缀返回401() throws Exception {
        MockHttpServletResponse response = doFilter(request(PATH, "hfy_abc"), filter(authenticator));

        assertThat(response.getStatus()).isEqualTo(401);
        verify(authenticator, never()).authenticate(anyString(), anyString());
    }

    @Test
    @DisplayName("authenticator 返回 empty → 401，message 固定「凭证无效」（三种失败不区分，决策 11）")
    void 校验失败返回401且message统一() throws Exception {
        when(authenticator.authenticate("abc123", "hfy_bad")).thenReturn(Optional.empty());

        MockHttpServletResponse response = doFilter(
                request(PATH, "Bearer hfy_bad"), filter(authenticator));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("凭证无效");
    }

    @Test
    @DisplayName("校验通过 → 上下文里恒为 member 角色，即使创建者是 admin（决策 6）")
    void 通过时角色恒为member() throws Exception {
        CurrentUser adminCreator = new CurrentUser(7L, "apikey:hfy_abcdefgh", CurrentUser.ROLE_ADMIN);
        when(authenticator.authenticate("abc123", "hfy_good"))
                .thenReturn(Optional.of(new ApiKeyIdentity(42L, adminCreator)));

        MockFilterChain chain = new MockFilterChain();
        doFilter(request(PATH, "Bearer hfy_good"), filter(authenticator), chain);

        assertThat(chain.getRequest()).as("校验通过必须放行到下游").isNotNull();
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).isNotNull();
        assertThat(((CurrentUser) auth.getPrincipal()).userId()).isEqualTo(7L);
        assertThat(auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList())
                .as("对外调用永不携带管理员权限")
                .containsExactly("ROLE_MEMBER");
    }

    @Test
    @DisplayName("非 /v1/apps/** 路径不进入本过滤器")
    void 站内路径不经过本过滤器() {
        MockHttpServletRequest request = request("/api/v1/conversation/messages", "Bearer some.jwt.token");

        assertThat(filter(authenticator).shouldNotFilter(request)).isTrue();
    }

    @Test
    @DisplayName("authenticator bean 缺失 → 一律 401，绝不放行（把 permitAll 的口子焊死）")
    void authenticator缺失时拒绝() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = doFilter(
                request(PATH, "Bearer hfy_good"), filter(null), chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).as("没有实现时绝不能放行").isNull();
    }

    // ---- helpers ----

    /** authenticator 为 null 模拟「app 模块没提供实现」。 */
    @SuppressWarnings("unchecked")
    private TestableFilter filter(ApiKeyAuthenticator authenticator) {
        ObjectProvider<ApiKeyAuthenticator> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(authenticator);
        return new TestableFilter(provider, responseWriter);
    }

    private static MockHttpServletRequest request(String uri, String authHeader) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setRequestURI(uri);
        if (authHeader != null) {
            request.addHeader("Authorization", authHeader);
        }
        return request;
    }

    private MockHttpServletResponse doFilter(MockHttpServletRequest request, TestableFilter filter)
            throws Exception {
        return doFilter(request, filter, new MockFilterChain());
    }

    private MockHttpServletResponse doFilter(MockHttpServletRequest request, TestableFilter filter,
                                             MockFilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    /** doFilterInternal / shouldNotFilter 是 protected，同包子类开个测试口子。 */
    private static class TestableFilter extends ApiKeyAuthenticationFilter {
        TestableFilter(ObjectProvider<ApiKeyAuthenticator> provider, SecurityResponseWriter writer) {
            super(provider, writer);
        }

        @Override
        public boolean shouldNotFilter(jakarta.servlet.http.HttpServletRequest request) {
            return super.shouldNotFilter(request);
        }
    }
}
