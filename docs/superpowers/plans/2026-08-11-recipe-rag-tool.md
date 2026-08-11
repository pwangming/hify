# 外部 Python RAG 服务接入（OpenAPI 工具形态）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 admin 能把内网自建的 Python 食谱 RAG 服务注册成 OpenAPI 自定义工具，供 Agent 调用。

**Architecture:** 后端三处小改动，零新表零新接口。① `infra` 给 `OutboundHttpClient` 加一个带
`OutboundOptions` 的 `send` 重载（原四参签名保留不动）；② `tool` 新增 `OpenApiProperties`
承载「OpenAPI 工具通道」专属的内网白名单与读超时；③ `ToolRegistry` 把配置组装成
`OutboundOptions` 传给 `OpenApiToolCallback`。安全口子由一条新 ArchUnit 规则守住。
其余是配置、部署与文档。

**Tech Stack:** Spring Boot 3 + JUnit5/Mockito/AssertJ + ArchUnit 1.4 + Docker Compose。

**Spec:** `docs/superpowers/specs/2026-08-11-recipe-rag-tool-design.md`

## Global Constraints

- **不动 knowledge 模块任何文件。** 本轮接的是外部工具，不是外部知识库（spec §2）。
- **`OutboundHttpClient.send` 的四参签名一字不改。** 这是 `HttpNodeExecutor` 与
  `HttpRequestTool` 行为不变的编译期保证；改它就等于把内网白名单泄漏给成员可填/模型可选的 URL。
- 白名单**只豁免「禁内网」这一条**。`Redirect.NEVER`、scheme 校验、主机名非空、响应体截断
  一律照旧生效（与 `McpClientFactory` 同款姿态）。
- 后端 TDD：先写失败测试、**亲眼看红并贴输出**，再实现看绿。
- 配置项一律外化到 `application.yml` 并支持 `${ENV:default}` 覆写（CLAUDE.md 行为指令）。
- 新配置的**默认值必须等于现状**（`read-timeout-ms: 15000`、白名单空），
  保证不配任何东西时系统行为与本轮之前完全一致。
- 跑测试**不要 grep `BUILD SUCCESS`**（`-q` 会静音，见 memory `mvn-quiet-verify-pitfall`），
  看 `Tests run:` 汇总行与 EXIT 码。
- 每 Task 一次 commit，中文 commit message。
- 不 push（由用户决定）。

---

### Task 1: infra — `OutboundOptions` + `send` 五参重载

**Files:**
- Create: `server/src/main/java/com/hify/infra/outbound/OutboundOptions.java`
- Modify: `server/src/main/java/com/hify/infra/outbound/OutboundHttpClient.java`
- Test: `server/src/test/java/com/hify/infra/outbound/OutboundHttpClientTest.java`

**Interfaces:**
- Produces: `OutboundOptions(Set<String> allowedPrivateHosts, Integer readTimeoutMs)` 与
  `OutboundHttpClient.send(String, String, Map, String, OutboundOptions)`。Task 2 消费两者。
- 四参 `send` 的行为契约不变，`HttpNodeExecutor:53` / `HttpRequestTool:71` 不需要改动
  （已全量 grep 确认这两处 + `OpenApiToolCallback:88` 是仅有的三个调用点）。

- [ ] **Step 1: 写失败测试**

在 `OutboundHttpClientTest` 的最后一个 `@Test` 之后、类闭合 `}` 之前插入四条。
注意本文件既有的 `client` 用的是 `mock(SsrfValidator.class)`（SSRF 永不触发），
所以白名单相关的三条要另建一个**真 `SsrfValidator`** 的客户端——
测试类与 `SsrfValidator` 同包，直接 `new SsrfValidator()` 即可，
而桩服务器绑在 `127.0.0.1`（回环）天然会被它拒绝，正好当靶子：

```java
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
```

顶部补两个 import：

```java
import java.util.Set;
```

（`BizException`、`Map`、`assertEquals`、`assertThrows` 本文件已有。）

- [ ] **Step 2: 跑测试看红**

Run: `cd server && mvn -B test -Dtest=OutboundHttpClientTest`
Expected: **编译失败**（`OutboundOptions` 不存在、`send` 无五参重载）。这就是本步要的红。贴输出。

- [ ] **Step 3: 实现——`OutboundOptions`**

新建 `server/src/main/java/com/hify/infra/outbound/OutboundOptions.java`：

```java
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
```

