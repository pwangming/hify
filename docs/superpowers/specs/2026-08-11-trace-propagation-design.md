# 全链路 traceId 补齐（reactive 断点 + 出站透传）设计

> 2026-08-11 · 状态：已拍板，待实现
> 起点 commit：`81685fd`

## 1. 背景

上一轮把外部 Python RAG 接了进来，随之冒出「全链路日志」的需求：Python 侧要做链路日志，
需要 Java 传 `X-Request-ID`。核查现状时**顺带发现 Java 自己的链路先断了**——
而且断点不是设计缺口，是个有明确症状的 bug。

先说清楚一个常见误解：**全链路追踪不是把各服务日志汇聚到一起，而是让分散的日志能用同一个 ID 关联。**
两边各写各的日志，排障时拿同一个 ID 去两边 grep。日志聚合是另一回事（平台级），
`CLAUDE.md` 明确「不做第三方可观测性平台集成」，本轮也不做。

## 2. 现状核查（逐个读过代码）

已经完整的部分：

| 环节 | 实现 |
|---|---|
| HTTP 入口 | `TraceIdFilter` 生成 16 位十六进制 ID（或透传请求头 `X-Trace-Id`），写 MDC + 回写响应头 |
| 日志格式 | `application.yml:83` 的 pattern 带 `[%X{traceId:-}]` |
| 同步响应 | `Result` record 带 `traceId` 字段，取自 MDC |
| 前端 | `web/src/api/request.ts` 接住 `body.traceId` → `ApiError` → 系统级错误 console 打印 |
| `@Async` 链路 | `AsyncConfig` 挂 `MdcTaskDecorator`，覆盖用量落库、文档处理、重嵌 |
| Workflow 执行 | `WorkflowRunService.run` **同步**跑在请求线程，全程有 traceId |

## 3. 发现的两个问题

### 3.1 【真 bug】流式对话中途出错时，前端拿到的 traceId 是 null

`ConversationController.java:111`：

```java
return sse("error", new StreamPayloads.Error(code, msg, org.slf4j.MDC.get("traceId")));
```

代码**明确想**把 traceId 给前端，但它跑在 `onErrorResume` 里。用一次性探针实测
（Reactor 3.7.11，跑完即删）：

| 场景 | MDC traceId |
|---|---|
| 请求线程 | `abc123` ✓ |
| 订阅时同步出错（配额拦截、应用不可用） | `abc123` ✓ |
| `Schedulers.boundedElastic()` 内部（`ConversationService.java:150` 的落库） | **null** ✗ |
| 流中途出错的 `onErrorResume` | **null** ✗ |

也就是说：**流式对话中途失败（LLM 超时、断流、落库失败）时 traceId 丢失**——
恰恰是用户要报障的那一刻。同步接口不受影响。

连带影响：`appendAssistant` 在 boundedElastic 上发 `TokenUsedEvent`，而
`MdcTaskDecorator.decorate()` 是在**提交异步任务的那一刻**抓 MDC 快照的，
此刻已在 boundedElastic 线程上、快照本身就是空的。所以 SSE 路径下用量落库的日志也没有 traceId
（当前 `UsageEventListener` 没有日志语句，所以暂时看不出来，但一加日志就中招）。

### 3.2 【缺口】出站请求不带任何链路头

`OutboundHttpClient` 发出去的请求头里没有 `X-Trace-Id`/`X-Request-ID`。
不接外部服务时无所谓，接了就立刻显形。

对方文档 §3.2 说「强烈建议」传：不传时 RAG 自己生成 UUID 并回在响应体里，
所以功能不缺。上一轮 spec 决策 10 据此**故意延后**，理由是响应体会进 Agent 轨迹落库、事后可捞。

**那个理由有个洞**：请求超时、连接失败、5xx 被截断时，Java **拿不到响应体**，
也就拿不到 `request_id`——出故障的那一次，正好是关联不上的那一次。这就是本轮补上它的原因。

## 4. 决策记录

