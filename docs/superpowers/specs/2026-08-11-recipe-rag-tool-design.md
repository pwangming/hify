# 外部 Python RAG 服务接入（食谱 RAG · OpenAPI 工具形态）设计

> 2026-08-11 · 状态：已拍板，待实现
> 起点 commit：`21d8bed`
> 外部服务：`recipe-rag-service`（FastAPI，`/home/wang/playlab/rag/recipe-rag-service`）
> 对方契约文档：该仓库 `docs/java-service-integration.md`

## 1. 背景与目标

用户自建了一个 Python 食谱 RAG 服务（BGE 向量 + FAISS + BM25 混合检索 + 父文档回填 +
DeepSeek 生成），希望接入 Hify。

**目标**：把它以**自定义工具**形态接进 tool 模块，让对话应用的 Agent 能调用它问食谱。

**非目标**：不把它做成 Hify 的"外部知识库"（理由见 §2），不改 knowledge 模块一行代码。

## 2. 为什么是「工具」而不是「知识库」

最初的直觉方案是给 knowledge 模块做一个可插拔检索层（`dataset` 加来源类型，
`RetrievalService` 抽策略）。**这条路被否掉**，三条硬理由：

1. **它没有知识库的形状。** 服务里就一个固定食谱库（323 父文档 / 1764 子块），
   没有 dataset 概念，`KnowledgeFacade.retrieve(datasetIds, query)` 的 `datasetIds` 无处映射。
2. **返回结构塞不进 `RetrievedChunk`。** `/v1/searches` 只回
   `{rank, dish_name, category, difficulty, excerpt, score}` —— 没有稳定的 chunk/document id，
   而 Hify 的来源卡片（`MessageSource`）与命中测试都依赖 id。更硬的是对方文档 §9.2 明写
   *"score 只用于同一次响应内排序，不应跨查询比较或作为稳定业务阈值"*，
   而 `RetrievalService.java:53` 做的第一件事就是 `score >= 0.4` 全局阈值过滤——
   那个 0.4 是 2026-07-11 专门跑评估集拍板的余弦相似度阈值。两套不可比的分数塞进同一个阈值，
   结果只能是"全被滤掉"或"阈值形同虚设"，两者都是错的。
3. **价值倒挂。** 这服务最值钱的是 `/v1/queries` 那条链路（意图路由、查询改写、缓存、
   DeepSeek 生成）。走知识库方案只能用 `/v1/searches`，等于把它降级成一个返回摘录的检索器。

反过来看，它对外暴露的是"问食谱 / 查食谱"两个**动作**，正好是 function calling 的形状。
所以工具化不是退而求其次，是本来就该这么接。

**边界结论**：`CLAUDE.md` 的「不做外部知识库API对接」**依然成立且不变**——
本轮接的是外部工具，不是外部知识库，不经过 knowledge 模块。这一点要在 CLAUDE.md 里点明，
避免下次翻旧账。

## 3. 必须接 `/v1/queries` 的实证

一个自然的省事想法是"只接 `/v1/searches`，让 Hify 自己的 LLM 用摘录生成答案"——
这样能同时躲开长超时和 DeepSeek 双重成本。**实测否掉了这个想法**：

`service.py:211` 写的是 `"excerpt": compact_content[:300]`，即父文档**前 300 字符**截断。
拿 `data/cook/dishes/vegetable_dish/西红柿炒鸡蛋.md` 实测：

| 项 | 值 |
|---|---|
| 父文档全文 | 830 字符 |
| excerpt 截断点 | 300 字符处 = 「## 计算」小节中段 |
| 丢失内容 | **整个「## 操作」小节（也就是做法步骤）** |

也就是说只接 `/v1/searches`，模型拿到的是"食材清单 + 用量换算"，答不了"怎么做"——
而"怎么做"正是食谱问答的核心问题。故 `/v1/queries` 必接。

## 4. 决策记录