- [ ] **Step 4: 实现——`OutboundHttpClient` 重载**

把现有的 `send` 方法**签名行**：

```java
    /** method 由调用方保证在白名单；任何 HTTP 响应都正常返回，只有网络/校验失败才抛。 */
    public OutboundResponse send(String method, String url, Map<String, String> headers, String body) {
```

替换为（保留四参入口 + 新五参承接原实现）：

```java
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
```

再改方法体内两行。第一处，把：

```java
        ssrfValidator.validate(uri.getHost());
```

替换为：

```java
        if (!options.allows(uri.getHost())) {
            ssrfValidator.validate(uri.getHost());   // 未豁免的 host 照旧全量校验
        }
```

第二处，把：

```java
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(props.getReadTimeoutMs()));
```

替换为：

```java
        int readTimeoutMs = options.readTimeoutMs() != null
                ? options.readTimeoutMs() : props.getReadTimeoutMs();
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(readTimeoutMs));
```

（连接超时挂在 `HttpClient` 上、是构造期的，无法按次覆写——本轮也不需要，
对方文档给的连接超时建议就是 5s，与全局值一致。）

同时把类 javadoc 的最后一句 `发请求前必过 SsrfValidator。` 改为：

```java
 * 发请求前必过 SsrfValidator——除非调用方经 {@link OutboundOptions} 显式豁免特定内网 host
 * （仅 OpenAPI 工具通道，ArchUnit 守卫）。
```

- [ ] **Step 5: 跑测试看绿**

Run: `cd server && mvn -B test -Dtest=OutboundHttpClientTest`
Expected: `Tests run: 12, Failures: 0, Errors: 0`（既有 8 + 新增 4），EXIT=0。贴汇总行。

- [ ] **Step 6: Commit**

```bash
git add server/src/main/java/com/hify/infra/outbound/OutboundOptions.java \
        server/src/main/java/com/hify/infra/outbound/OutboundHttpClient.java \
        server/src/test/java/com/hify/infra/outbound/OutboundHttpClientTest.java
git commit -m "feat(infra): 出站 HTTP 加 OutboundOptions 重载（按次内网白名单 + 读超时），四参签名不变"
```

---

### Task 2: tool — `OpenApiProperties` + 接线到 `OpenApiToolCallback`

**Files:**
- Create: `server/src/main/java/com/hify/tool/config/OpenApiProperties.java`
- Modify: `server/src/main/java/com/hify/tool/service/openapi/OpenApiToolCallback.java`（构造签名 + `send` 调用）
- Modify: `server/src/main/java/com/hify/tool/service/ToolRegistry.java`（构造注入 + `expandOpenApi`）
- Modify: `server/src/main/resources/application.yml`（`hify.tool.openapi` 段）
- Test: `server/src/test/java/com/hify/tool/service/openapi/OpenApiToolCallbackTest.java`

**Interfaces:**
- Consumes: Task 1 的 `OutboundOptions` 与五参 `send`。
- **本 Task 改 `OpenApiToolCallback` 的构造签名，故必须在同一 Task 内改完全部调用点**
  （memory `plan-atomic-signature-boundary`）。已全量 grep 确认调用点恰好两处：
  `ToolRegistry.java:136` 与 `OpenApiToolCallbackTest.java:29`，二者都在本 Task 的文件清单里。

- [ ] **Step 1: 写失败测试**

在 `OpenApiToolCallbackTest` 里做两件事。

其一，改私有工厂方法 `callback(...)`，让它注入一个可断言的 options
（把第 28-31 行整个方法体替换）：

```java
    /** 本通道专属：admin 受信 → 允许豁免内网 host、允许放宽读超时（spec 决策 3/7）。 */
    private static final OutboundOptions OPTS =
            new OutboundOptions(Set.of("host.docker.internal"), 60000);

    private OpenApiToolCallback callback(OpenApiToolSpec.Operation op, OutboundHttpClient http) {
        ToolDefinition def = DefaultToolDefinition.builder()
                .name("api__" + op.opName()).description(op.description())
                .inputSchema(op.inputSchema()).build();
        return new OpenApiToolCallback(def, op, "https://api.example.com/v1",
                Map.of("X-API-Key", "secret"), http, mapper, OPTS);
    }
```

