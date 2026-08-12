package com.hify.infra.outbound;

import com.hify.common.exception.BizException;
import com.hify.common.exception.CommonError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static com.hify.infra.web.TraceIdFilter.TRACE_ID_KEY;

/**
 * 出站 HTTP 统一收口（deployment.md §5：tool/workflow 禁止自建客户端）。
 * Redirect.NEVER（3xx 原样返回，封死重定向绕过 SSRF，spec 拍板）；连接/读取双超时外化；
 * 响应体按 max-response-bytes 硬截断（UTF-8 多字节字符可能截出替换符，可接受）。
 * 发请求前必过 SsrfValidator——除非调用方经 {@link OutboundOptions} 显式豁免特定内网 host
 * （仅 OpenAPI 工具通道，ArchUnit 守卫）。虚拟线程环境下同步阻塞调用即可。
 */
@Component
public class OutboundHttpClient {

    private static final Logger log = LoggerFactory.getLogger(OutboundHttpClient.class);

    /**
     * 一轮请求内的工具调用序号，由 Agent 侧写入 MDC（spec 决策 6b/6c）。出站层<b>只读不写</b>。
     * 键名在此定义、由生产方 import——禁止两边各写字面量。
     */
    public static final String TOOL_CALL_SEQ_KEY = "toolCallSeq";

    private static final String TRACE_HEADER = "X-Trace-ID";
    private static final String REQUEST_ID_HEADER = "X-Request-ID";
    private static final String TOOL_SEQ_HEADER = "X-Tool-Call-Sequence";

    private final SsrfValidator ssrfValidator;
    private final OutboundProperties props;
    private final HttpClient client;