| # | 决策点 | 结论 | 理由 |
|---|---|---|---|
| 1 | reactive 断点怎么修 | `Hooks.enableAutomaticContextPropagation()` + 自写 `ThreadLocalAccessor`，注册进 `ContextRegistry` | `io.micrometer:context-propagation:1.1.3` 与 reactor 3.7.11 **已在 classpath**（传递依赖），零新依赖。已用探针实测：两处断点都恢复，且 `MDC.clear()` 后无残留 |
| 2 | 为什么不手工搬运 MDC | 否 | `coding-standards.md` §20 明写「跨线程传递 traceId 统一走 infra 提供的 MDC 装饰 executor，**禁止业务代码手工搬运**」。在 `ConversationService` 里到处 set/clear 直接违规 |
| 3 | 为什么不只包一层 Scheduler | 否 | 只能覆盖我们自己调 `subscribeOn` 的地方；Spring AI 底层 HTTP 客户端的线程覆盖不到。决策 1 是全局机制，一次到位 |
| 4 | 新 ID 还是复用 traceId | **复用 `TraceIdFilter` 的 traceId** | 它是 16 位十六进制，字符集天然满足对方要求的 `^[A-Za-z0-9._-]{1,64}$`，零转换。两边日志用同一个 ID 才叫全链路 |
| 5 | 一轮多次调用怎么区分 | 发**三个头**：`X-Trace-ID`（轮内不变）/ `X-Request-ID`（每次唯一）/ `X-Tool-Call-Sequence`（结构化序号） | 结构化字段优于让对方解析字符串后缀。跨仓库契约见 `docs/trace-contract-for-external-services.md` |
| 6 | 序号怎么算 | **扁平计数器**，一轮请求内每发生一次工具调用 +1；**不是** Agent iteration 索引 | `AgentChatService.java:54` 的循环内层还有一个 `for (ToolCall call : assistant.getToolCalls())`——模型一次可返回多个并行工具调用。按 iteration 索引取号会让并行调用撞号，恰是要避免的歧义 |
| 6b | 序号由谁生成 | **Agent 侧**（`AgentChatService`），不是出站层 | 只有 Agent 循环知道当前是第几次工具调用。出站层用随机后缀只能做到「可区分」，做不到「可定位」——这是评审时被指出的真问题，原方案（随机后缀）据此推翻 |
| 6c | 序号怎么传到出站层 | **MDC**（键 `toolCallSeq`），不改 `send` 签名 | `ToolCallback.call(String)` 是 Spring AI 固定签名，加不了参数；走 `ToolContext` 则要给 `OutboundHttpClient.send` 再加参数或塞进 `OutboundOptions`——后者是**按通道的配置**，塞按调用的上下文进去是概念混淆（上一轮刚立的边界）。MDC 本就是 Mapped **Diagnostic** Context，且 Task 1 之后能自动跨 reactive 线程 |
| 6d | 非工具出站怎么办 | 只发 `X-Trace-ID` + `X-Request-ID`（后缀 `x`+4位十六进制），**不发** `X-Tool-Call-Sequence` | workflow 的 HTTP 请求节点不是工具调用，没有 seq。`x` 前缀与数字 seq 永不冲突 |
| 6e | 加不加 `attempt` / 重试次数 | **不加** | 出站层当前零重试逻辑（上一轮 spec 明确不读 `Retry-After`、不重试、`Redirect.NEVER`），字段会恒为 1。评审提的三个场景经核查都不需要它：重复调用已被 seq 区分、SSE 断开重发是全新 traceId、超时重试逻辑不存在。将来加重试时新增 header 是**向后兼容的增量变更**，现在预留买不到东西。演进路径已写进契约文档 §4.1 |
| 7 | 哪些出站带这个头 | **全部**（HTTP 节点 / 内置 HTTP 工具 / OpenAPI 工具） | `X-Request-ID` 是通用惯例，传给不认识它的服务会被忽略、无害；值是随机十六进制、无 PII（符合对方文档 §3.2「不要放用户信息」）。统一带上，以后接任何服务都自动有关联能力 |
| 8 | MCP 出站带不带 | **不带**，本轮不动 | MCP 走 `McpClientFactory` 自己的传输层，与 `OutboundHttpClient` 是两条路。要带得改 MCP 传输构造，范围外 |
| 9 | 出站要不要记一行日志 | 要，`OutboundHttpClient` 记 `INFO` | 有这一行才能「Java 日志发现慢/错 → 拿 ID → 去对方日志 grep」。记 url 的 host+path、status、耗时、requestId；**不记请求体与响应体**（对方文档 §14.5 要求不记录完整问答） |
| 10 | 定时/启动任务的 traceId | **本轮不做** | `@Scheduled` / `ApplicationReadyEvent` 任务（分区维护、僵尸重置、文档自愈）日志是 `[]`。不属于任何请求链路，不算 bug；补法简单（方法开头 `MDC.put` 一个 `cron-xxx-时间戳`），但与本轮两个问题无关，避免范围膨胀 |
| 10b | 流式失败要不要记服务端日志 | **要**（验收时追加，用户拍板批准偏离原计划） | 验收阶段发现：流式中途失败在服务端**完全静默**——`toErrorSse` 只组装负载不打日志、异常被 `onErrorResume` 吞掉、到不了全局异常处理器。结果是用户拿 traceId 报障、服务器上 grep 不到任何东西，与本轮「全链路可追踪」的目标直接冲突（只修了前端拿到 ID 这一半）。故在 `toErrorSse` 补一行：BizException→warn 不打栈（已分类的预期失败），其余→error 打栈 |
| 11 | 日志聚合平台 | 不做 | `CLAUDE.md` 已定「不做第三方可观测性平台集成」。本轮只做 ID 关联 |

