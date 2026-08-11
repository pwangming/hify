package com.hify.tool.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * OpenAPI 自定义工具通道的出站配置。见 application.yml 的 hify.tool.openapi。
 *
 * <p>为什么不复用 hify.outbound.http（spec 决策 3）：那一段是 HTTP 请求节点与内置 HTTP 工具
 * 共用的，它们的目标 URL 分别由「任何成员」和「模型」决定，绝不能拿到内网访问能力或超长超时。
 * OpenAPI 工具的 baseUrl 来自 admin 提交的 spec，受信程度与 MCP 地址相同，故单开一段。
 */
@Component
@ConfigurationProperties(prefix = "hify.tool.openapi")
public class OpenApiProperties {

    /**
     * 内网白名单：命中的 host 跳过 SSRF 禁内网校验，仅 OpenAPI 工具出站生效。
     * 精确 host 匹配、忽略大小写（localhost 与 127.0.0.1 是两个条目）。默认空 = 全部禁内网。
     */
    private List<String> allowedPrivateHosts = List.of();

    /**
     * 本通道读超时（毫秒）。默认 15000 与 hify.outbound.http.read-timeout-ms 一致，
     * 即不配置时行为与本轮之前完全相同。接自建 RAG 这类「后端还要调 LLM」的服务时按需放宽，
     * 但别照抄对方文档的 180s——Agent 一轮最多 5 次工具迭代，用户正等着流式输出。
     */
    private int readTimeoutMs = 15000;

    public List<String> getAllowedPrivateHosts() { return allowedPrivateHosts; }
    public void setAllowedPrivateHosts(List<String> allowedPrivateHosts) {
        this.allowedPrivateHosts = allowedPrivateHosts;
    }
    public int getReadTimeoutMs() { return readTimeoutMs; }
    public void setReadTimeoutMs(int readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }
}