    public OutboundHttpClient(SsrfValidator ssrfValidator, OutboundProperties props) {
        this.ssrfValidator = ssrfValidator;
        this.props = props;
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(props.getConnectTimeoutMs()))
                .build();
    }

    /**
     * method 由调用方保证在白名单；任何 HTTP 响应都正常返回，只有网络/校验失败才抛。
     * 无差别禁内网 + 全局超时——HTTP 请求节点与内置 HTTP 工具走这条，签名刻意不变。
     */
    public OutboundResponse send(String method, String url, Map<String, String> headers, String body) {
        return send(method, url, headers, body, OutboundOptions.DEFAULTS);
    }

    /** 带按次覆写的入口（内网白名单/读超时）。仅 OpenAPI 工具通道可用，见 {@link OutboundOptions}。 */
    public OutboundResponse send(String method, String url, Map<String, String> headers, String body,
                                 OutboundOptions options) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new BizException(CommonError.PARAM_INVALID, "URL 非法：" + url);
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new BizException(CommonError.PARAM_INVALID, "URL 仅支持 http/https：" + url);
        }
        if (uri.getHost() == null) {
            throw new BizException(CommonError.PARAM_INVALID, "URL 缺少主机名：" + url);
        }
        if (!options.allows(uri.getHost())) {
            ssrfValidator.validate(uri.getHost());   // 未豁免的 host 照旧全量校验
        }

        int readTimeoutMs = options.readTimeoutMs() != null
                ? options.readTimeoutMs() : props.getReadTimeoutMs();
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(readTimeoutMs));
        if ("http".equalsIgnoreCase(scheme)) {
            // 明文目标降 HTTP/1.1：JDK 默认 HTTP_2 在 http:// 上没有 ALPN 可用，只能先发
            // Upgrade: h2c 试探，不支持 h2c 的服务端（uvicorn 等）会记 WARNING 再降级——
            // 每次出站白跑一轮协商且污染对方日志。https 保持默认，ALPN 静默协商无此代价。
            builder.version(HttpClient.Version.HTTP_1_1);
        }
        String traceId = MDC.get(TRACE_ID_KEY);
        String seq = MDC.get(TOOL_CALL_SEQ_KEY);
        // 无请求上下文（定时任务/启动自愈）→ 一个链路头都不发，绝不伪造 ID（契约 §1.1）
        String requestId = (traceId == null || traceId.isBlank()) ? null : outboundRequestId(traceId, seq);
        try {
            if (headers != null) {
                headers.forEach(builder::header);
            }
            if (requestId != null) {
                putIfAbsent(builder, headers, TRACE_HEADER, traceId);
                putIfAbsent(builder, headers, REQUEST_ID_HEADER, requestId);
                if (seq != null) {
                    putIfAbsent(builder, headers, TOOL_SEQ_HEADER, seq);
                }
            }
        } catch (IllegalArgumentException e) {
            // JDK 拒绝受限头（Host/Connection/Content-Length 等）
            throw new BizException(CommonError.PARAM_INVALID, "请求头不允许设置：" + e.getMessage());
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        HttpRequest request = builder.method(method, publisher).build();

        HttpResponse<byte[]> response;
        long startedAt = System.currentTimeMillis();
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            // 跨服务排障的锚点：拿 requestId 去对方日志 grep（契约 §5）。
            // 刻意不记请求体与响应体——外部服务的问答内容可能含敏感信息（对方文档 §14.5）。
            log.info("出站 {} {}{} status={} cost={}ms requestId={}", method, uri.getHost(), uri.getPath(),
                    response.statusCode(), System.currentTimeMillis() - startedAt, requestId);
        } catch (IOException e) {
            // 失败时这一行尤其重要：拿不到响应体就拿不到对方生成的 ID，只能靠我们主动下发的这个
            log.warn("出站失败 {} {}{} cost={}ms requestId={} 原因={}", method, uri.getHost(), uri.getPath(),
                    System.currentTimeMillis() - startedAt, requestId, e.toString());
            throw new BizException(CommonError.DEPENDENCY_UNAVAILABLE, "HTTP 请求失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(CommonError.DEPENDENCY_UNAVAILABLE, "HTTP 请求被中断");
        }
        return new OutboundResponse(response.statusCode(), truncate(response.body()), flatten(response));
    }

    /**
     * 本次出站的链路 ID（契约见 docs/trace-contract-for-external-services.md §2.2）。
     *
     * <p>Agent 工具调用（MDC 有 toolCallSeq）→ {@code <traceId>-<seq>}，与 X-Tool-Call-Sequence 对齐；
     * 非工具调用（workflow HTTP 节点等）→ {@code <traceId>-x<4位十六进制>}，
     * {@code x} 前缀保证与数字序号永不冲突。
     *
     * <p>序号刻意<b>不在本层生成</b>：只有 Agent 循环知道当前是第几次工具调用，
     * 出站层自己造随机值只能做到「可区分」、做不到「可定位」（spec 决策 6b）。
     */
    private static String outboundRequestId(String traceId, String seq) {
        if (seq != null) {
            return traceId + "-" + seq;
        }
        // 下界 0x1000 保证十六进制恒为 4 位（不会因前导零被 toHexString 吃成 3 位）
        return traceId + "-x" + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x1000, 0x10000));
    }

    /** 调用方已显式传了同名头（忽略大小写）就不覆盖——它比我们的自动注入更有意图。 */
    private static void putIfAbsent(HttpRequest.Builder builder, Map<String, String> headers,
                                    String name, String value) {
        if (headers != null && headers.keySet().stream().anyMatch(k -> k.equalsIgnoreCase(name))) {
            return;
        }
        builder.header(name, value);
    }

    private String truncate(byte[] raw) {
        int limit = Math.min(raw.length, props.getMaxResponseBytes());
        return new String(raw, 0, limit, StandardCharsets.UTF_8);
    }

    /** 响应头拍平：键小写（HttpHeaders 本就规整为小写）、多值逗号连接。 */
    private static Map<String, String> flatten(HttpResponse<byte[]> response) {
        Map<String, String> flat = new LinkedHashMap<>();
        response.headers().map().forEach((k, v) -> flat.put(k.toLowerCase(), String.join(",", v)));
        return flat;
    }
}
