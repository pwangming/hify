package com.hify.infra.web;

import io.micrometer.context.ThreadLocalAccessor;
import org.slf4j.MDC;

/**
 * 让 Reactor 的自动上下文传播认识日志 MDC 里的 traceId（2026-08-11 spec 决策 1）。
 *
 * <p>解决的问题：{@code Schedulers.boundedElastic()} 等 reactive 线程上 MDC 是空的，
 * 导致流式对话中途出错时 {@code ConversationController.toErrorSse} 读不到 traceId、
 * 前端拿到 null——恰恰是用户要报障的那一刻。
 *
 * <p>为什么不手工搬运：{@code coding-standards.md} §20 禁止业务代码手工搬运 traceId；
 * 手工方案也覆盖不到 Spring AI 底层 HTTP 客户端的线程。
 *
 * <p>{@code key()} 复用 {@link TraceIdFilter#TRACE_ID_KEY}，与 MDC 键、日志 pattern
 * {@code %X{traceId}} 三处保持同一个字符串来源。
 */
public class TraceIdAccessor implements ThreadLocalAccessor<String> {

    @Override
    public Object key() {
        return TraceIdFilter.TRACE_ID_KEY;
    }

    @Override
    public String getValue() {
        return MDC.get(TraceIdFilter.TRACE_ID_KEY);
    }

    @Override
    public void setValue(String value) {
        MDC.put(TraceIdFilter.TRACE_ID_KEY, value);
    }

    /** 无值时的复位：必须 remove 而不是 put(null)，否则线程复用时会串味。 */
    @Override
    public void setValue() {
        MDC.remove(TraceIdFilter.TRACE_ID_KEY);
    }
}
