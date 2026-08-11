package com.hify.infra.web;

import io.micrometer.context.ContextRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * reactive 链路上的 traceId 传播（2026-08-11 spec §3.1）。
 *
 * <p>背景：流式对话中途出错时 {@code ConversationController.toErrorSse} 会读 MDC 取 traceId 给前端，
 * 但它跑在 reactive 线程上——没有自动上下文传播时读到的是 null，用户报障时拿不到 ID。
 *
 * <p>本类<b>自己开关全局钩子</b>（而不依赖 TracePropagationConfig 被 Spring 加载），
 * 为的是能在同一个类里做正反两向验证；{@code @AfterAll} 必须关干净，否则污染同 JVM 的其它测试。
 */
class TraceIdPropagationTest {

    private static final String TRACE = "abc1234567890def";

    @BeforeAll
    static void enable() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(new TraceIdAccessor());
        Hooks.enableAutomaticContextPropagation();
    }

    @AfterAll
    static void disable() {
        Hooks.disableAutomaticContextPropagation();
        ContextRegistry.getInstance().removeThreadLocalAccessor(TraceIdFilter.TRACE_ID_KEY);
        MDC.clear();
    }

    @Test
    void boundedElastic上能读到traceId() {
        MDC.put(TraceIdFilter.TRACE_ID_KEY, TRACE);
        AtomicReference<String> seen = new AtomicReference<>("<未执行>");
        Mono.fromCallable(() -> {
                    seen.set(MDC.get(TraceIdFilter.TRACE_ID_KEY));
                    return "ok";
                })
                .subscribeOn(Schedulers.boundedElastic())
                .block();
        assertThat(seen.get()).isEqualTo(TRACE);
        MDC.clear();
    }

    @Test
    void 流中途出错时onErrorResume能读到traceId() {   // 正是 toErrorSse 所处的位置
        MDC.put(TraceIdFilter.TRACE_ID_KEY, TRACE);
        AtomicReference<String> seen = new AtomicReference<>("<未执行>");
        Flux.concat(
                        Flux.just("delta"),
                        Mono.<String>fromCallable(() -> { throw new IllegalStateException("boom"); })
                                .subscribeOn(Schedulers.boundedElastic()))
                .onErrorResume(e -> {
                    seen.set(MDC.get(TraceIdFilter.TRACE_ID_KEY));
                    return Flux.empty();
                })
                .blockLast();
        assertThat(seen.get()).isEqualTo(TRACE);
        MDC.clear();
    }

    @Test
    void 传播不串味_请求结束清理后其它线程读不到() {
        MDC.put(TraceIdFilter.TRACE_ID_KEY, TRACE);
        MDC.clear();
        AtomicReference<String> seen = new AtomicReference<>("<未执行>");
        Mono.fromCallable(() -> {
                    seen.set(String.valueOf(MDC.get(TraceIdFilter.TRACE_ID_KEY)));
                    return "ok";
                })
                .subscribeOn(Schedulers.boundedElastic())
                .block();
        assertThat(seen.get()).isEqualTo("null");
    }
}