| # | 决策点 | 结论 | 理由 |
|---|---|---|---|
| 1 | 接入形态 | OpenAPI 自定义工具，不走 knowledge | §2 三条理由 |
| 2 | 注册哪些 operation | 只注册 `/v1/searches` + `/v1/queries`，用**手写裁剪版 spec** 粘贴注册 | `ToolRegistry.expandOpenApi()` 把 spec 里**每个** operation 都展开成一个工具，没有逐条勾选。直接喂 FastAPI 全量 `/openapi.json` 会凭空多出 liveness/readiness/statistics 三个工具让模型乱调。手写 spec 还有个好处：**不用改对方仓库** |
| 3 | 内网白名单放哪 | 新增 `hify.tool.openapi.allowed-private-hosts`（tool 模块），**不放 infra** | 放进 `hify.outbound.http.*` 会让 HTTP 请求节点和内置 HTTP 工具一起获得内网访问能力，而那两类 URL 是**成员可填 / 模型可选**的（提示注入可操纵）——这正是 T4b 当初把白名单收窄到 MCP 的理由，必须保住 |
| 4 | `OutboundHttpClient` 怎么开口子 | 加 `OutboundOptions` record + `send()` 五参重载；**原四参签名一字不改** | HttpNodeExecutor / HttpRequestTool 一行不动 = 编译期保证它们行为不变，不需要靠"记得别传选项"来维持安全 |
| 5 | 豁免参数的形态 | 传 `Set<String> allowedPrivateHosts` 而非 `boolean skipSsrf` | 让"豁免了哪些 host"始终是**可审计的数据**，而不是一个能被随手置 `true` 的开关。与 `McpClientFactory.isAllowedPrivateHost()` 的既有姿态一致 |
| 6 | 防误用 | 新增 ArchUnit 规则：只有 `OpenApiToolCallback` 允许调用带 `OutboundOptions` 的重载 | 项目已有 `LayerRulesTest` 守卫风格；口子开了就得有门 |
| 7 | 读超时值 | `hify.tool.openapi.read-timeout-ms`，默认 `15000`（= 现全局值，即默认不改变任何行为）；本场景 `.env` 覆写为 **60000** | 对方文档建议 180s，**我们不采纳**：Agent 场景下用户正盯着流式输出等，而 `max-tool-iterations=5` 意味着最坏 180s×5 = 15 分钟挂起，体验上不可接受。60s 覆盖绝大多数 DeepSeek 生成；超了就报错，让模型兜底说人话 |
| 8 | 超时粒度 | per-channel（所有 OpenAPI 工具共用），不做 per-tool | 一期只有这一个 OpenAPI 工具，per-channel 是最简单直接的实现。升级路径：真出现第二个 OpenAPI 工具且超时诉求冲突时，再把超时挪进 tool 行的 spec（要动 DB + DTO + 前端，届时再付） |
| 9 | 并发=1 的应对 | **本轮不在 Hify 侧加信号量**，只做观察与运维口径 | 对方已有 2 秒槽位等待 + `30002` 返回；Hify 侧已有 `max-tool-iterations=5` 与每日 token 配额两道闸。加信号量必须先决定粒度（per-tool 要加 DB 字段），是过度设计的起点。见 §7 |
| 10 | `X-Request-ID` | 本轮不生成，延后 | 不传时 RAG 会自己生成 UUID 并回在响应体里，而 `OpenApiToolCallback` 把**完整响应体**返回给模型 → 进 Agent 轨迹落库 → 排障时能从轨迹里捞到 `request_id`。功能上不缺失 |
| 11 | `max-response-bytes` | **不改**，维持 64KB | 菜谱全文约 830 字符 ≈ 2.5KB UTF-8，`/v1/queries` 的答案 + sources 远不到 64KB。（这一条推翻了我在方案讨论阶段列的"卡点③"——当时没核实文档实际大小） |
| 12 | API Key 存哪 | 走既有 `authHeaders` 机制（AES 加密进 DB，主密钥在 `.env`） | 与供应商 API Key 同款。对方文档 §14.1 要求"环境变量或密钥系统管理、不入 Git"，DB 加密存储等价满足 |
| 13 | SSE | **不接** `/v1/query-streams` | OpenAPI 工具通道是同步 `send()` 拿完整 body，吃不了 `text/event-stream`。用户看到的流式来自 Hify 自己那层 LLM 的输出，RAG 调用是其中阻塞的一步——与内置 HTTP 工具、代码执行工具同构，可接受 |

## 5. 方案

### 5.1 infra：`OutboundOptions` + 重载

新增 record：

```java
/** 出站请求的按次覆写项。null 字段 = 沿用 OutboundProperties 全局值。 */
public record OutboundOptions(Set<String> allowedPrivateHosts, Integer readTimeoutMs) {
    public static final OutboundOptions DEFAULTS = new OutboundOptions(Set.of(), null);
}
```

`OutboundHttpClient` 的改动只有两点：