其二，把文件内**所有** `when(http.send(any(), any(), any(), any()))` 与
`verify(http).send(...)` 改成五参形式（末尾补一个 `any()` / `eq(OPTS)`）。
逐处改，不要漏——五参重载与四参是两个不同方法，mock 不会自动匹配。
然后在最后一个 `@Test` 之后新增一条：

```java
    @Test
    void call_透传OutboundOptions给出站客户端() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "ping", "GET", "/ping", "探", "{}", List.of());
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        when(http.send(any(), any(), any(), any(), any()))
                .thenReturn(new OutboundResponse(200, "pong", Map.of()));

        callback(op, http).call("{}");

        // 白名单与超时必须原样到达出站层——中途被吞掉就等于内网连不上/长响应超时
        verify(http).send(eq("GET"), any(), any(), eq(null), eq(OPTS));
    }
```

顶部补 import：

```java
import com.hify.infra.outbound.OutboundOptions;
import java.util.Set;
```

- [ ] **Step 2: 跑测试看红**

Run: `cd server && mvn -B test -Dtest=OpenApiToolCallbackTest`
Expected: 编译失败（构造函数无第 7 个参数）。贴输出。

- [ ] **Step 3: 实现——`OpenApiProperties`**

新建 `server/src/main/java/com/hify/tool/config/OpenApiProperties.java`：

```java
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
```

- [ ] **Step 4: 实现——`OpenApiToolCallback` 收 options**

字段区在 `private final ObjectMapper mapper;` 之后加一行：

```java
    private final OutboundOptions options;
```

构造函数改为（末尾加参数与赋值）：

```java
    public OpenApiToolCallback(ToolDefinition definition, OpenApiToolSpec.Operation op, String baseUrl,
                               Map<String, String> authHeaders, OutboundHttpClient http, ObjectMapper mapper,
                               OutboundOptions options) {
        this.definition = definition;
        this.op = op;
        this.baseUrl = baseUrl;
        this.authHeaders = authHeaders;
        this.http = http;
        this.mapper = mapper;
        this.options = options;
    }
```

`call()` 里把：

```java
            OutboundResponse resp = http.send(op.method(), url, headers, bodyStr);
```

改为：

```java
            OutboundResponse resp = http.send(op.method(), url, headers, bodyStr, options);
```

顶部补 import `com.hify.infra.outbound.OutboundOptions;`。
类 javadoc 里 `走 OutboundHttpClient（自带 SSRF/双超时）` 一句改为
`走 OutboundHttpClient（自带 SSRF/双超时；本通道可经 OutboundOptions 豁免内网 host 并放宽读超时）`。

- [ ] **Step 5: 实现——`ToolRegistry` 组装并传递**

字段区 `private final McpClientFactory mcpClientFactory;` 之后加：

```java
    private final OutboundOptions openApiOptions;
```

构造函数参数末尾加 `OpenApiProperties openApiProperties`，方法体末尾加：

```java
        // 配置→值对象只做一次：注册表是单例，白名单/超时改了要重启生效（与 MCP 白名单同口径）
        this.openApiOptions = new OutboundOptions(
                Set.copyOf(openApiProperties.getAllowedPrivateHosts()),
                openApiProperties.getReadTimeoutMs());
```

`expandOpenApi()` 里把第 136 行：

```java
            out.add(new OpenApiToolCallback(def, op, spec.baseUrl(), headers, outboundHttpClient, objectMapper));
```

改为：

```java
            out.add(new OpenApiToolCallback(def, op, spec.baseUrl(), headers, outboundHttpClient,
                    objectMapper, openApiOptions));
```

顶部补 import：

```java
import com.hify.infra.outbound.OutboundOptions;
import com.hify.tool.config.OpenApiProperties;
import java.util.Set;
```

- [ ] **Step 6: 实现——`application.yml` 新增配置段**

在 `hify.tool.mcp` 段的最后一行（`allowed-private-hosts: ${HIFY_TOOL_MCP_ALLOWED_PRIVATE_HOSTS:}`）
**之后**、`usage:` 之前，与 `mcp:` 同缩进插入：

