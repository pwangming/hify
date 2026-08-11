# 全链路 traceId 补齐 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** ① 修好流式对话中途出错时 traceId 丢失的 bug；② 出站 HTTP 带上
`X-Trace-ID` / `X-Request-ID` / `X-Tool-Call-Sequence` 三个链路头，让 Java 与外部服务
（食谱 RAG）的日志能用同一个 ID 关联，且能精确定位到「第几次工具调用」。

**Architecture:** 三处改动。① infra 注册 MDC 的 `ThreadLocalAccessor` 并开启 Reactor
自动上下文传播——全局机制，SSE/Agent 流式/未来任何 reactive 链路自动覆盖；
② `OutboundHttpClient` 从 MDC 读 traceId 与 toolCallSeq，拼三个头发出去，请求结束记一行 INFO；
③ `AgentChatService` 在每次工具调用前把**扁平序号**写进 MDC——只有它知道当前是第几次调用。

**跨仓库契约：** `docs/trace-contract-for-external-services.md`（交付给外部服务团队）。

**Tech Stack:** Spring Boot 3.5 + Reactor 3.7.11 + `io.micrometer:context-propagation:1.1.3`
（**均已在 classpath，零新依赖**）+ JUnit5/AssertJ。

**Spec:** `docs/superpowers/specs/2026-08-11-trace-propagation-design.md`

## Global Constraints

- **不改 `TraceIdFilter`、`MdcTaskDecorator`、`AsyncConfig`、`Result`、前端、
  `ConversationService`、`ConversationController`。**
  spec §5.3：流式丢 traceId 的 bug 由 Task 1 的全局机制自动修好，
  去改这些文件就说明方案选错了，停下来重议。
- **业务代码里唯一允许碰 MDC 的地方是 `AgentChatService` 写 `toolCallSeq`**
  （spec 决策 6c）。`coding-standards.md` §20 禁的是「手工搬运 traceId 跨线程」，
  放诊断上下文不在此列；但要求：键名 import 常量（禁字面量）、`finally` 里 `remove`、
  **禁止 `MDC.clear()`**（会误伤 traceId）。
- **出站日志不得记请求体与响应体**（对方文档 §14.5：不记录完整问答）。只记 requestId、method、
  host+path、status、耗时。
- **不引入任何跨请求状态**。序号是 `AgentChatService.run()` 里的局部变量，随请求结束消失；
  看到自己想在出站层写 `Map<traceId, counter>` 就停下来（spec §6.1 记了这个演进痕迹）。
- **序号必须是扁平计数器，不是外层 `for (int i = ...)` 的 `i`**——
  一次 iteration 可返回多个并行工具调用，用 `i` 会撞号（spec 决策 6）。
- 后端 TDD：先写失败测试、**亲眼看红并贴输出**，再实现看绿。
- `Hooks.enableAutomaticContextPropagation()` 是**全局钩子**，回归必须跑**全量** `mvn verify`，
  不能只跑新增测试（spec §6.2）。
- 跑测试不要 grep `BUILD SUCCESS`（`-q` 会静音），看 `Tests run:` 汇总行与 EXIT 码。
- 每 Task 一次 commit，中文 commit message。不 push（由用户决定）。

---

### Task 1: reactive 断点修复（accessor + 全局开关）

**Files:**
- Create: `server/src/main/java/com/hify/infra/web/TraceIdAccessor.java`
- Create: `server/src/main/java/com/hify/infra/web/TracePropagationConfig.java`
- Test: `server/src/test/java/com/hify/infra/web/TraceIdPropagationTest.java`

**Interfaces:**
- Produces: `TraceIdAccessor`（`ThreadLocalAccessor<String>`，键为 `TraceIdFilter.TRACE_ID_KEY`）。
  Task 2 不依赖它的代码接口，只依赖「MDC 在 reactive 线程上可读」这个运行时事实。
- 复用 `TraceIdFilter.TRACE_ID_KEY`（已是 `public static final`），**不要另外定义字符串常量**。

- [ ] **Step 1: 写失败测试**