- 原 `send(method, url, headers, body)` 保留，方法体改为 `return send(method, url, headers, body, OutboundOptions.DEFAULTS);`
- 新五参重载承接原逻辑，两处按 options 分叉：
  - SSRF：`if (!hostAllowed(uri.getHost(), opts)) ssrfValidator.validate(uri.getHost());`
  - 超时：`Duration.ofMillis(opts.readTimeoutMs() != null ? opts.readTimeoutMs() : props.getReadTimeoutMs())`

**不豁免的东西**（与 MCP 白名单同款姿态）：`Redirect.NEVER`、scheme 白名单、
主机名非空校验、响应体截断——全部照旧生效。

### 5.2 tool：`OpenApiProperties`

照 `McpProperties` 抄一份，`@ConfigurationProperties(prefix = "hify.tool.openapi")`：

- `allowedPrivateHosts`（`List<String>`，默认空）
- `readTimeoutMs`（`int`，默认 `15000`）

`ToolRegistry` 构造函数注入它，在 `expandOpenApi()` 里把它组装成 `OutboundOptions`
传给每个 `OpenApiToolCallback`。

### 5.3 `OpenApiToolCallback`

构造函数多收一个 `OutboundOptions`，`call()` 里把 `http.send(...)` 换成五参版。其余不动
（含"任何失败返回错误文本、绝不抛"的既有契约）。

### 5.4 手写裁剪版 OpenAPI spec

admin 页面粘贴用（完整内容见实现计划 Task 5），要点：

- `servers[0].url` 决定 baseUrl，写 `http://host.docker.internal:8000`
- 两条 operation：`searchRecipes`（POST `/v1/searches`）、`askRecipe`（POST `/v1/queries`）
- `description` 要写清**什么时候用哪个**，否则模型会乱选：
  搜索用于"列出候选菜品/按分类难度筛选"，问答用于"具体怎么做"
- `top_k` 在 spec 里限死 `maximum: 5`（对方允许到 10，我们收窄——摘录本就只是候选清单，
  给模型 10 条 300 字摘录是纯 token 浪费）

### 5.5 部署侧

- `docker-compose.yml` 的 `hify-server` 加
  `extra_hosts: ["host.docker.internal:host-gateway"]`。Docker Desktop 会自动注入这个名字，
  但显式声明才不依赖运行时是不是 Desktop（纯 Linux Docker Engine 不注入）
- `deploy/.env.example` 加两个变量的注释样例

### 5.6 容器网络前提（实现前必须确认）

RAG 跑在**宿主机**（conda 环境，`0.0.0.0:8000`），Hify server 跑在**容器**里。
所以容器内的 `127.0.0.1:8000` 指向容器自己，必然连不上——必须用 `host.docker.internal`，
它解析成宿主网关 IP（私网段）→ 正好落进白名单要放行的场景。

同时对方文档 §16 的启动命令用的是 `--host 0.0.0.0`，满足从容器访问的前提；
若改成 `--host 127.0.0.1` 则容器连不上，这是排障时第一个要查的点。

## 6. 契约（Hify → RAG）

| 项 | 值 |
|---|---|
| baseUrl | `http://host.docker.internal:8000`（来自 spec 的 `servers[0].url`） |
| 鉴权 | `X-API-Key: <RECIPE_RAG_API_KEY>`（admin 页填，加密存 DB） |
| 用到的接口 | `POST /v1/searches`、`POST /v1/queries` |
| 不用的接口 | `/v1/liveness-checks`、`/v1/readiness-checks`、`/v1/statistics`、`/v1/query-streams` |
| 超时 | 连接 5s（全局）、读 60s（`.env` 覆写） |
| 重定向 | 不跟随（3xx 原样返回给模型） |
| 响应给模型的形态 | `"HTTP " + status + "\n" + body`（既有契约，含对方的四字段信封原文） |

## 7. 已知限制（写进文档，不写代码）

1. **并发入口 = 1**（对方文档 §1/§13）。Hify 是 20-50 人团队，Agent 一轮最多 5 次工具迭代。
   两个人同时问就可能撞 `30002`。本轮不加 Hify 侧信号量（决策 9），
   运维口径是：**先小范围试用，观察轨迹里 `30002` 的出现频率**；若成为常态，
   届时的正解是给 RAG 服务扩 worker，而不是在 Hify 侧排队。
2. **限流 60 请求/分钟**，且 `/v1/statistics` 也计入——我们不调它，所以不占额度。
3. **`30001` 的 `Retry-After` 我们不读、不重试**。模型会看到 `HTTP 429 + 信封`，
   由它决定是否换个说法再试。这符合对方文档 §13"不要让多层重试叠加"的要求。