```yaml
    openapi:
      # OpenAPI 自定义工具通道的出站配置（2026-08-11 外部 RAG 接入轮）。
      # 与 hify.outbound.http 分开的原因：那一段由 HTTP 请求节点与内置 HTTP 工具共用，
      # 它们的 URL 分别由「任何成员」和「模型」决定，不能拿到内网访问权或超长超时；
      # OpenAPI 工具的 baseUrl 来自 admin 提交的 spec，受信度同 MCP 地址。
      # 内网白名单：命中的 host 跳过 SSRF 禁内网校验，仅本通道生效。精确 host、忽略大小写、逗号分隔。
      # 例（RAG 跑宿主机、server 跑容器）：HIFY_TOOL_OPENAPI_ALLOWED_PRIVATE_HOSTS=host.docker.internal
      allowed-private-hosts: ${HIFY_TOOL_OPENAPI_ALLOWED_PRIVATE_HOSTS:}
      # 本通道读超时。默认值与 hify.outbound.http.read-timeout-ms 一致 = 不配即维持原行为。
      # 接「后端还要调 LLM」的服务时才放宽（如自建 RAG 配 60000）；别照抄对方文档的 180s，
      # Agent 一轮最多 max-tool-iterations 次迭代，乘起来就是用户干等十几分钟。
      read-timeout-ms: ${HIFY_TOOL_OPENAPI_READ_TIMEOUT_MS:15000}
```

- [ ] **Step 7: 跑测试看绿**

```bash
cd server && mvn -B test -Dtest=OpenApiToolCallbackTest
```
Expected: 既有用例 + 新增 1 条全绿。贴 `Tests run:` 汇总行。

- [ ] **Step 8: Commit**

```bash
git add server/src/main/java/com/hify/tool/config/OpenApiProperties.java \
        server/src/main/java/com/hify/tool/service/openapi/OpenApiToolCallback.java \
        server/src/main/java/com/hify/tool/service/ToolRegistry.java \
        server/src/main/resources/application.yml \
        server/src/test/java/com/hify/tool/service/openapi/OpenApiToolCallbackTest.java
git commit -m "feat(tool): OpenAPI 工具通道支持内网白名单与独立读超时（hify.tool.openapi）"
```

---

### Task 3: ArchUnit 守卫——把口子焊死

**Files:**
- Modify: `server/src/test/java/com/hify/LayerRulesTest.java`

**Interfaces:**
- Consumes: Task 1 的 `OutboundOptions`、Task 2 里 `ToolRegistry` / `OpenApiToolCallback` 对它的引用。
- 规则形态刻意选「谁能依赖 `OutboundOptions`」而不是「谁能调五参 `send`」：
  前者一行 `dependOnClassesThat` 就够、与本文件既有四条规则同构；
  后者要拼 `callMethodWhere(target(...).and(rawParameterTypes(...)))`，脆且难读。
  效果等价——拿不到 `OutboundOptions` 就调不了那个重载。

- [ ] **Step 1: 加规则（先不实现，直接进 Step 2 验证它真的能红）**

在 `LayerRulesTest` 最后一条规则（`事务注解不在service层之外的方法`）之后插入：

```java
    /**
     * 出站内网豁免只给 OpenAPI 自定义工具通道用（2026-08-11 外部 RAG 接入轮 spec 决策 3/6）。
     *
     * <p>{@code OutboundOptions} 是唯一能豁免「禁内网」的入口。允许触碰它的只有三处：
     * infra 自己（定义方）、{@code ToolRegistry}（把 admin 配置组装成值对象）、
     * {@code OpenApiToolCallback}（发请求）。特别地，<b>HTTP 请求节点与内置 HTTP 工具永远不许</b>——
     * 前者的 URL 任何成员可填，后者的 URL 由模型决定（提示注入可操纵），
     * 它们必须维持无差别禁内网（deployment.md §5 的威胁模型）。
     */
    @ArchTest
    static final ArchRule 出站内网豁免只给OpenApi工具通道 = noClasses()
            .that().resideOutsideOfPackage("com.hify.infra.outbound..")
            .and().doNotHaveFullyQualifiedName("com.hify.tool.service.ToolRegistry")
            .and().doNotHaveFullyQualifiedName("com.hify.tool.service.openapi.OpenApiToolCallback")
            .should().dependOnClassesThat()
            .haveFullyQualifiedName("com.hify.infra.outbound.OutboundOptions");
```

- [ ] **Step 2: 故意搞错——确认守门机制真的有效**

规则写完就跑一遍是"看它绿"，证明不了它会红。**必须反向验证一次**
（testing-standards 的「假测试」防线，也是 self-check 的固定动作）。

临时在 `server/src/main/java/com/hify/tool/service/builtin/HttpRequestTool.java` 的
`call()` 方法里，把第 71 行：

```java
            OutboundResponse resp = httpClient.send(method, url, headers, body);
```