新建 `server/src/test/java/com/hify/infra/web/TraceIdPropagationTest.java`。

这个测试有个特殊之处：被测对象是**全局钩子**，开了就影响同 JVM 内后续所有测试。
所以必须在 `@AfterAll` 里关掉并注销 accessor，否则会污染整个 surefire 进程
（testing-standards 的「假测试」邻居：不是假测试，但会让别的测试变成假绿/假红）。

```java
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
 * <p>本类**自己开关全局钩子**（而不依赖 TracePropagationConfig 被 Spring 加载），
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
```

- [ ] **Step 2: 跑测试看红**

Run: `mvn -B -f server/pom.xml test -Dtest=TraceIdPropagationTest`
Expected: **编译失败**——`TraceIdAccessor` 不存在。贴输出。

> 若报的是别的错（比如 `ContextRegistry` 找不到），说明 classpath 判断有误，停下来先查依赖。

- [ ] **Step 3: 实现——`TraceIdAccessor`**

```java
package com.hify.infra.web;

import io.micrometer.context.ThreadLocalAccessor;
import org.slf4j.MDC;

/**
 * 让 Reactor 的自动上下文传播认识日志 MDC 里的 traceId（2026-08-11 spec 决策 1）。
 *
 * <p>解决的问题：{@code Schedulers.boundedElastic()} 等 reactive 线程上 MDC 是空的，
 * 导致流式对话中途出错时 {@code toErrorSse} 读不到 traceId、前端拿到 null——
 * 恰恰是用户要报障的那一刻。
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
```

- [ ] **Step 4: 跑测试看绿**

Run: `mvn -B -f server/pom.xml test -Dtest=TraceIdPropagationTest`
Expected: `Tests run: 3, Failures: 0, Errors: 0`。贴汇总行。

- [ ] **Step 5: 实现——`TracePropagationConfig`（让它在真实运行时也生效）**

Step 4 绿了只证明机制成立，**没有证明生产环境会开启它**——测试是自己在 `@BeforeAll` 里开的。
现在补上生产侧的注册：

```java
package com.hify.infra.web;

import io.micrometer.context.ContextRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Hooks;

/**
 * 开启 Reactor 自动上下文传播，把日志 MDC 的 traceId 带过 reactive 线程边界
 * （2026-08-11 spec §3.1：修流式对话中途出错时前端拿到 traceId=null 的 bug）。
 *
 * <p>这是**全局钩子**，影响本进程内所有 Reactor 链路（SSE 聊天、Agent 流式、Spring AI 的流式调用）。
 * 放在 infra 而非某个业务模块，因为它是进程级基建，与具体业务无关。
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
```

- [ ] **Step 6: 全量回归（本 Task 就要跑，不等最后）**

全局钩子必须早验（spec §6.2）。

Run: `mvn -B -f server/pom.xml verify`
Expected: `Tests run: 741, Failures: 0, Errors: 0`（上轮基线 738 + 本 Task 新增 3），EXIT=0。

**重点看 SSE 与 conversation 相关的测试有没有变红**。若有：先怀疑全局钩子的副作用，
不要急着改测试去迁就——那是 testing-standards 的「假测试」红线。

- [ ] **Step 7: Commit**

```bash
git add server/src/main/java/com/hify/infra/web/TraceIdAccessor.java \
        server/src/main/java/com/hify/infra/web/TracePropagationConfig.java \
        server/src/test/java/com/hify/infra/web/TraceIdPropagationTest.java
git commit -m "fix(infra): 修流式对话中途出错丢 traceId——开启 Reactor 自动上下文传播"
```

---

### Task 2: 出站层发三个链路头 + 出站日志

**Files:**
- Modify: `server/src/main/java/com/hify/infra/outbound/OutboundHttpClient.java`
- Test: `server/src/test/java/com/hify/infra/outbound/OutboundHttpClientTest.java`

