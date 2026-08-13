package com.hify.infra.security;

/**
 * API Key 校验通过后的身份（跨 infra↔app 的返回载体）。
 *
 * @param appId 该 Key 所属应用的内部 id，供下游业务定位应用
 * @param user  合成的当前用户——{@code userId} 是 Key 的<b>创建者</b>（配额与用量记他名下），
 *              {@code username} 形如 {@code apikey:hfy_xxxxxxxx} 供日志定位到具体哪把 Key。
 *              <b>role 一律 member</b>：对外调用永远不该携带管理员权限，即使创建者是 admin
 *              （spec 2026-08-13-external-api-design.md 决策 6；过滤器侧还会再强制一次）。
 */
public record ApiKeyIdentity(Long appId, CurrentUser user) {
}