临时改成（并补 import）：

```java
            OutboundResponse resp = httpClient.send(method, url, headers, body,
                    new com.hify.infra.outbound.OutboundOptions(java.util.Set.of("10.0.0.1"), 180000));
```

Run: `cd server && mvn -B test -Dtest=LayerRulesTest`
Expected: **FAIL**，报错信息里点名 `HttpRequestTool` 依赖了 `OutboundOptions`。贴输出。

然后 `git checkout -- server/src/main/java/com/hify/tool/service/builtin/HttpRequestTool.java`
把临时改动还原，再跑一次：

Run: `cd server && mvn -B test -Dtest=LayerRulesTest`
Expected: 全绿（本文件原有 5 条 + 新增 1 条 = 6 条规则）。贴输出。

> 还原后务必 `git diff --stat` 确认 `HttpRequestTool.java` 不在改动列表里，别把靶子提交进去。

- [ ] **Step 3: Commit**

```bash
git add server/src/test/java/com/hify/LayerRulesTest.java
git commit -m "test(arch): 守住出站内网豁免——仅 OpenAPI 工具通道可依赖 OutboundOptions"
```

---

### Task 4: 部署侧——容器访问宿主机 + .env 样例

**Files:**
- Modify: `docker-compose.yml`（`hify-server` 服务加 `extra_hosts`）
- Modify: `deploy/.env.example`

**Interfaces:**
- Consumes: Task 2 落地的两个环境变量名。
- 不改 `docker-compose.override.yml` 之类的本地叠加文件（若存在），保持单一来源。

- [ ] **Step 1: compose 加 `extra_hosts`**

在 `docker-compose.yml` 的 `hify-server:` 服务定义里（与 `networks:` / `env_file:` 同级）加入：

```yaml
    # 让容器内能解析宿主机：自建 RAG / MCP 等服务跑在宿主机时用得上。
    # Docker Desktop 会自动注入这个名字，但纯 Linux Docker Engine 不会——显式声明才两边都成立。
    # 解析结果是宿主网关 IP（私网段），要真正连通还需把该 host 加进对应通道的内网白名单。
    extra_hosts:
      - "host.docker.internal:host-gateway"
```

- [ ] **Step 2: `.env.example` 加样例**

在既有的 MCP 白名单两行（`# --- MCP 内网白名单（T4b）...` 与其下的注释行）之后追加：

```bash
# --- OpenAPI 自定义工具的内网白名单（2026-08-11 外部 RAG 接入轮）---
# 仅对 OpenAPI 工具出站生效；HTTP 请求节点与内置 HTTP 工具永远禁内网，不受此项影响。
# 不配 = 维持全部禁内网。RAG/自建服务跑在宿主机、server 跑容器时填 host.docker.internal。
# HIFY_TOOL_OPENAPI_ALLOWED_PRIVATE_HOSTS=host.docker.internal
# --- OpenAPI 自定义工具读超时（毫秒）---
# 不配 = 15000（与全局出站一致）。接「后端还要再调 LLM」的服务时才放宽，建议不超过 60000：
# Agent 一轮最多 HIFY_AGENT_MAX_TOOL_ITERATIONS 次迭代，乘起来就是用户干等的时间。
# HIFY_TOOL_OPENAPI_READ_TIMEOUT_MS=60000
```

- [ ] **Step 3: 验证 compose 文件仍合法**

Run: `docker compose config --quiet`
Expected: 无输出、EXIT=0。（这一步只校验 YAML 与变量插值，不启动容器。）

- [ ] **Step 4: Commit**

```bash
git add docker-compose.yml deploy/.env.example
git commit -m "chore(deploy): server 容器加 host.docker.internal 映射 + OpenAPI 工具白名单/超时样例"
```

---

### Task 5: 裁剪版 OpenAPI spec + 文档入档 + 全量回归

**Files:**
- Create: `deploy/recipe-rag-tool-openapi.yaml`（admin 注册时粘贴用）
- Modify: `docs/architecture/deployment.md`（§5 白名单表述）
- Modify: `CLAUDE.md`（「不做什么」旁注）

**Interfaces:**
- 本 Task 无代码接口产出。回归放在这里，确保前四个 Task 的改动合在一起仍然全绿
  （memory `workflow-canvas-c3-reviewed`：回归并入最后一个功能 Task，防止被跳过）。

- [ ] **Step 1: 写裁剪版 spec**