**Interfaces:**
- Consumes: Task 1 让 MDC 在 reactive 线程上可读。
- Produces: **MDC 键常量 `OutboundHttpClient.TOOL_CALL_SEQ_KEY = "toolCallSeq"`**（`public static final`）。
  Task 3 的 `AgentChatService` import 它写值——**禁止两边各写一个字符串字面量**。
  `conversation` → `infra` 依赖是允许的（所有模块都可依赖 infra）。
- `send` 的两个签名（四参/五参）**都不变**，只改方法体。

- [ ] **Step 1: 写失败测试**

先在 `startStub()` 的 `createContext` 系列末尾补一个回显三个头的端点：

```java
        server.createContext("/headers", ex -> respond(ex, 200,
                "trace=" + ex.getRequestHeaders().getFirst("X-Trace-ID")
                        + ";rid=" + ex.getRequestHeaders().getFirst("X-Request-ID")
                        + ";seq=" + ex.getRequestHeaders().getFirst("X-Tool-Call-Sequence")));
```

然后在类末尾（闭合 `}` 之前）加四条：

```java
    // ---- 出站链路头（2026-08-11 spec §3.2 + 契约文档 §1）----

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
            // 后缀 x + 4 位十六进制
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
```

顶部补 import：`org.slf4j.MDC`。

- [ ] **Step 2: 跑测试看红**

Run: `mvn -B -f server/pom.xml test -Dtest=OutboundHttpClientTest`
Expected: **编译失败**（`TOOL_CALL_SEQ_KEY` 不存在）。贴输出。

- [ ] **Step 3: 实现**

类内加 logger、常量与私有方法：

```java
    private static final Logger log = LoggerFactory.getLogger(OutboundHttpClient.class);

    /** 一轮请求内的工具调用序号，由 Agent 侧写入 MDC（spec 决策 6b/6c）。出站层只读不写。 */
    public static final String TOOL_CALL_SEQ_KEY = "toolCallSeq";

    private static final String TRACE_HEADER = "X-Trace-ID";
    private static final String REQUEST_ID_HEADER = "X-Request-ID";
    private static final String TOOL_SEQ_HEADER = "X-Tool-Call-Sequence";
```

```java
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
        // 4 位定长十六进制：下界 0x1000 保证不会因前导零被 toHexString 吃成 3 位
        return traceId + "-x" + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x1000, 0x10000));
    }
```

在 `send` 五参方法里，把：

```java
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(readTimeoutMs));
        try {
            if (headers != null) {
                headers.forEach(builder::header);
            }
```

改为：

```java
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(readTimeoutMs));
        String traceId = MDC.get(TRACE_ID_KEY);
        String seq = MDC.get(TOOL_CALL_SEQ_KEY);
        // 无请求上下文（定时任务/启动自愈）→ 一个头都不发，绝不伪造 ID（契约 §1.1）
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
```

配套私有方法（调用方自传同名头时以调用方为准）：

```java
    /** 调用方已显式传了同名头（忽略大小写）就不覆盖——它比我们的自动注入更有意图。 */
    private static void putIfAbsent(HttpRequest.Builder builder, Map<String, String> headers,
                                    String name, String value) {
        if (headers != null && headers.keySet().stream().anyMatch(k -> k.equalsIgnoreCase(name))) {
            return;
        }
        builder.header(name, value);
    }
```

再把发请求那段包上计时与日志。把：

```java
        HttpResponse<byte[]> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new BizException(CommonError.DEPENDENCY_UNAVAILABLE, "HTTP 请求失败：" + e.getMessage());
```

改为：

```java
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
```

补 import：

```java
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.concurrent.ThreadLocalRandom;

import static com.hify.infra.web.TraceIdFilter.TRACE_ID_KEY;
```

- [ ] **Step 4: 跑测试看绿**

Run: `mvn -B -f server/pom.xml test -Dtest=OutboundHttpClientTest`
Expected: `Tests run: 16, Failures: 0, Errors: 0`（上轮 12 + 本次 4）。贴汇总行。

- [ ] **Step 5: Commit**

