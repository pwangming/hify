package com.hify.infra.security;

import java.util.Optional;

/**
 * 对外 API 的 App API Key 校验契约——<b>依赖倒置的接口侧</b>。
 *
 * <p>为什么是接口而不是直接调 app 模块：Key 数据在 {@code app} 模块的 {@code app_api_key} 表里，
 * 但 {@code infra} 只允许依赖 {@code common}（code-organization.md 第 1 节），不能 import 任何业务模块。
 * 于是接口定义在这里、实现（{@code com.hify.app.service.AppApiKeyAuthenticator}）放在 app 模块，
 * Spring 运行时注入。方向是 app → infra，在依赖白名单内，Modulith 校验通过。
 *
 * <p>实现方注意：<b>三种失败必须返回同一个 {@link Optional#empty()}，不得区分</b>——
 * appKey 不存在 / token 错 / token 属于别的应用。区分等于给攻击者一个 appKey 枚举探针
 * （spec 2026-08-13-external-api-design.md 决策 11）。
 */
public interface ApiKeyAuthenticator {

    /**
     * 校验 token 是否是 appKey 所指应用的有效 Key。
     *
     * @param appKey   路径里的应用公开标识
     * @param rawToken {@code Authorization: Bearer} 后面的明文 token
     * @return 通过则返回身份，任一环节不通过一律返回 empty
     */
    Optional<ApiKeyIdentity> authenticate(String appKey, String rawToken);
}