新建 `deploy/recipe-rag-tool-openapi.yaml`。

**为什么手写而不是用对方的 `/openapi.json`**：`ToolRegistry.expandOpenApi()` 把 spec 里
**每个** operation 都展开成一个工具，没有逐条勾选。喂全量文档会凭空多出
liveness / readiness / statistics 三个工具让模型乱调。手写还有个附带好处：不用改对方仓库。

```yaml
# 食谱 RAG 服务（recipe-rag-service）接入 Hify 用的裁剪版 OpenAPI 文档。
# 只保留两条真正给模型用的操作；健康检查与统计接口刻意不列（列了就会变成工具）。
# 用法：admin → 工具注册表 → 新建 OpenAPI 工具 → 把本文件全文粘进「OpenAPI 文档」框，
#      鉴权头填 X-API-Key = <RECIPE_RAG_API_KEY>。
# 上游契约来源：recipe-rag-service/docs/java-service-integration.md
openapi: 3.0.3
info:
  title: 食谱知识库
  version: "1.0"
servers:
  # 决定 baseUrl。RAG 跑宿主机、Hify server 跑容器，所以不能写 127.0.0.1（那是容器自己）。
  # 该 host 必须同时出现在 HIFY_TOOL_OPENAPI_ALLOWED_PRIVATE_HOSTS 里，否则被 SSRF 拦。
  - url: http://host.docker.internal:8000
paths:
  /v1/searches:
    post:
      operationId: searchRecipes
      summary: 按关键词或条件检索候选菜品清单
      description: >-
        用于「有哪些菜」「推荐几个简单的素菜」这类需要候选清单的问题，可按分类和难度筛选。
        返回每道菜的名称、分类、难度和一段摘录。注意摘录只有开头 300 字，不含完整做法步骤，
        所以用户问「某道菜具体怎么做」时不要用本接口，改用 askRecipe。
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              required: [query]
              properties:
                query:
                  type: string
                  description: 检索词，1-500 字
                top_k:
                  type: integer
                  description: 返回几条，默认 3
                  minimum: 1
                  maximum: 5
                filters:
                  type: object
                  description: 可选筛选条件
                  properties:
                    category:
                      type: string
                      description: 分类
                      enum: [荤菜, 素菜, 汤品, 甜品, 早餐, 主食, 水产, 调料, 饮品]
                    difficulty:
                      type: string
                      description: 难度
                      enum: [非常简单, 简单, 中等, 困难, 非常困难]
      responses:
        "200":
          description: 检索结果
  /v1/queries:
    post:
      operationId: askRecipe
      summary: 就某道菜或某个做法提问，返回完整答案
      description: >-
        用于「西红柿炒鸡蛋怎么做」这类需要完整食材、用量和操作步骤的问题。
        服务端会自己检索并生成完整回答，可能需要十几秒。一次只问一个问题。
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              required: [question]
              properties:
                question:
                  type: string
                  description: 用户的问题，1-500 字
      responses:
        "200":
          description: 完整回答与来源
```

> `top_k` 上限刻意收到 5（对方允许 10）：摘录只是候选清单，给模型 10 条 300 字摘录是纯 token 浪费。
>
> **实现时实测修正（2026-08-11，一次性探针）**：`OpenApiSpecParser.schemaProp()`
> **只保留每个字段的 `type` 与 `description`**，`enum` / `minimum` / `maximum` /
> 嵌套 `properties` 全部丢弃。所以原计划「写 enum 让模型不瞎编分类名」是错的——
> 模型压根看不到 enum。**取值约束必须用大白话写进 `description`**（能活下来的只有它）。
> 文件里 enum/minimum 仍保留，是给人读的。这条限制属解析器既有设计（T3a 轮），
> 不在本轮修，见 spec §7 已知限制第 6 条。

- [ ] **Step 2: 更新 `deployment.md` §5**

把「内网白名单（2026-07-15，T4b spec 重议）：**仅对 MCP 出站生效**——」这一句起、
到「…原「查 system_setting」预留因模块边界…改在 tool 模块配置收口。」为止的整段，
改为（保留原有理由，补上本轮的扩展与依据）：