4. **响应体 64KB 截断可能吃掉 `request_id`**（它在信封的最后一个字段）。
   实测远不到上限，但极端长答案时排障线索会丢。
5. **没有 SSE**，`/v1/query-streams` 用不上（决策 13）。
6. **`OpenApiSpecParser` 会丢弃 schema 的取值约束**（实现时用一次性探针实测确认）：
   `schemaProp()` 只保留每个字段的 `type` 与 `description`，`enum` / `minimum` / `maximum` /
   嵌套 `properties` 一律丢掉。后果是模型看不到「分类只能取这九个值」这类信息，
   会自己瞎编然后被上游以 `10001` 打回。**本轮的绕法**：把取值约束用大白话写进 `description`
   （唯一能活下来的字段）。这是解析器的既有设计（T3a 轮），影响的是**所有** OpenAPI 工具而不只是本轮；
   真要修是改 `schemaProp()` 让它透传 enum 与嵌套 properties，属独立的一小轮，本轮不做。

## 8. 测试计划

| 层 | 测什么 |
|---|---|
| `OutboundHttpClientTest` | ① 四参 `send` 仍对内网 host 抛 10001（回归，证明未破坏既有防线）② 五参 + 命中白名单 → 不抛、请求发出 ③ 五参 + 未命中白名单 → 仍抛 10001 ④ `readTimeoutMs` 覆写生效 |
| `OpenApiToolCallbackTest` | 既有用例全部改调五参 mock；新增一条：构造时传入的 `OutboundOptions` 被原样透传给 `send` |
| `LayerRulesTest` | 新规则：只有 `OpenApiToolCallback` 可调五参重载。**要故意搞错验证**——临时让 `HttpRequestTool` 调一次五参版，确认测试变红 |
| 手工验收 | admin 注册工具 → 预览出 2 个 operation → 建 Agent 应用绑该工具 → 问"西红柿炒鸡蛋怎么做" → 轨迹里能看到 `askRecipe` 调用与 RAG 的信封响应 |

不写 E2E 旅程：需要真实 RAG 服务在跑，CI 上没有；假桩化又只能测到我们自己的 mock。

## 9. 不做

- 不动 knowledge 模块任何文件
- 不做 per-tool 超时（决策 8）
- 不做 Hify 侧并发信号量（决策 9）
- 不生成 `X-Request-ID`（决策 10）
- 不接 SSE（决策 13）
- 不做失败重试
- 不把白名单能力扩到 HTTP 请求节点与内置 HTTP 工具（决策 3 的反面，明确禁止）

## 10. 影响文件清单

| 文件 | 动作 |
|---|---|
| `server/src/main/java/com/hify/infra/outbound/OutboundOptions.java` | 新增 |
| `server/src/main/java/com/hify/infra/outbound/OutboundHttpClient.java` | 加五参重载，四参委托 |
| `server/src/main/java/com/hify/tool/config/OpenApiProperties.java` | 新增 |
| `server/src/main/java/com/hify/tool/service/openapi/OpenApiToolCallback.java` | 构造多收 `OutboundOptions`，`send` 改五参 |
| `server/src/main/java/com/hify/tool/service/ToolRegistry.java` | 注入 `OpenApiProperties`，组装并传 options |
| `server/src/main/resources/application.yml` | 新增 `hify.tool.openapi` 段 |
| `server/src/test/java/com/hify/infra/outbound/OutboundHttpClientTest.java` | 新增 4 条 |
| `server/src/test/java/com/hify/tool/service/openapi/OpenApiToolCallbackTest.java` | 既有改签名 + 新增 1 条 |
| `server/src/test/java/com/hify/LayerRulesTest.java` | 新增 1 条规则 |
| `docker-compose.yml` | `hify-server` 加 `extra_hosts` |
| `deploy/.env.example` | 加 2 个变量样例 |
| `deploy/recipe-rag-tool-openapi.yaml` | 新增（admin 注册时粘贴的裁剪版 spec） |
| `docs/architecture/deployment.md` | §5 白名单表述：从"仅 MCP"改为"MCP + OpenAPI 工具"，并记录理由 |
| `CLAUDE.md` | 「不做什么」旁注：外部 RAG 以工具形态接入，不走 knowledge |
| `docs/self-check.md` | 追加一节 `## 2026-08-11 外部 RAG 服务接入（OpenAPI 工具）` |
