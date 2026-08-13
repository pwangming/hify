package com.hify.app.service;

import com.hify.infra.security.ApiKeyAuthenticator;
import com.hify.infra.security.ApiKeyIdentity;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * {@link ApiKeyAuthenticator} 在 app 模块的实现——依赖倒置的实现侧。
 *
 * <p>接口定义在 {@code infra}（安全管道需要它），数据在 {@code app}（{@code app_api_key} 表）。
 * 由于 {@code infra} 不能依赖任何业务模块（code-organization.md 第 1 节），只能反过来：
 * app 实现 infra 的接口，Spring 运行时注入。依赖方向 app → infra 在白名单内。
 *
 * <p>本类刻意只有一行转调、不含判定逻辑——判定属业务，归 {@link AppApiKeyService}。
 */
@Component
public class AppApiKeyAuthenticator implements ApiKeyAuthenticator {

    private final AppApiKeyService apiKeyService;

    public AppApiKeyAuthenticator(AppApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    @Override
    public Optional<ApiKeyIdentity> authenticate(String appKey, String rawToken) {
        return apiKeyService.verify(appKey, rawToken);
    }
}