```markdown
  内网白名单（2026-07-15 T4b spec 立，2026-08-11 外部 RAG 接入轮扩）：
  **对 MCP 出站与 OpenAPI 自定义工具出站生效**——
  `hify.tool.mcp.allowed-private-hosts` / `hify.tool.openapi.allowed-private-hosts`
  （yml/.env，精确 host、忽略大小写），命中即跳过禁内网校验，重定向禁令与超时不豁免；
  运维改配置+重启生效。判据是「URL 由谁控制」：MCP 地址与 OpenAPI 工具的 baseUrl
  （取自 admin 提交的 spec 的 `servers[0].url`）**都只有 admin 能写**，属受信输入；
  而 HTTP 请求节点 URL 任何成员可填、内置 HTTP 工具的 URL 由模型决定（提示注入可操纵）——
  **后两类维持无差别禁内网，且由 ArchUnit 规则「出站内网豁免只给OpenApi工具通道」焊死**
  （`LayerRulesTest`，规则守的是「谁能依赖 `OutboundOptions`」）。
  实现上，OpenAPI 工具走 `infra` 的 `OutboundHttpClient` 五参重载（四参入口维持无差别禁内网，
  签名不变即是行为不变的编译期保证），MCP 走 `McpClientFactory` 自己的白名单判断。
  同一段配置还外化了本通道的读超时 `hify.tool.openapi.read-timeout-ms`（默认 15000 = 与全局一致），
  给「后端还要再调一次 LLM」的自建服务（如外部 RAG）留出放宽空间。
  原「查 system_setting」预留因模块边界（SsrfValidator 在 infra 只依赖 common，
  system_setting 属 provider）放弃，改在 tool 模块配置收口。
```

- [ ] **Step 3: 更新 `CLAUDE.md`**

把「不做什么」列表里的 `- 外部知识库API对接` 一行改为：

```markdown
- 外部知识库API对接（**2026-08-11 澄清**：外部 RAG 服务经 tool 模块以自定义工具形态接入，
  不走 knowledge 模块、不做 dataset 级对接——理由见
  `docs/superpowers/specs/2026-08-11-recipe-rag-tool-design.md` §2。本条依然成立）
```

- [ ] **Step 4: 全量回归（逐条贴实录）**

```bash
cd server && mvn -B verify
```
Expected: `Tests run:` 总数 = 本轮之前的基线 + 6（Task 1 的 4 条 + Task 2 的 1 条 + Task 3 的 1 条规则），
`Failures: 0, Errors: 0`，EXIT=0。**含 `ModularityTests`**——
`tool` 依赖 `infra` 本就在白名单内，不应出现边界报错；若报错说明 `OutboundOptions`
放错了包，回 Task 1 查。

前端本轮零改动，不跑 `pnpm test`。

- [ ] **Step 5: Commit**

```bash
git add deploy/recipe-rag-tool-openapi.yaml \
        docs/architecture/deployment.md CLAUDE.md
git commit -m "docs: 外部 RAG 以 OpenAPI 工具接入——裁剪版 spec、白名单扩到 OpenAPI 通道、澄清 knowledge 边界"
```

---

### Task 6: 人工验收 + 自检手册入档

**Files:**
- Modify: `docs/self-check.md`（追加一节）

**Interfaces:**
- 无代码产出。本 Task 是唯一能证明"真的连通了"的环节——
  前五个 Task 全绿只证明我们自己的代码自洽，没证明能连上那个 Python 服务。

- [ ] **Step 1: 起 RAG 服务**

在 `/home/wang/playlab/rag/recipe-rag-service` 侧执行（对方文档 §16）：

```bash
export DEEPSEEK_API_KEY="<deepseek-key>"
export RECIPE_RAG_API_KEY="<自定一个足够长的随机串>"
conda run --no-capture-output -n recipe-rag-service \
  uvicorn recipe_service.api:app --host 0.0.0.0 --port 8000 --workers 1
```

**`--host 0.0.0.0` 不能省**：绑到 127.0.0.1 的话容器连不上，这是排障第一个要查的点。

自检：`curl -s http://127.0.0.1:8000/v1/readiness-checks`
Expected: `"status":"ready"` 且四项检查全 `true`。
红灯信号：`40002`（初始化失败，多半是模型或索引没加载）→ 先解决它再往下走。

- [ ] **Step 2: 配置并重启 Hify**

在 `deploy/.env` 里加：

```bash
HIFY_TOOL_OPENAPI_ALLOWED_PRIVATE_HOSTS=host.docker.internal
HIFY_TOOL_OPENAPI_READ_TIMEOUT_MS=60000
```