## 5. 方案

### 5.1 infra：`TraceIdAccessor` + 全局开关

新增 `infra/web/TraceIdAccessor.java`（20 行，实现 `ThreadLocalAccessor<String>`，读写 MDC 的 `traceId` 键），
在一个 `@Configuration` 的 `@PostConstruct` 里注册并开启：

```java
ContextRegistry.getInstance().registerThreadLocalAccessor(new TraceIdAccessor());
Hooks.enableAutomaticContextPropagation();
```

不动 `TraceIdFilter`、不动 `MdcTaskDecorator`、不动 `ConversationService` 一行业务代码。

### 5.2 infra：出站带 `X-Request-ID` + 记一行日志

`OutboundHttpClient.send()` 里：

- 取 `MDC.get("traceId")`；为空（定时任务等无请求上下文）则**不加这个头**（不伪造 ID）
- 非空则发 `X-Trace-ID: <traceId>`
- 再取 `MDC.get("toolCallSeq")`：有值（Agent 工具调用）→ `X-Request-ID: <traceId>-<seq>`
  且 `X-Tool-Call-Sequence: <seq>`；无值（workflow HTTP 节点等）→
  `X-Request-ID: <traceId>-x<4位随机十六进制>`，不发序号头
- 请求结束记一行 INFO：`requestId`、`method`、host+path、`status`、耗时

**出站层不维护任何跨请求状态**：序号由 Agent 侧算好放进 MDC，出站层只读不写（决策 6b/6c）。

**已有的鉴权头不受影响**：`X-Request-ID` 与 `authHeaders` 是不同的键，`LinkedHashMap` 合并不冲突。
若调用方自己传了同名头，以调用方的为准（不覆盖）。

### 5.3 不改的东西

`TraceIdFilter`、`MdcTaskDecorator`、`AsyncConfig`、`Result`、前端、`ConversationService`——全部不动。
3.1 的 bug 由 5.1 的全局机制自动修好，这正是选决策 1 而非手工搬运的价值。

**唯一例外（验收阶段追加，决策 10b）**：`ConversationController.toErrorSse` 补一行错误日志。
这是原计划明令禁止改的文件，偏离经用户拍板批准。同时补上该文件此前**零覆盖的错误路径测试**
（`ConversationControllerTest.流式中途出错_error事件带业务码与traceId`）——
注意那条测试守的是「负载形状」而非「跨线程传播」（mock 的 Flux 无 subscribeOn、不跨线程边界；
传播由 `TraceIdPropagationTest` 守），测试注释里已写明，避免后人误读其保证范围。

## 6. 风险与已知边界