```bash
git add server/src/main/java/com/hify/infra/outbound/OutboundHttpClient.java \
        server/src/test/java/com/hify/infra/outbound/OutboundHttpClientTest.java
git commit -m "feat(infra): 出站带 X-Trace-ID/X-Request-ID/X-Tool-Call-Sequence 三个链路头并记日志"
```

---

### Task 3: Agent 侧生成工具调用序号

**Files:**
- Modify: `server/src/main/java/com/hify/conversation/service/AgentChatService.java`
- Test: `server/src/test/java/com/hify/conversation/service/AgentChatServiceTest.java`

**Interfaces:**
- Consumes: Task 2 的 `OutboundHttpClient.TOOL_CALL_SEQ_KEY`（**import 常量，不写字面量**）。

**这一步最容易写错的地方**：序号必须是**扁平计数器**，不是外层 `for (int i = 0; ...)` 的 `i`。
`AgentChatService.java:54` 的循环里，内层还有
`for (AssistantMessage.ToolCall call : assistant.getToolCalls())`——
模型一次可以返回多个并行工具调用。用 `i` 取号会让同一 iteration 内的并行调用**撞号**，
恰恰是本轮要消除的歧义（spec 决策 6）。

- [ ] **Step 1: 写失败测试**

`AgentChatServiceTest` 已有「覆写 `callModel` 注入脚本化响应」的范式（见类内既有用例），
沿用它。新增三条，断言的是**工具被调用时 MDC 里的序号**，所以要用一个能记录 MDC 的假工具：

```java
    /** 记录每次被调用时 MDC 里的 toolCallSeq，用于断言序号分配。 */
    private static ToolCallback recordingTool(String name, List<String> seenSeq) {
        ToolCallback cb = mock(ToolCallback.class);
        when(cb.getToolDefinition()).thenReturn(
                DefaultToolDefinition.builder().name(name).description(name).inputSchema("{}").build());
        when(cb.call(anyString())).thenAnswer(inv -> {
            seenSeq.add(MDC.get(OutboundHttpClient.TOOL_CALL_SEQ_KEY));
            return "ok";
        });
        return cb;
    }

    @Test
    void 同一轮内并行工具调用_序号不撞号() {
        List<String> seen = new ArrayList<>();
        // 脚本：第 1 次模型响应返回两个并行工具调用，第 2 次返回纯文本收尾
        // （具体构造沿用本文件既有 scripted 响应的写法）
        ... 略：装配两个 ToolCall 的 AssistantMessage ...
        assertThat(seen).containsExactly("1", "2");   // 不是 "1","1"
    }

    @Test
    void 跨iteration继续递增() {
        ... 脚本：第 1 轮 1 个工具调用，第 2 轮 1 个，第 3 轮纯文本 ...
        assertThat(seen).containsExactly("1", "2");
    }

    @Test
    void 循环结束后MDC被清干净() {
        MDC.put("traceId", "t");
        ... 跑完一轮带工具调用的对话 ...
        assertThat(MDC.get(OutboundHttpClient.TOOL_CALL_SEQ_KEY)).isNull();
        assertThat(MDC.get("traceId")).isEqualTo("t");   // 只清自己放的，别误伤 traceId
        MDC.clear();
    }
```

> 三条测试的脚本化响应请照抄本文件既有用例的构造方式，不要另发明一套 mock 风格。

- [ ] **Step 2: 跑测试看红**

Run: `mvn -B -f server/pom.xml test -Dtest=AgentChatServiceTest`
Expected: 前两条 FAIL（`seen` 全是 `null`——还没写 MDC）。贴输出。

- [ ] **Step 3: 实现**

在 `run(...)` 方法里，`int promptTokens = 0;` 附近加一个跨两层循环的计数器：

```java
        int toolCallSeq = 0;   // 扁平计数：跨 iteration 与并行调用连续递增（契约 §2.3）
```

把内层调用点：

```java
                } else {
                    try {
                        result = cb.call(call.arguments());
                        ok = true;
                    } catch (RuntimeException ex) {
                        result = "错误：工具执行失败：" + ex.getMessage();
                        ok = false;
                    }
                }
```

改为：