然后**重启服务**（memory `retrieval-threshold-tuned`：重启 = 重打包 + 换进程，
只重启容器不重新构建镜像会用到旧 jar）。

自检（确认配置真的被加载，而不是只 grep 了源文件）：

```bash
docker compose exec hify-server env | grep HIFY_TOOL_OPENAPI
```
Expected: 两行都在。
再验容器能解析宿主机：
```bash
docker compose exec hify-server getent hosts host.docker.internal
```
Expected: 输出一个私网 IP。红灯：无输出 → `extra_hosts` 没生效，回 Task 4。

- [ ] **Step 3: admin 注册工具**

管理控制台 → 工具注册表 → 新建 → 类型选 OpenAPI →
把 `deploy/recipe-rag-tool-openapi.yaml` 全文粘进文档框 →
鉴权头填 `X-API-Key` = Step 1 里设的 `RECIPE_RAG_API_KEY` → 先点**预览**。

Expected: 预览出**恰好 2 个** operation（`searchRecipes`、`askRecipe`），baseUrl 显示
`http://host.docker.internal:8000`。
红灯：出现 4 个以上 → 粘错成全量 `/openapi.json` 了；
`13001` 解析失败 → 检查 YAML 缩进与 `servers[0].url` 是否绝对地址。

保存并启用。

- [ ] **Step 4: 端到端问一句**

新建（或复用）一个对话应用，模式选 Agent，在工具配置里勾上这个工具，然后问：

> 西红柿炒鸡蛋怎么做？

Expected:
- 工具轨迹面板出现 `<工具名>__askRecipe` 的调用记录；
- 轨迹里的返回文本以 `HTTP 200` 开头，body 是对方的四字段信封（`code:0` + `answer` + `sources`）；
- 最终回答里**有完整操作步骤**（这正是 spec §3 论证必须接 `/v1/queries` 的那部分内容）。

再问一句"推荐几个简单的素菜"，Expected: 这次走 `searchRecipes`，返回候选清单。
（如果两句都走同一个工具，说明 spec 里的 `description` 区分度不够，回 Task 5 Step 1 调措辞。）

- [ ] **Step 5: 反向验证——白名单真的在守门**

把 `deploy/.env` 里的 `HIFY_TOOL_OPENAPI_ALLOWED_PRIVATE_HOSTS` 一行注释掉，重启，再问一次。

Expected: 工具轨迹里返回 `错误：目标地址禁止访问（内网/保留地址）：host.docker.internal`，
模型据此告知用户查不了。
**这一步是本轮的「故意搞错」验证**——它同时证明了两件事：白名单确实是放行的唯一原因，
且不配时系统默认是安全的。验完把配置改回去再重启。

- [ ] **Step 6: 写进自检手册**

在 `docs/self-check.md` 末尾追加一节 `## 2026-08-11 外部 RAG 服务接入（OpenAPI 工具形态）`，
按本文件已有小节的口吻，把 Step 1-5 的**命令 + 正确输出 + 红灯信号**整理进去，
并单列一段「已知限制」，把 spec §7 的五条（并发 1、限流 60/分、不重试、
64KB 截断可能吃掉 request_id、无 SSE）抄进去——
其中**并发 1** 要写清运维口径：先小范围试用、观察轨迹里 `30002` 的频率，
若成常态，正解是给 RAG 扩 worker，而不是在 Hify 侧排队。

- [ ] **Step 7: Commit**

```bash
git add docs/self-check.md
git commit -m "docs(self-check): 外部 RAG 接入自检——连通性、白名单反向验证与已知限制"
```

---

## 计划外事项（执行者禁做）

- 动 `knowledge` 模块任何文件（spec §2 已论证：它不是知识库）。
- 改 `OutboundHttpClient.send` 的四参签名，或让 `HttpNodeExecutor` / `HttpRequestTool`
  用上五参重载（spec 决策 3、ArchUnit 规则明令禁止）。
- 把白名单或超时挪进 `hify.outbound.http`（同上）。
- 接 `/v1/query-streams`（SSE，决策 13）、生成 `X-Request-ID`（决策 10）、
  加 Hify 侧并发信号量（决策 9）、加失败重试。
- 改 `hify.outbound.http.max-response-bytes`（决策 11：64KB 已够，实测菜谱全文约 2.5KB）。
- 把读超时配成对方文档建议的 180000（决策 7）。
- 改对方仓库 `recipe-rag-service` 的任何文件。
- push 到远程（由用户决定）。
