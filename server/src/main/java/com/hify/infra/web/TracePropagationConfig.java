package com.hify.infra.web;

import io.micrometer.context.ContextRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Hooks;

/**
 * 开启 Reactor 自动上下文传播，把日志 MDC 的 traceId 带过 reactive 线程边界
 * （2026-08-11 spec §3.1：修流式对话中途出错时前端拿到 traceId=null 的 bug）。
 *
 * <p>这是<b>全局钩子</b>，影响本进程内所有 Reactor 链路（SSE 聊天、Agent 流式、
 * Spring AI 的流式调用）。放在 infra 而非某个业务模块，因为它是进程级基建、与具体业务无关。
 *
 * <p>依赖 {@code io.micrometer:context-propagation}——已由 Spring Boot 传递引入，无需显式声明。
 */
@Configuration
public class TracePropagationConfig {

    @PostConstruct
    void enableContextPropagation() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(new TraceIdAccessor());
        Hooks.enableAutomaticContextPropagation();
    }
}