```java
                } else {
                    // 序号放进 MDC 供出站层拼 X-Request-ID / X-Tool-Call-Sequence（spec 决策 6c）。
                    // 只有这里知道当前是第几次工具调用；出站层自己造随机值只能「可区分」不能「可定位」。
                    // finally 必须 remove——虚拟线程载体会被复用，不清会串味（coding-standards §20）。
                    MDC.put(OutboundHttpClient.TOOL_CALL_SEQ_KEY, String.valueOf(++toolCallSeq));
                    try {
                        result = cb.call(call.arguments());
                        ok = true;
                    } catch (RuntimeException ex) {
                        result = "错误：工具执行失败：" + ex.getMessage();
                        ok = false;
                    } finally {
                        MDC.remove(OutboundHttpClient.TOOL_CALL_SEQ_KEY);
                    }
                }
```

补 import：`org.slf4j.MDC` 与 `com.hify.infra.outbound.OutboundHttpClient`。

> 注意 `++toolCallSeq` 放在 `MDC.put` 里、且**只在 `cb != null` 分支递增**——
> 工具不存在时没有出站调用，不该占号。

- [ ] **Step 4: 跑测试看绿**

Run: `mvn -B -f server/pom.xml test -Dtest=AgentChatServiceTest`
Expected: 全绿（既有用例 + 新增 3）。贴汇总行。

- [ ] **Step 5: 全量回归**

Run: `mvn -B -f server/pom.xml verify`
Expected: `Tests run: 748, Failures: 0, Errors: 0`（上轮基线 738 + Task1 的 3 + Task2 的 4 + 本 Task 的 3），EXIT=0。
**含 `LayerRulesTest` 与 `ModularityTests`**——确认 `conversation` → `infra.outbound` 的 import 没触发规则。

- [ ] **Step 6: Commit**

```bash
git add server/src/main/java/com/hify/conversation/service/AgentChatService.java \
        server/src/test/java/com/hify/conversation/service/AgentChatServiceTest.java
git commit -m "feat(conversation): Agent 侧生成扁平工具调用序号，并行调用不撞号"
```

---

### Task 4: 文档入档 + 手工验收

**Files:**
- Modify: `docs/architecture/coding-standards.md`（§20）
- Modify: `docs/architecture/deployment.md`（运维矩阵）
- Modify: `docs/self-check.md`（追加一节）
- 注：`docs/trace-contract-for-external-services.md` 已在定方案时写好，本 Task 只需核对与实现一致

**Interfaces:** 无代码产出。

- [ ] **Step 1: 更新 `coding-standards.md` §20**

在第 20 条后补两段：

```markdown
    reactive 链路（SSE 流式对话、Agent 流式、Spring AI 的流式调用）由
    `infra/web/TracePropagationConfig` 开启的 Reactor 自动上下文传播覆盖，同样**不需要也不允许**
    业务代码手工搬运。2026-08-11 实测：不开这个机制时，`Schedulers.boundedElastic()` 内部与
    流中途出错的 `onErrorResume` 里读到的 traceId 都是 null。

    **例外——往 MDC 放诊断上下文是允许的**：本条禁的是「手工搬运 traceId 跨线程」，
    而把本层才知道的诊断值放进 MDC 供下游读取（如 `AgentChatService` 写 `toolCallSeq`
    供出站层拼 `X-Tool-Call-Sequence`）属于 MDC 的正当用途。要求两条：
    ① 键名用常量、由消费方定义（如 `OutboundHttpClient.TOOL_CALL_SEQ_KEY`），禁止两边各写字面量；
    ② `finally` 里必须 `remove` 自己放的键，且不得 `MDC.clear()`（会误伤 traceId）。
```

- [ ] **Step 2: 更新 `deployment.md` 运维矩阵**

补一行「跨服务排障」，内容照 `docs/trace-contract-for-external-services.md` §5 的排障三步，
并在文中链到该契约文档。

- [ ] **Step 3: 核对契约文档与实现一致**

