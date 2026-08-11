# Hify → 外部服务 的链路追踪契约

> 2026-08-11 拍板 · 适用于 Hify 出站调用的所有外部 HTTP 服务（当前：食谱 RAG `recipe-rag-service`）
> 本文是**跨仓库契约**，Hify 侧实现见 `docs/superpowers/specs/2026-08-11-trace-propagation-design.md`

## 0. 一句话说清目的

**不是把两边日志汇聚到一起，而是让两边各自的日志能用同一个 ID 关联。**
两边各写各的日志、各自落盘；排障时拿同一个 ID 去两边 `grep`。
Hify 不做日志聚合平台，也不要求外部服务上报日志。

## 1. Hify 会发出的三个请求头

每次出站 HTTP 调用，Hify 会带上：

| Header | 是否必然存在 | 示例 | 含义 |
|---|---|---|---|
| `X-Trace-ID` | 有请求上下文时必带 | `a1b2c3d4e5f6a7b8` | **一次用户请求内恒定不变**。用它查整条链路 |
| `X-Request-ID` | 同上 | `a1b2c3d4e5f6a7b8-2` | **每次出站调用唯一**。用它定位单次调用 |
| `X-Tool-Call-Sequence` | **仅** Agent 工具调用时带 | `2` | 本次是这轮请求里第几次工具调用，从 `1` 开始 |

三者都满足 `^[A-Za-z0-9._-]{1,64}$`。

### 1.1 什么时候三个头都没有

Hify 的定时任务、启动自愈任务没有 HTTP 请求上下文，MDC 里没有 traceId。
**这种情况下 Hify 一个头都不发，绝不伪造 ID。**
外部服务应当照常工作（按自己的规则生成 request_id），不得因为缺头而报错。

### 1.2 `X-Tool-Call-Sequence` 何时缺席

只有 **Agent 的工具调用**才有这个头。以下出站**不带**它：

- Workflow 的 HTTP 请求节点
- 将来任何非工具调用的出站

此时 `X-Request-ID` 的后缀改用 `x` + 4 位十六进制（见 §2.2），与数字 seq 永不冲突。

## 2. 三个头的生成规则（Hify 侧，供理解，不需要外部服务实现）

### 2.1 `X-Trace-ID`

Hify 入站过滤器为每个 HTTP 请求生成的 16 位十六进制串；若上游（网关等）已带
`X-Trace-Id` 请求头则沿用。**一次用户请求内全程不变**，Hify 自己的每一行日志都带它。

### 2.2 `X-Request-ID`

格式固定为 `<X-Trace-ID>-<后缀>`：

| 场景 | 后缀 | 完整示例 |
|---|---|---|
| Agent 工具调用 | 十进制序号，与 `X-Tool-Call-Sequence` **完全相同** | `a1b2c3d4e5f6a7b8-2` |
| 非工具调用 | `x` + 4 位十六进制随机 | `a1b2c3d4e5f6a7b8-x3f7a` |

> **外部服务不要去解析这个字符串**。要 trace 就读 `X-Trace-ID`，要序号就读
> `X-Tool-Call-Sequence`。格式在此写明只是为了让人看日志时一眼能认出归属。

### 2.3 `X-Tool-Call-Sequence`

**扁平计数器**，在一轮用户请求内从 `1` 开始，每发生一次工具调用 +1。

关键点：它**不是** Agent 的 iteration 序号。Hify 的 Agent 循环里，模型一次可以返回多个
并行工具调用，因此：

```
一轮用户请求  X-Trace-ID = a1b2c3d4e5f6a7b8
├─ iteration 1
│    ├─ 调用 searchRecipes   seq=1   X-Request-ID = a1b2c3d4e5f6a7b8-1
│    └─ 调用 askRecipe       seq=2   X-Request-ID = a1b2c3d4e5f6a7b8-2   ← 同一 iteration
└─ iteration 2
     └─ 调用 askRecipe       seq=3   X-Request-ID = a1b2c3d4e5f6a7b8-3
```

## 3. 外部服务需要做的事

### 3.1 校验

三个头都按 `^[A-Za-z0-9._-]{1,64}$` 校验。**校验失败或缺失时不要报错**，
按你自己的规则生成一个 request_id 继续处理即可（与当前 `recipe-rag-service` 的行为一致）。

