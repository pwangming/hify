package com.hify.infra.outbound;

import com.hify.common.exception.BizException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class OutboundHttpClientTest {

    private static HttpServer server;
    private static String base;
    private static OutboundHttpClient client;

    @BeforeAll
    static void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> respond(ex, 200, "{\"weather\":\"晴\"}"));
        server.createContext("/missing", ex -> respond(ex, 404, "not found"));
        server.createContext("/redirect", ex -> {
            ex.getResponseHeaders().add("Location", "http://127.0.0.1/target");
            respond(ex, 302, "");
        });
        server.createContext("/big", ex -> respond(ex, 200, "x".repeat(1000)));
        server.createContext("/slow", ex -> {
            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
            respond(ex, 200, "late");
        });
        server.createContext("/headers", ex -> respond(ex, 200,
                "trace=" + ex.getRequestHeaders().getFirst("X-Trace-ID")
                        + ";rid=" + ex.getRequestHeaders().getFirst("X-Request-ID")
                        + ";seq=" + ex.getRequestHeaders().getFirst("X-Tool-Call-Sequence")));
        server.createContext("/protocol", ex -> respond(ex, 200,
                "upgrade=" + ex.getRequestHeaders().getFirst("Upgrade")
                        + ";connection=" + ex.getRequestHeaders().getFirst("Connection")));
        server.createContext("/echo", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(ex, 200, ex.getRequestMethod() + ":" + reqBody);
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        OutboundProperties props = new OutboundProperties();
        props.setReadTimeoutMs(1000);       // /slow 睡 3s 必超时
        props.setMaxResponseBytes(100);     // /big 返回 1000 字节必截断
        client = new OutboundHttpClient(mock(SsrfValidator.class), props);
    }

    @AfterAll
    static void stopStub() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    void GET成功_status与body如实返回() {
        OutboundResponse resp = client.send("GET", base + "/ok", Map.of(), null);
        assertEquals(200, resp.status());
        assertEquals("{\"weather\":\"晴\"}", resp.body());
    }

    /**
     * 明文 http 目标不得携带 h2c 升级探测头。JDK 默认 HTTP_2，对 http:// 无法 ALPN 协商，
     * 只能先发 {@code Upgrade: h2c} 试探——对面（uvicorn 等）不支持时会记一条 WARNING 再降级，
     * 每次出站都白跑一轮且污染对方日志（2026-08-12 与外部 RAG 联调实测）。
     */
    @Test
    void 明文http出站不发h2c升级探测头() {
        OutboundResponse resp = client.send("GET", base + "/protocol", Map.of(), null);
        assertEquals(200, resp.status());
        assertEquals("upgrade=null;connection=null", resp.body());
    }

    @Test
    void 四百四_不抛异常_原样输出() {
        OutboundResponse resp = client.send("GET", base + "/missing", Map.of(), null);
        assertEquals(404, resp.status());
        assertEquals("not found", resp.body());
    }

    @Test
    void 三零二_不跟随_原样输出Location() {
        OutboundResponse resp = client.send("GET", base + "/redirect", Map.of(), null);
        assertEquals(302, resp.status());
        assertEquals("http://127.0.0.1/target", resp.headers().get("location"));
    }

    @Test
    void 响应超上限_截断到maxResponseBytes() {
        OutboundResponse resp = client.send("GET", base + "/big", Map.of(), null);
        assertEquals(100, resp.body().length());
    }

    @Test
    void 读超时_抛Biz依赖不可用() {
        BizException ex = assertThrows(BizException.class,
                () -> client.send("GET", base + "/slow", Map.of(), null));
        assertEquals(10008, ex.errorCode().code());
    }

    @Test
    void POST带body_如实发出() {
        OutboundResponse resp = client.send("POST", base + "/echo", Map.of(), "{\"a\":1}");
        assertEquals("POST:{\"a\":1}", resp.body());
    }

    @Test
    void scheme非http_拒绝() {
        BizException ex = assertThrows(BizException.class,
                () -> client.send("GET", "ftp://example.com/x", Map.of(), null));
        assertEquals(10001, ex.errorCode().code());
    }

    @Test
    void 受限头_拒绝并转Biz() {   // JDK HttpClient 禁止设置 Host 等受限头
        BizException ex = assertThrows(BizException.class,
                () -> client.send("GET", base + "/ok", Map.of("Host", "fake.com"), null));
        assertEquals(10001, ex.errorCode().code());
        assertTrue(ex.getMessage().contains("Host"));
    }

    // ---- 内网白名单（OpenAPI 工具通道专用，spec 决策 3/4/5）----

    /** 真 SsrfValidator：127.0.0.1 是回环，必被拒——用它当靶子验证白名单是否真的放行。 */
    private static OutboundHttpClient realSsrfClient() {
        OutboundProperties props = new OutboundProperties();
        props.setReadTimeoutMs(1000);
        props.setMaxResponseBytes(100);
        return new OutboundHttpClient(new SsrfValidator(), props);
    }

    @Test
    void 四参send_内网地址仍被拒_回归防线未破() {
        BizException ex = assertThrows(BizException.class,
                () -> realSsrfClient().send("GET", base + "/ok", Map.of(), null));
        assertEquals(10001, ex.errorCode().code());
    }

    @Test
    void 五参send_host命中白名单_放行() {
        OutboundResponse resp = realSsrfClient().send("GET", base + "/ok", Map.of(), null,
                new OutboundOptions(Set.of("127.0.0.1"), null));
        assertEquals(200, resp.status());
        assertEquals("{\"weather\":\"晴\"}", resp.body());
    }

    @Test
    void 五参send_host未命中白名单_仍被拒() {
        BizException ex = assertThrows(BizException.class,
                () -> realSsrfClient().send("GET", base + "/ok", Map.of(), null,
                        new OutboundOptions(Set.of("host.docker.internal"), null)));
        assertEquals(10001, ex.errorCode().code());
    }

    @Test
    void 五参send_读超时可按次放宽() {   // 全局 1000ms 会超时，覆写 5000ms 后 /slow(3s) 应成功
        OutboundResponse resp = client.send("GET", base + "/slow", Map.of(), null,
                new OutboundOptions(Set.of(), 5000));
        assertEquals(200, resp.status());
        assertEquals("late", resp.body());
    }

    // ---- 出站链路头（2026-08-11 spec §3.2 + docs/trace-contract-for-external-services.md §1）----

    private static final String TRACE = "abc1234567890def";

    @Test
    void 工具调用_三个头齐全且RequestId为trace加seq() {
        MDC.put("traceId", TRACE);
        MDC.put(OutboundHttpClient.TOOL_CALL_SEQ_KEY, "2");
        try {
            OutboundResponse resp = client.send("GET", base + "/headers", Map.of(), null);
            assertEquals("trace=" + TRACE + ";rid=" + TRACE + "-2;seq=2", resp.body());
        } finally {
            MDC.clear();
        }
    }

    @Test
    void 非工具调用_无seq头且RequestId后缀为x开头() {   // workflow HTTP 节点走这条
        MDC.put("traceId", TRACE);
        try {
            OutboundResponse resp = client.send("GET", base + "/headers", Map.of(), null);
            assertTrue(resp.body().startsWith("trace=" + TRACE + ";rid=" + TRACE + "-x"), resp.body());
            assertTrue(resp.body().endsWith(";seq=null"), resp.body());
            // 后缀恒为 x + 4 位十六进制，故总长固定
            assertEquals(("trace=" + TRACE + ";rid=" + TRACE + "-xffff;seq=null").length(),
                    resp.body().length(), resp.body());
        } finally {
            MDC.clear();
        }
    }

    @Test
    void 无请求上下文_一个头都不发_不伪造ID() {   // 定时任务、启动自愈
        MDC.clear();
        OutboundResponse resp = client.send("GET", base + "/headers", Map.of(), null);
        assertEquals("trace=null;rid=null;seq=null", resp.body());
    }

    @Test
    void 调用方自传同名头时不被覆盖() {
        MDC.put("traceId", TRACE);
        MDC.put(OutboundHttpClient.TOOL_CALL_SEQ_KEY, "2");
        try {
            OutboundResponse resp = client.send("GET", base + "/headers",
                    Map.of("X-Request-ID", "caller-supplied"), null);
            assertTrue(resp.body().contains(";rid=caller-supplied;"), resp.body());
        } finally {
            MDC.clear();
        }
    }
}