逐条对照 `docs/trace-contract-for-external-services.md` §1/§2 与 Task 2、Task 3 的实现：
头名大小写、`x` 前缀规则、无上下文时不发头、seq 从 1 起。**有出入以实现为准改文档**
（文档是交付给外部团队的，不能写错）。

- [ ] **Step 4: 手工验收（三条，都要实测）**

**验收 A：流式出错时前端能拿到 traceId**

管理控制台把供应商 base-url 改坏 → 发起流式对话 → DevTools Network → 那条 SSE 请求 →
看 `event: error` 负载：

- 正确：`traceId` 是 16 位十六进制串
- 红灯：`null` → Task 1 没生效，查 `TracePropagationConfig` 是否被 Spring 扫到

验完改回去。

**验收 B：工具调用带三个头且序号正确**

问一句食谱（走 `askRecipe`），然后：

```bash
docker compose logs hify-server | grep "出站" | tail -3
```

- 正确：`出站 POST host.docker.internal/v1/queries status=200 cost=xxxxms requestId=<16位>-1`
- 让模型连续调两次工具（如问"推荐几个素菜，然后告诉我第一个怎么做"），
  应看到 `-1` 与 `-2` 两行，**序号连续不重复**

**验收 C：非工具出站不带序号头**

跑一个带 HTTP 请求节点的 workflow，日志里那行的 `requestId` 应形如 `<16位>-x3f7a`（`x` 开头）。

- [ ] **Step 5: 写进自检手册**

在 `docs/self-check.md` 末尾追加 `## 2026-08-11 全链路 traceId 补齐`，含：

- 修的 bug（流式中途出错 traceId=null）、症状与根因（reactive 线程 MDC 为空）
- 验收 A/B/C 的命令、正确输出、红灯信号
- 三个头的契约摘要 + 指向 `docs/trace-contract-for-external-services.md`
- **已知边界**：定时/启动任务日志仍是 `[]`（spec 决策 10）；MCP 出站不带链路头（决策 8）；
  无 `attempt` 字段（决策 6e，演进路径见契约 §4.1）；不做日志聚合平台
- 两条方法论：
  ① **这个 bug 是核查「日志体系是否完整」时顺带发现的，不是用户报障发现的**——
  `toErrorSse` 明明写了 `MDC.get("traceId")`，看代码像是做了，实际在 reactive 线程上恒为 null。
  **「代码里写了」不等于「运行时生效」，跨线程/跨进程的东西必须实测。**
  ② **状态该放在天然知道它的那一层**——工具调用序号先后被放在出站层（要维护会泄漏的 Map）、
  出站层随机值（可区分但不可定位），最终放回 Agent 循环（局部变量，随请求消失）。

- [ ] **Step 6: Commit**

```bash
git add docs/architecture/coding-standards.md docs/architecture/deployment.md \
        docs/self-check.md docs/trace-contract-for-external-services.md
git commit -m "docs: traceId 全链路契约入档——三个链路头、reactive 传播规范与跨服务排障口径"
```

---

## 计划外事项（执行者禁做）

- 改 `TraceIdFilter`、`MdcTaskDecorator`、`AsyncConfig`、`Result`、前端任何文件。
- 在 `ConversationService` / `ConversationController` 里手工搬运 traceId
  （`coding-standards.md` §20；真需要这么做说明 Task 1 方案失败，应停下来重议）。
- 用外层 `for (int i = ...)` 的 `i` 当工具调用序号（spec 决策 6：并行调用会撞号）。
- 在出站层生成序号或维护 `Map<traceId, counter>`（spec 决策 6b/6c 与 §6.1 的演进痕迹）。
- 在出站日志里记请求体或响应体。
- 加 `attempt` / `X-Attempt` 头（spec 决策 6e；演进路径已写进契约 §4.1）。
- 给 MCP 出站加链路头（spec 决策 8）。
- 给 `@Scheduled` / `ApplicationReadyEvent` 任务补 traceId（spec 决策 10）。
- 引入 micrometer-tracing / Sleuth / 任何 APM 依赖（spec 决策 11）。
- push 到远程（由用户决定）。
