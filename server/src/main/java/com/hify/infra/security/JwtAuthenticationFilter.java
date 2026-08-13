package com.hify.infra.security;

import com.hify.common.exception.BizException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * JWT 验票过滤器——安检流水线上的验票员。每个请求过一次（{@link OncePerRequestFilter}）。
 *
 * <p>三种走向：
 * <ol>
 *   <li><b>没带 Bearer 令牌</b>：不在这里拦截，直接放行到后续授权决策——放行路由（如
 *       {@code /api/v1/health}）正常通过，受保护路由则由 EntryPoint 统一返回 401。
 *       这样"未认证"的判定只在一处（EntryPoint），过滤器不重复造 401。</li>
 *   <li><b>令牌有效</b>：解析出 {@link CurrentUser} 放进安全上下文，并带上角色权限
 *       （{@code admin} → {@code ROLE_ADMIN}），供后续 {@code hasRole} 决策。</li>
 *   <li><b>令牌无效/过期</b>：带了票但票是坏的，立即写 401 信封（区分 10002/10003）并终止链，
 *       不再往下走。</li>
 * </ol>
 *
 * <p>本类<b>不加 {@code @Component}</b>：由 {@link SecurityConfig} 手动 new 进安全过滤链。
 * 若标注 @Component，Spring Boot 会把它额外注册到主 Servlet 过滤链上，导致对所有请求重复执行。
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final SecurityResponseWriter responseWriter;

    public JwtAuthenticationFilter(JwtService jwtService, SecurityResponseWriter responseWriter) {
        this.jwtService = jwtService;
        this.responseWriter = responseWriter;
    }

    /**
     * 对外族 {@code /v1/apps/**} 由 {@link ApiKeyAuthenticationFilter} 独占，本过滤器必须让路。
     *
     * <p>⚠️ 不加这个会静默炸掉整条对外链路：App API Key 同样以 {@code "Bearer "} 开头，
     * 本过滤器会把它当 JWT 解析，失败后走上面第三种走向——直接写 401 并终止链。
     * 于是无论 ApiKey 过滤器排在前还是后，对外请求都调不通，且报错是「凭证无效/已过期」，
     * 极难联想到是 JWT 过滤器干的。
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith(ApiKeyAuthenticationFilter.EXTERNAL_PREFIX);
    }

    /**
     * 允许在 ASYNC 分派（如 SSE/Flux 回写完成时的异步分派）时重新运行此过滤器。
     * 默认值为 true（跳过），会导致 AuthorizationFilter 在 ASYNC 分派时找不到安全上下文而 403。
     * 覆盖为 false 后，ASYNC 分派仍携带原始请求（含 Authorization 头），JWT 可正常二次验证。
     */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(AUTH_HEADER);
        if (!StringUtils.hasText(header) || !header.startsWith(BEARER_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = header.substring(BEARER_PREFIX.length());
        try {
            CurrentUser user = jwtService.parseToken(token);
            UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                    user, null,
                    List.of(new SimpleGrantedAuthority("ROLE_" + user.role().toUpperCase())));
            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            filterChain.doFilter(request, response);
        } catch (BizException ex) {
            SecurityContextHolder.clearContext();
            responseWriter.write(response, ex.errorCode(), ex.getMessage());
        }
    }
}
