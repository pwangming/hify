package com.hify.infra.security;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Spring Security 总装配（infra 安全管道）。把 JWT 过滤器、认证入口、权限处理器接成一条
 * 无状态的 SecurityFilterChain，并落地 api-standards.md 第 1 节的路由三族鉴权规则。
 *
 * <p>关键决策：
 * <ul>
 *   <li><b>无状态（STATELESS）</b>：不创建/依赖 HttpSession，身份完全由每个请求自带的 JWT 证明，
 *       契合前后端分离 + 可水平扩容（scaling-path.md：副本间不共享 session）。</li>
 *   <li><b>关 CSRF / formLogin / httpBasic</b>：纯 Token 化 REST API，用不到表单登录与浏览器
 *       会话级 CSRF 防护。</li>
 *   <li><b>放行清单</b>：健康检查、actuator 探活、（identity 模块后续落地的）登录接口、对外 API
 *       （{@code /v1/apps/**} 由后续 App Key 过滤器自行鉴权，不套 JWT）。</li>
 *   <li><b>admin 路由要 ADMIN 角色</b>：{@code hasRole("ADMIN")} 对应过滤器里写入的
 *       {@code ROLE_ADMIN} 权限。</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(JwtProperties.class)
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtService jwtService,
            SecurityResponseWriter responseWriter,
            RestAuthenticationEntryPoint authenticationEntryPoint,
            RestAccessDeniedHandler accessDeniedHandler,
            ObjectProvider<ApiKeyAuthenticator> apiKeyAuthenticatorProvider) throws Exception {

        http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/health").permitAll()
                        .requestMatchers("/actuator/**").permitAll()
                        // 学习参考模块 demo（非业务，见 code-organization.md 第 1 节）：刻意免登录，
                        // 方便新人直接 curl 跑通标准 CRUD 链路，无需先取 token。
                        .requestMatchers("/api/v1/demo-items/**").permitAll()
                        // identity 模块落地登录接口后即生效；现在先放行，避免将来改安全配置
                        .requestMatchers("/api/v1/identity/login").permitAll()
                        // 对外 API：身份由 App API Key 证明，不套 JWT。这里的 permitAll 只是让
                        // Spring Security 的授权决策放行——真正的鉴权在 ApiKeyAuthenticationFilter 里做，
                        // 校验不过直接 401 终止，根本到不了这一步（2026-08-13 落地）。
                        .requestMatchers("/v1/apps/**").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                // 两个验票员按路径互斥（各自 shouldNotFilter），先后顺序不影响正确性，
                // 这里按「对外族在前」排列只为阅读顺序与路由三族表一致。
                .addFilterBefore(new ApiKeyAuthenticationFilter(apiKeyAuthenticatorProvider, responseWriter),
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new JwtAuthenticationFilter(jwtService, responseWriter),
                        UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler));

        return http.build();
    }

    /**
     * 密码哈希器。安全技术组件归 infra（code-organization.md：业务模块只注入 infra 的技术组件）。
     * identity 的 AuthService / AdminBootstrapRunner 注入它做 BCrypt 加密与校验。
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
