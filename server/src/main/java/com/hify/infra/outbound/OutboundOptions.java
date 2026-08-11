package com.hify.infra.outbound;

import java.util.Set;

/**
 * 出站请求的按次覆写项。字段为 null/空 = 沿用 {@link OutboundProperties} 的全局值。
 *
 * <p><b>allowedPrivateHosts 是数据不是开关</b>（spec 决策 5）：传的是「豁免哪些 host」的集合，
 * 而不是 boolean skipSsrf——前者可审计、可回答「到底放行了谁」，后者只要有人写个 true 就全线失守。
 * 命中白名单<b>只豁免禁内网这一条</b>；Redirect.NEVER、scheme 校验、响应体截断一律不豁免。
 *
 * <p>谁能用：仅 OpenAPI 自定义工具通道（URL 来自 admin 提交的 spec，受信）。
 * HTTP 请求节点（任何成员可填 URL）与内置 HTTP 工具（URL 由模型决定，提示注入可操纵）
 * 维持无差别禁内网——由 {@code LayerRulesTest} 的 ArchUnit 规则强制。
 */
public record OutboundOptions(Set<String> allowedPrivateHosts, Integer readTimeoutMs) {

    /** 四参 send 用的缺省值：不豁免任何 host、超时走全局配置。 */
    public static final OutboundOptions DEFAULTS = new OutboundOptions(Set.of(), null);

    public OutboundOptions {
        allowedPrivateHosts = allowedPrivateHosts == null ? Set.of() : Set.copyOf(allowedPrivateHosts);
    }

    /** 精确匹配、忽略大小写（localhost 与 127.0.0.1 是两个条目，与 MCP 白名单同口径）。 */
    boolean allows(String host) {
        return allowedPrivateHosts.stream().anyMatch(h -> h.equalsIgnoreCase(host));
    }
}
