package com.hify.infra.actuator;

import com.hify.support.PgIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Prometheus 指标端点守卫（2026-08-12 监控地基 P0，
 * spec {@code docs/superpowers/specs/2026-08-12-monitoring-p0-design.md} §8.1）。
 *
 * <p>不是在测 Micrometer 能不能工作——那是框架的事。这里守的是三件会被后人无意改坏的事：
 * <ol>
 *   <li><b>端点还在</b>：有人收窄 {@code management.endpoints.web.exposure} 时立刻红，
 *       而不是等到某天想看图才发现 Prometheus 已经抓不到东西了；</li>
 *   <li><b>百分位真的配上了</b>：只断言指标名会漏掉「指标在、但只有 count/sum 没有 quantile」
 *       这种半生效状态——它的表现是看板上 P95 画不出线，却不报任何错；</li>
 *   <li><b>没把危险端点顺手开出去</b>：{@code /actuator/**} 在 SecurityConfig 里是
 *       {@code permitAll()}，开出去的端点<b>都是无鉴权的</b>。</li>
 * </ol>
 *
 * <p>为什么要连真库（继承 {@link PgIntegrationTest}）：HikariCP 的指标是连接池真正建立时才注册的。
 * 不连库就断言不到 {@code hikaricp_connections_pending}——而它恰恰是本轮最重要的那个指标
 * （饱和度，四条告警里唯一能「提前」预警的一条）。
 *
 * <p><b>为什么必须加 {@code @AutoConfigureObservability}</b>（2026-08-12 探针实测）：
 * Spring Boot 在 {@code @SpringBootTest} 下会<b>主动禁用所有 metrics export</b>
 * （防止跑测试时往真实监控系统打数据），此时容器里只有一个 {@code SimpleMeterRegistry}，
 * {@code PrometheusScrapeEndpoint} 压根不会被创建，端点返回 404。
 * <b>这是测试环境的有意行为，不代表生产配置有问题</b>——排查时别去改 application.yml。
 */
@AutoConfigureMockMvc
@AutoConfigureObservability
class PrometheusEndpointTest extends PgIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("/actuator/prometheus 可达，且含饱和度、错误日志与 JVM 三类核心指标")
    void 端点可达且含核心指标() throws Exception {
        String body = scrape();

        // 饱和度——四条告警里唯一能「提前」预警的那条建在它上面
        assertThat(body).contains("hikaricp_connections_pending");
        // 错误日志直接变成可告警的指标
        assertThat(body).contains("logback_events_total");
        // JVM 健康（都是绑定即注册的 gauge，与运行时序无关）
        assertThat(body).contains("jvm_memory_used_bytes");
        assertThat(body).contains("jvm_threads_live_threads");

        // 这里**故意不断言** jvm_gc_pause_seconds：它是 Micrometer 收到第一次 GC 通知才惰性注册的
        // Timer，上下文刚起、还没发生过 GC 时就不存在。2026-08-12 实测：单跑本类时绿（启动 16 秒
        // 里发生过 GC），全量 mvn verify 时红。断它就是给自己埋一颗 flaky——而本类要守的是
        // 「exposure 配置没被改坏」，跟 GC 有没有发生过无关。GC 指标本身照常导出，看板 panel ⑥ 用它。
    }

    @Test
    @DisplayName("HTTP 请求指标带 quantile 标签（证明 percentiles 配置生效，而非只有 count/sum）")
    void 请求指标带百分位() throws Exception {
        // 先打一个请求，让 http.server.requests 这个 meter 真的产生数据；否则指标压根不存在
        mockMvc.perform(get("/actuator/health"));

        String body = scrape();
        assertThat(body).contains("http_server_requests_seconds");
        assertThat(body).contains("quantile=\"0.95\"");
    }

    @Test
    @DisplayName("危险端点没有被顺手开出去（env/configprops 泄露配置，heapdump 可拖内存快照）")
    void 危险端点未暴露() throws Exception {
        mockMvc.perform(get("/actuator/env")).andExpect(status().isNotFound());
        mockMvc.perform(get("/actuator/configprops")).andExpect(status().isNotFound());
        mockMvc.perform(get("/actuator/heapdump")).andExpect(status().isNotFound());
    }

    private String scrape() throws Exception {
        MvcResult result = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn();
        return result.getResponse().getContentAsString();
    }
}