`X-Tool-Call-Sequence` 额外要求是正整数；不满足就当作没有这个头。

### 3.2 日志

**每条日志行同时带上 `trace_id` 与 `request_id`**，有 `tool_call_sequence` 时一并带上。
这样：

- 拿 `trace_id` grep → 看到 Hify 这一轮请求触发的**全部**调用
- 拿 `request_id` grep → 精确定位**某一次**调用

### 3.3 响应回传

在**普通响应**与**错误响应**的信封里回传：

```json
{
  "code": 0,
  "message": "query completed",
  "data": { },
  "request_id": "a1b2c3d4e5f6a7b8-2",
  "trace_id": "a1b2c3d4e5f6a7b8"
}
```

同时写回响应头 `X-Request-ID` 与 `X-Trace-ID`。

> 信封新增 `trace_id` 是本契约唯一需要外部服务改动数据结构的地方。
> Hify 目前把整个响应体原样交给模型并落进 Agent 轨迹，多一个字段无副作用。

**SSE 场景**：Hify 当前**不消费**外部服务的 SSE 接口（出站工具通道是同步取完整
响应体），所以 SSE 事件里回传与否不影响 Hify。若外部服务自己有别的 SSE 消费方，
按同样规则带上即可。

### 3.4 不要做的事

- **不要解析 `X-Request-ID` 的后缀**来推导 trace 或 seq —— 用专门的头。
- **不要**把 `X-Trace-ID` 当作幂等键。它在一轮请求内对多次调用是相同的，
  用它去重会把合法的多次调用误判为重复。要幂等键请用 `X-Request-ID`。
- **不要**假设 `X-Tool-Call-Sequence` 连续。若某次工具调用没有走到你这个服务
  （调的是别的工具），你看到的序号就会跳号——这是正常的。

## 4. 刻意不做的事（及将来怎么加）

### 4.1 没有 `attempt` / 重试次数字段

Hify 出站层**当前零重试逻辑**：不读 `Retry-After`、不自动重试、不跟随重定向
（这是刻意的——外部服务文档也要求"不要让多层重试叠加"）。所以重试次数恒为 1，
加这个字段等于给不存在的场景建模。

**将来若 Hify 加入重试**，约定如下（现在只是留下路径，不实现）：

- 新增头 `X-Attempt`，值为正整数，首次为 `1`
- `X-Request-ID` 变为 `<trace>-<seq>-r<attempt>`，首次仍为 `<trace>-<seq>`（不带 `-r1`，保持向后兼容）

新增 header 是向后兼容的增量变更，外部服务届时再支持即可，不需要现在预留。

### 4.2 不覆盖 MCP 出站

Hify 的 MCP 工具走另一条传输链路（MCP SDK 自带 HTTP 客户端），不经过统一出站层，
本契约暂不覆盖。

### 4.3 不做日志聚合

见 §0。Hify 不会把外部服务的日志拉过来重打一遍——那样只会让日志翻倍、
时间戳错乱，且请求失败拿不到响应时反而什么都没有。

## 5. 排障示例

用户报障时会提供 traceId（Hify 前端在系统级错误里展示/打印它）。然后：

```bash
# 1. Hify 侧：看这轮请求发生了什么
docker compose logs hify-server | grep a1b2c3d4e5f6a7b8

# 2. 找到出站那几行，形如：
#    出站 POST host.docker.internal/v1/queries status=200 cost=8231ms requestId=a1b2c3d4e5f6a7b8-2

# 3. 外部服务侧：拿 requestId 精确定位那一次调用
grep a1b2c3d4e5f6a7b8-2 <外部服务日志>

# 或拿 traceId 看这轮请求触发的全部调用
grep a1b2c3d4e5f6a7b8 <外部服务日志>
```

**请求超时或连接失败时**，Hify 拿不到响应体、也就拿不到外部服务自己生成的 ID——
这正是本契约要求 Hify **主动下发** ID 而不是事后从响应里读的原因。
那种情况下 Hify 日志里仍有 `requestId=`，拿它去外部服务日志里查，
能判断请求究竟有没有到达对方。
