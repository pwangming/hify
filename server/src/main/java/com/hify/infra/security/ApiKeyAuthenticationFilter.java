package com.hify.infra.security;

import com.hify.common.exception.CommonError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * 对外 API（{@code /v1/apps/{appKey}/**}）的 App API Key 验票员——路由三族第三族的守门人。
 *
 * <p><b>与 {@link JwtAuthenticationFilter} 严格按路径互斥</b>，这不是风格问题而是正确性问题：
 * API Key 也以 {@code "Bearer "} 开头，JWT 过滤器见到就会当令牌解析、失败后直接写 401 终止链。
 * 两者若同时作用于 {@code /v1/apps/**}，无论谁先谁后，对外 API 都调不通。因此
 * 本过滤器 {@code shouldNotFilter} 排除非对外路径，JWT 过滤器排除对外路径，两边各管一段。
 *
 * <p><b>失败一律 401 + 固定 message「凭证无效」</b>：appKey 不存在 / token 错 / token 属于别的应用
 * 三种情况的响应完全一致，不给攻击者枚举 appKey 的探针（spec 决策 11）。
 *
 * <p><b>{@link ApiKeyAuthenticator} 缺失时拒绝而非放行</b>：安全配置对本前缀是 {@code permitAll}
 * （Spring Security 层不认识 API Key，鉴权全在本过滤器做），所以「没有实现」必须收敛成 401，
 * 否则就退化成一扇没人看的门——这正是本轮之前 {@code /v1/apps/**} 的状态。
 *
 * <p>本类<b>不加 {@code @Component}</b>：由 {@link SecurityConfig} 手动 new 进安全过滤链，
 * 理由同 {@link JwtAuthenticationFilter}（否则会被额外注册到主 Servlet 链上重复执行）。
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    /** 对外族前缀，与 api-standards.md 第 1 节、nginx 的 {@code location /v1/} 一致。 */
    static final String EXTERNAL_PREFIX = "/v1/apps/";

    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String INVALID_CREDENTIAL = "凭证无效";

    private final ObjectProvider<ApiKeyAuthenticator> authenticatorProvider;
    private final SecurityResponseWriter responseWriter;

    public ApiKeyAuthenticationFilter(ObjectProvider<ApiKeyAuthenticator> authenticatorProvider,
                                      SecurityResponseWriter responseWriter) {
        this.authenticatorProvider = authenticatorProvider;
        this.responseWriter = responseWriter;
    }

    /** 只管对外族；站内 {@code /api/v1/**} 交给 {@link JwtAuthenticationFilter}。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(EXTERNAL_PREFIX);
    }

    /**
     * 允许在 ASYNC 分派时重跑（默认 true=跳过，会导致后续授权决策找不到安全上下文而 403）。
     * 与 {@link JwtAuthenticationFilter} 同款处理，那个坑已经踩过一次。
     */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String appKey = extractAppKey(request.getRequestURI());
        String header = request.getHeader(AUTH_HEADER);
        if (appKey == null || !StringUtils.hasText(header) || !header.startsWith(BEARER_PREFIX)) {
            reject(response);
            return;
        }

        ApiKeyAuthenticator authenticator = authenticatorProvider.getIfAvailable();
        if (authenticator == null) {
            reject(response);
            return;
        }

        Optional<ApiKeyIdentity> identity =
                authenticator.authenticate(appKey, header.substring(BEARER_PREFIX.length()));
        if (identity.isEmpty()) {
            reject(response);
            return;
        }

        // 角色在这里写死 member，不信实现方传回来的值——安全约束值得两侧各强制一次（spec 决策 6）。
        CurrentUser user = identity.get().user();
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                new CurrentUser(user.userId(), user.username(), CurrentUser.ROLE_MEMBER), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + CurrentUser.ROLE_MEMBER.toUpperCase())));
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        filterChain.doFilter(request, response);
    }

    /** 从 {@code /v1/apps/{appKey}/...} 取第 3 段；取不到或为空返回 null。 */
    private static String extractAppKey(String uri) {
        String[] segments = uri.split("/");   // ["", "v1", "apps", "{appKey}", ...]
        if (segments.length < 4 || !StringUtils.hasText(segments[3])) {
            return null;
        }
        return segments[3];
    }

    private void reject(HttpServletResponse response) throws IOException {
        SecurityContextHolder.clearContext();
        responseWriter.write(response, CommonError.UNAUTHORIZED, INVALID_CREDENTIAL);
    }
}