1. **计数器状态放在哪** —— 演进痕迹，留作记录：初版打算在**出站层**维护
   `Map<traceId, counter>`，被否（只增不减 = 内存泄漏，清理要反向耦合进 `TraceIdFilter`）；
   改为出站层随机后缀，又被评审否（随机值只能「可区分」不能「可定位」）。
   最终方案把序号放回**唯一知情者** Agent 循环——那里序号是循环内的局部变量，
   天然随请求结束消失，既不泄漏也可定位。**状态该放在天然知道它的那一层。**
2. **`AgentChatService` 需要在业务代码里 `MDC.put/remove`**（决策 6c）。
   `coding-standards.md` §20 禁的是「手工搬运 traceId 跨线程」，放诊断上下文不算违规，
   但属擦边——须在 §20 里写明这条例外，且 `finally` 必须 remove（线程复用会串味）。
3. **`Hooks.enableAutomaticContextPropagation()` 是全局钩子**，影响所有 Reactor 链路（含 Spring AI 的流式调用）。
   有一定性能开销，但本项目规模下可忽略。风险在于它改变全局行为，
   所以回归必须**跑全量**（尤其 SSE 相关测试），不能只跑新增测试。
4. **三个链路头会发给任何 HTTP 节点/内置 HTTP 工具指向的外部地址。** 值是随机十六进制、无 PII，
   评估为可接受（决策 7）。若将来接入对隐私极敏感的外部方，可按通道收窄。
5. **不覆盖 MCP 出站**（决策 8）。

## 7. 测试计划

| 层 | 测什么 |
|---|---|
| 新 `TraceIdPropagationTest` | ① boundedElastic 内部能读到 traceId ② 流中途出错的 `onErrorResume` 能读到 traceId ③ **反向**：不注册 accessor / 不开 hook 时读不到（证明修复真的是它起的作用，而不是碰巧） |
| `OutboundHttpClientTest` | ① 有 traceId + seq → 三个头齐全且 `X-Request-ID = <trace>-<seq>` ② 有 traceId 无 seq → 只发两个头、后缀为 `x`+4位十六进制 ③ 无 traceId（MDC 空）→ **一个头都不发**，不伪造 ④ 调用方自传同名头时不被覆盖 |
| `AgentChatServiceTest` | ① 一次 iteration 内两个并行工具调用拿到 seq=1 和 seq=2（**不是**都等于 iteration 索引）② 跨 iteration 继续递增 ③ 循环结束后 MDC 里的 `toolCallSeq` 被清干净 |
| 手工验收 | 流式对话中途制造一次错误（停掉 provider 或改坏 base-url），看前端 SSE error 负载里 traceId **不再是 null**；再问一次食谱，`docker compose logs` 里能看到出站 INFO 行，拿其中 requestId 去 RAG 日志里 grep 得到 |

## 8. 不做

- 不做定时/启动任务的 traceId（决策 10）
- 不做 MCP 出站透传（决策 8）
- 不做日志聚合平台（决策 11）
- **完全不改 `TraceIdFilter`**（决策 6 消除了改它的唯一理由）
- 不动前端

## 9. 影响文件清单

| 文件 | 动作 |
|---|---|
| `server/src/main/java/com/hify/infra/web/TraceIdAccessor.java` | 新增 |
| `server/src/main/java/com/hify/infra/web/TracePropagationConfig.java` | 新增（注册 accessor + 开 hook） |
| `server/src/main/java/com/hify/infra/outbound/OutboundHttpClient.java` | 加三个链路头 + 出站日志 |
| `server/src/main/java/com/hify/conversation/service/AgentChatService.java` | 工具调用前后写/清 MDC 的 `toolCallSeq` |
| `server/src/test/java/com/hify/conversation/service/AgentChatServiceTest.java` | 新增 3 条（并行调用不撞号） |
| `docs/trace-contract-for-external-services.md` | 新增（交付给外部服务的跨仓库契约） |
| `server/src/test/java/com/hify/infra/web/TraceIdPropagationTest.java` | 新增 |
| `server/src/test/java/com/hify/infra/outbound/OutboundHttpClientTest.java` | 新增 4 条 |
| `docs/architecture/coding-standards.md` | §20 补「reactive 链路由自动上下文传播覆盖」 |
| `docs/architecture/deployment.md` | 运维矩阵补「跨服务排障：拿 traceId 两边 grep」 |
| `docs/self-check.md` | 追加一节 |
