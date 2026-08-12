# 单体工程基础答疑笔记

> **这份文档不是规范。** 它是一次答疑对话的整理，讲的是"单体项目的通用工程常识"，
> 用 Hify 当活教材。判断"现在应该怎么做"一律以 `architecture/` 和根目录 `CLAUDE.md` 为准；
> 本文与它们冲突时，以它们为准。
>
> 最后一章「本项目监控落地清单」是**可执行的行动项**，基于 2026-08-12 对代码的实地盘点。

## 目录

1. [模块边界是怎么管的](#1-模块边界是怎么管的)
2. [Facade 是什么](#2-facade-是什么)
3. [并发：虚拟线程与 JDK 8 的对比](#3-并发虚拟线程与-jdk-8-的对比)
4. [单体能撑多少并发](#4-单体能撑多少并发)
5. [性能瓶颈与优化顺序](#5-性能瓶颈与优化顺序)
6. [进程、实例、jar：部署形态](#6-进程实例jar部署形态)
7. [单实例 / 同机多实例 / 多机多实例](#7-单实例--同机多实例--多机多实例)
8. [Redis 是什么，能干什么](#8-redis-是什么能干什么)
9. [登录态：Session / SSO / JWT](#9-登录态session--sso--jwt)
10. [监控体系：日志为什么不够](#10-监控体系日志为什么不够)
11. [★ 本项目监控落地清单](#11--本项目监控落地清单)

---

## 1. 模块边界是怎么管的

### 1.1 根本困难

Java 的访问控制只有 `public` / `protected` / 包私有 / `private` 四档，而且**跨包调用必须 `public`**。
一旦 `public`，全世界都能调。**Java 语言本身没有"只给某几个包看"的能力**，所以边界必须靠外挂机制。

### 1.2 三道闸门

**闸门一：白名单声明（Spring Modulith）**

每个模块的 `package-info.java` 声明自己允许依赖谁：

```java
@org.springframework.modulith.ApplicationModule(
        allowedDependencies = {
                "app::api", "provider::api", "knowledge::api",
                "tool::api", "usage::api", "common", "infra"
        }
)
package com.hify.conversation;
```

`"knowledge::api"` 中的 `::api` 是**具名接口**（`@NamedInterface("api")`）——只能碰 knowledge 的 api 包。

`common` / `infra` 声明为 `Type.OPEN`（全部内容对所有人开放），因为它们是全项目共用的"公共词汇表"，
没有"内部实现"一说。

**闸门二：测试强制（真正的牙齿）**

`server/src/test/java/com/hify/ModularityTests.java`：

```java
static final ApplicationModules modules = ApplicationModules.of(HifyApplication.class);

@Test
void 模块依赖白名单与无循环() {
    modules.verify();   // 校验白名单、api 暴露面、无循环（DAG）
}
```

**关键**：越界 import 能编译、能运行、功能正常，但这个测试会红，CI 会拦。
**边界不靠自觉，靠红灯。**

另有 `LayerRulesTest`（ArchUnit）管模块内分层：`@Transactional` 只准在 service 层、
mapper 只准被 service 注入、controller 不准碰 entity、api 包不准依赖实现。

**闸门三：依赖方向表**

`architecture/code-organization.md` 第 1 节的总表规定谁能依赖谁，依赖图必须是 DAG。
加新依赖的流程：**先改表 → 再改 `package-info.java` → 最后写代码**。顺序反了规矩就废了。

### 1.3 包结构决定边界能否被表达

这是传统项目和模块化单体最直观的差异：

| | 传统项目：按技术分层 | Hify：按业务模块 |
|---|---|---|
| 结构 | `controller/` `service/` `dao/` 各一个大包，所有业务混在里面 | `knowledge/` `conversation/` 各含自己的完整分层 |
| 能表达"A 不许调 B"吗 | ❌ **不能**——它们是同一个包里的邻居 | ✅ 能，工具才有地方下嘴 |

> **包结构不是审美问题，它决定了你的边界能不能被表达、能不能被强制。**

### 1.4 跨模块调用的两种正规姿势

**姿势 A：Facade 接口**（同步，"你帮我做件事并给我结果"）

**姿势 B：Spring 事件**（异步，"我通知你发生了什么"）

事件的四条规矩：
- 事件 record 定义在**发布方**的 `api/event/`；
- **例外**：被 usage 消费的计量事件（`TokenUsedEvent`）放 `common.event`。
  因为 conversation 已依赖 usage（调 `checkQuota`），事件放 conversation 的 api 里会让
  usage 反向依赖 conversation 而**成环**，`verify()` 直接红灯；
- 必须**在发布方的事务方法内**发布，否则 `AFTER_COMMIT` 监听根本不触发（本项目真因此丢过计量数据）；
- 监听方用 `@TransactionalEventListener(AFTER_COMMIT)` + `@Async`。

配套三条铁律：
- 一个 `@Transactional` 方法内**禁止写两个模块的数据**；
- `@Transactional` 内**禁止 LLM 调用和任何外部 HTTP**（见第 5 章）；
- 依赖图必须无环。

### 1.5 为什么值得这么折腾

**让"改一处崩一片"变得不可能。**

半年后要改 knowledge 的检索逻辑，最想知道"改这个会影响谁"。因为边界是强制的，
答案永远确定：只可能影响 `KnowledgeFacade` 那 2 个方法的调用方。
没有边界的项目里，这个答案是"不知道，全局搜一遍祈祷别漏"。

---

## 2. Facade 是什么

### 2.1 中文名

| 译名 | 出处 |
|---|---|
| **外观模式** | GoF《设计模式》中文版**官方译名**（书面、面试标准答案） |
| **门面模式** | 业界口语习惯，中文技术圈更常用 |

本项目文档统一用「门面」。

### 2.2 定义

**Facade = 建筑物的正立面。给一堆复杂的内部东西，装一个统一的、简单的对外入口。**

出自 1994 年 GoF 书，比 Spring 早近十年。**是设计模式，不是框架能力。**
实现它只需要：类、方法、（可选的）接口——**JDK 1.0 就够**。

GoF 原版的 Facade 甚至不需要 Java 的 `interface` 关键字（定义里的 "interface" 指"对外暴露面"
这个抽象概念，不是语法）。本项目拆成接口 + 实现两个文件是**额外**要求，为的是把契约和实现
放进不同的包，好让 Modulith 划边界。

### 2.3 用真实数据看这个"藏"字

`knowledge` 模块内部有 **11 个 service 类**（DatasetService、DocumentService、TextChunker、
ReembedService、RetrievalService……），而 `conversation` 能看到的只有：

```java
public interface KnowledgeFacade {
    List<RetrievedChunk> retrieve(List<Long> datasetIds, String query);
    void validateDatasetIds(List<Long> datasetIds);
}
```

**11 个类 → 2 个方法。**

更精细的一层：内部 `RetrievalService` 有 3 个 public 方法（2 参 / 4 参 / retrieveTest），
Facade **只暴露 2 参那个**。接口注释写明了原因：

> topK/相似度阈值是 knowledge 内部的全局配置，**调用方不需要也不应该看见**。

——藏起来，你才能随时改（检索阈值 0.3→0.4 那次调优就是这么零成本完成的）。

### 2.4 为什么 Service 不拆接口、Facade 必须拆

判断标准只有一条：**对面有没有需要隔离的真实边界。**

| | Service | Facade |
|---|---|---|
| 谁调用 | 本模块内部 | **其他模块** |
| 有边界吗 | 没有，自家人 | **有，模块边界** |
| 拆接口有收益吗 | 没有，纯空壳 | **有，接口在闸门外、实现在闸门内** |

不拆接口的话，`KnowledgeFacadeImpl` 就得整个放进 `api/` 包，它 import 的 mapper、entity
就全跟着暴露了——ArchUnit 的 `api包不依赖实现` 规则直接红灯。

传统"Service 必须拆接口"的两个理由今天都已失效：
Spring AOP 默认走 CGLIB 能代理具体类；Mockito 早能 mock 具体类。

### 2.5 三条硬约束

1. **一个模块最多一个 Facade**（Modulith 强制）——门只能有一个，才叫门面。
2. **签名只能用 `api/dto` 的 record、`common` 类型、JDK 类型**。
   绝不能出现 Entity——否则改个数据库字段会崩一片别的模块，边界名存实亡。
3. **例外**：provider 暴露 `ChatClient`/`EmbeddingModel`，tool 暴露 `ToolCallback`
   （Spring AI 类型是全项目共享的技术词汇，包一层自己的 DTO 无意义）。

### 2.6 常见误解

| 误解 | 澄清 |
|---|---|
| "Facade 就是转发器，多余的一层" | 它是**契约**。内部随便改，只要签名不变外面零感知 |
| "跨模块调用有性能损耗吗" | **零损耗**，就是一次普通 Java 方法调用，没有网络、没有序列化 |
| "Facade 是微服务的前身吧" | 可以是，但别为这个而做。做它的理由是"现在就让改动半径可控" |

### 2.7 框架到底给了什么

**Facade 是你自己实现的，框架只负责在你违反它的时候拍你一巴掌。**

| 事情 | 谁做 | 需要什么 |
|---|---|---|
| Facade 模式本身 | **你自己写**（interface + class） | JDK 1.0 起，任何版本 |
| 自动装配实例 | Spring（可选，能手动 new 替代） | Spring 2.5+ |
| **检测越界并让 CI 红灯** | **Spring Modulith / ArchUnit** | 这个替代不了 |

本项目的 `KnowledgeFacade.java` 只 import 了 `java.util.List`，**零注解、零框架依赖**——
纯 Java。框架痕迹只有实现类上的一个 `@Service`。

JDK 8 重写的话，**唯一要改的是 DTO**：`record` → 手写不可变类（多敲 30 行），语义完全一样。

（JDK 21 在本项目是为了**虚拟线程**，跟 Facade 无关。顺带白拿 record 等语法糖。）

---

## 3. 并发：虚拟线程与 JDK 8 的对比

### 3.1 先澄清一个精确点

> **虚拟线程不会让计算变快，它解决的是"等待很廉价"。**

- CPU 密集（算圆周率）：开 1 万个虚拟线程比 8 个平台线程还慢
- IO 密集（等 LLM 回复 20 秒）：起飞

Hify 是极端 IO 密集场景，99.9% 时间在等模型吐字，所以收益极大。**用错场景就没收益。**

### 3.2 JDK 8 的做法：一请求一线程 + 线程池

```java
ExecutorService pool = Executors.newFixedThreadPool(200);   // Tomcat 默认 maxThreads
pool.submit(() -> {
    String answer = callLLM(question);   // 阻塞 20 秒，线程杵在这
});
```

工具箱（JDK 5~8 就有，**至今仍在用**）：`ExecutorService`、`synchronized`/`ReentrantLock`、
`ConcurrentHashMap`、`AtomicInteger`、`CountDownLatch`、**`Semaphore`**、`ForkJoinPool`、
`CompletableFuture`。

> 注意 `Semaphore` 就在这个列表里——本项目 Bulkhead 限流的本质就是 JDK 5 的信号量。
> **虚拟线程替换的只是"线程从哪来"，并发工具箱一件没换。**

### 3.3 为什么会撞墙

平台线程 1:1 映射 OS 线程，很贵：每个约 1MB 栈、创建/切换要陷入内核。
所以上限就是几百到几千，Tomcat 默认 200。

```
50 个用户同时提问 → 50 个线程卡在 callLLM()，CPU 占用 0%，位置死死占着
→ 再来几百个请求（哪怕只是点管理页面）→ 200 个线程耗尽 → 整个应用假死
```

**最狠的一点：连登录页都打不开了。** 50 个人聊天把所有功能都拖垮。

**根本矛盾**：线程在"等"的时候不消耗 CPU，却消耗着最稀缺的线程配额。JDK 8 模型下无解。

### 3.4 JDK 8 的逃生路：异步 / 响应式

```java
// CompletableFuture 写法
return CompletableFuture
    .supplyAsync(() -> saveUserMessage(question, userId), dbPool)
    .thenCompose(msgId -> retrieveKnowledge(question)
        .thenCompose(chunks -> callLLM(buildPrompt(chunks, question))
            .thenCompose(answer -> saveAnswer(msgId, answer))))
    .exceptionally(ex -> { log.error("失败", ex.getCause()); return null; });
```

**代价（不只是难看）**：

1. **调试地狱**：栈跟踪是一堆 `ForkJoinPool-worker-3` 里的 lambda，看不出业务调用链
2. **`try/catch` 和 `for` 失效**：得用 `.exceptionally()` 这套 API 重新表达控制流
3. **`ThreadLocal` 全线崩溃** ⚠️ 对本项目致命：traceId(MDC)、事务上下文、`CurrentUserHolder`
   全基于 ThreadLocal，异步一跳线程就丢
4. **有毒性**：一个方法返回 `CompletableFuture`，所有调用方一路传染到 Controller

这就是 `llm-resilience.md` 写"**不上 WebFlux**"的原因。

### 3.5 虚拟线程消解了这个两难

JDK 21 的虚拟线程由 JVM 调度，不再 1:1 绑定 OS 线程：
- 栈在**堆**上，初始几百字节，按需增长 → 开几十万个都行
- **遇到阻塞 IO 自动"卸载"（unmount）**，把 OS 线程还回去，IO 完成再"挂载"回来

50 个等 LLM 的请求，**一个 OS 线程都不占**，底层可能只用 4 个（约等于核数）。

**而这个卸载/挂载是 JVM 在方法内部偷偷做的，你的代码一个字都不用改。**

```yaml
spring:
  threads:
    virtual:
      enabled: true       # 就这一行
```

### 3.6 演进表

| 时代 | 并发模型 | 承载 | 代价 |
|---|---|---|---|
| JDK 1.0~4 | 裸 `new Thread()` | 几百 | 手工管理 |
| **JDK 5~8** | **线程池 + 一请求一线程** | **几百** | 简单直白，但**阻塞任务会打满** |
| JDK 8 + Netty/Reactor | 异步回调 | 几万 | **可读性、调试、ThreadLocal 全牺牲** |
| **JDK 21** | **虚拟线程** | **几十万** | 几乎没有（两个小坑） |

### 3.7 两个必须守的坑

- **长临界区用 `ReentrantLock`，不要 `synchronized`** ⚠️
  JDK 21 里虚拟线程在 `synchronized` 块中阻塞会 **pinning（钉住）**，卸载不了，
  退化成占着 OS 线程——**而且是悄悄地退回去，没有报错，只有莫名其妙的吞吐塌陷**。
  排查用 `-Djdk.tracePinnedThreads=full`。
  （JDK 24 已修掉此问题，但本项目锁定 21，规矩照旧。）
- **HTTP 客户端用 `RestClient`**（底层 JDK HttpClient），对虚拟线程友好。

> **一句话：JDK 8 时代"代码好写"和"扛得住并发"只能二选一，虚拟线程让你两个都要。**
> 对一人维护的项目，"代码好写"不是奢侈品，是能否长期维护的前提。

---

## 4. 单体能撑多少并发

### 4.1 问法要校准

并发上限由**链路上最稀缺的那个有界资源**决定，和"单体/微服务"没有直接关系。
正确的问法是：**这条链路上最先耗尽的是什么？**

Hify 的实际数字（2026-08-12 实测配置）：

| 层级 | 资源 | 配置值 | 位置 |
|---|---|---|---|
| 1 | 请求线程 | **虚拟线程，几乎无上限** | `application.yml` `spring.threads.virtual` |
| 2 | 数据库连接 | **20** | `application.yml` `hikari.maximum-pool-size` |
| 3 | 单供应商 LLM 并发（交互池） | **10** | `V8__alter_model_provider_resilience.sql` |
| 4 | 单供应商 LLM 并发（批量池） | **3** | 同上 |
| 5 | 异步任务并发 | **64** | `AsyncConfig` (`hify.async.concurrency-limit`) |
| 6 | 供应商 RPM/TPM | 云厂商定，改不了 | — |

**第 1 层被虚拟线程解放了，天花板下移到第 2、3 层。**

### 4.2 分两类流量算

**A 类：普通 CRUD（登录、列表、管理页）**

瓶颈是连接池：20 个连接 × 每请求占用 ~3ms → 理论 ~6000 QPS。
实际先撞 CPU，单机 4C16G 上 Spring Boot 这类接口经验值 **1000~3000 QPS，P95 < 100ms**。
**对 50 人团队大到没有意义**（50 人狂点也就每秒几十个请求）。

**B 类：LLM 对话 / Workflow（真正的瓶颈）**

QPS 这个指标不适用了，一次请求要跑 10~120 秒。该看的是"**同时进行中的对话数**"：

- 同时挂着的 SSE 连接：**几千个没问题**（虚拟线程，内存是唯一约束）
- 同时真正在调模型的：**每个供应商 10 个**（第 11 个等 2 秒，拿不到就失败）
- 稳态吞吐：一次对话平均 20 秒 → `10 ÷ 20s = 0.5 次/秒 ≈ 每分钟 30 次`

**这个 0.5 就是真实业务天花板**——不是 Java 的极限，不是单体的极限，
是"你买的模型 API 账号允许你同时打 10 个请求"的极限。

50 人每天人均 30 次对话 = 1500 次/天，均摊 8 小时约 **0.05 次/秒，只用掉 10% 容量**。

**要提高这个数字，加机器完全没用**，只有三条路：调大 `max_concurrency`（前提是额度允许）、
向厂商申请提额、接多个供应商分流。

### 4.3 结论

> 单体能扛的不是"50 人"——纯管理接口是千级 QPS，能挂几千条 SSE 连接。
> **真正的天花板是"同时 10 个 LLM 调用"，由模型 API 额度决定，跟 Java、跟单体架构无关。**

---

## 5. 性能瓶颈与优化顺序

### 5.1 连接池：优化顺序（Redis 是第 4 步，不是第 1 步）

| 顺序 | 手段 | 效果 | 本项目现状 |
|---|---|---|---|
| **1** | **`@Transactional` 内禁止外部 IO** | **最大** | ✅ 铁律 + ArchUnit 守 |
| **2** | 索引 / 消灭慢 SQL | 极大 | ✅ 28 个索引，含 partial index 与 HNSW |
| 3 | 消灭 N+1 | 大 | 待验 |
| 4 | **缓存**（先 Caffeine，多副本后才 Redis） | 中 | ⚠️ 地基铺了，`@Cacheable` 用了 **0 次** |
| 5 | 调大 `maximum-pool-size` | 小，**治标** | 阶段 1 做（20→40） |

**第 1 条为什么排第一**：一个正常查询占用连接 3ms，一个跨了 LLM 调用的事务占用 **120 秒
= 40000 倍**。**一个这样的 bug，抵得上你缓存掉一万次查询。**

正确写法三段式：`事务A落库 → 无事务调 LLM → 事务B落库`。

`connection-timeout: 3000`（默认是 30s）也是有意的：**让"连接被占光"立刻炸出来**，
而不是静默排队表现为"网站有点卡"。**快速失败 > 慢性中毒。**

### 5.2 单机单副本用 Redis 当缓存是倒退

| | 延迟 | 原因 |
|---|---|---|
| Caffeine | **~100 纳秒** | JVM 堆里的 ConcurrentHashMap |
| Redis | **~200~500 微秒** | 序列化 → TCP 往返 → 反序列化 |

**差 2000 倍以上**，还多一个容器、一个故障点、一份运维。

> **Redis 的价值是"多进程共享"，不是"快"。**

`scaling-path.md` 把 Redis 精确放在阶段 2，触发条件不是"数据库压力大"，而是"**server 起 2~3 个副本**"。

### 5.3 线程池：问题被翻转了

| | JDK 8 时代 | 虚拟线程之后 |
|---|---|---|
| 痛点 | **线程不够用**，请求排队等线程 | **线程太多了**，下游被打爆 |
| 优化方向 | **调大**池子、优化队列 | **加闸门**，主动限流 |

比喻：以前是"门太窄挤不进来"，现在门无限宽，问题变成"**人一窝蜂涌进去把柜台挤爆**"。

本项目四道闸门（都已装好）：

| 闸门 | 限制 | 值 |
|---|---|---|
| Bulkhead 交互池 | 同时打给某供应商的对话 | 10（等 2 秒失败） |
| Bulkhead 批量池 | 同时向量化的任务 | 3（可排队 300 秒） |
| async concurrency-limit | 同时跑的 `@Async` | 64 |
| HikariCP | 同时用数据库的 | 20 |

批量池设计值得体会：**同一个工具，两套参数，区分了两类流量的 SLA**——
"人在屏幕前等着"的对话不能排队，后台向量化慢点无所谓。

### 5.4 本项目还剩的三个真·线程池

**① Reactor 的 `Schedulers.boundedElastic()`** ⚠️
`ConversationService` 三处（SSE 流式路径）用了它。**这是真实的平台线程池**，
默认上限 = `10 × CPU 核数`（4 核 = 40 个平台线程）。
本项目未开虚拟线程变体（`reactor.schedulers.defaultBoundedElasticOnVirtualThreads` 未设）。

**当前不是瓶颈**（上游 Bulkhead 只放 10 个并发进来，40 个位置用不满），知道就好。

**② `@Scheduled` —— 已被虚拟线程豁免** ✅
Spring 默认调度池大小是 1（经典坑：任务互相堵，无声无息）。
但 Spring Boot 3.2+ 在 `spring.threads.virtual.enabled=true` 时会自动换成
`SimpleAsyncTaskScheduler`（虚拟线程，无界）——已在 `spring-boot-autoconfigure-3.5.6.jar`
中确认存在 `TaskSchedulingConfigurations$SimpleAsyncTaskSchedulerBuilderConfiguration`。
所以两个分区维护任务（每月 1 号 00:30 / 00:35）不会互相堵。

**③ pinning** —— 见 3.7。

### 5.5 瓶颈排序（Hify）

```
❌ 线程池          →  虚拟线程已解决
⚠️ 连接池 20       →  只有"事务里套外部 IO"时才炸；纪律守住就不是瓶颈
✅ 供应商信号量 10  →  ← 真正的天花板
✅ 供应商 RPM/TPM   →  ← 更硬的天花板，连调都调不了
```

**后两行不随机器扩容而缓解。** 换 64 核 256G，同时能处理的对话数还是 10。

---

## 6. 进程、实例、jar：部署形态

### 6.1 定义

> **一个进程 = 一次 `java -jar` = 一个实例。**
> **多个实例 = 同一个 jar 文件，被启动了 N 次**（一份构建产物，N 个进程，代码绝对一致）。

部署单元是 **jar 包**，不是类、不是包、不是模块。
本项目打包出一个 `hify-server.jar`，里面装着**全部 10 个模块**。

**所以：Java 实例指的是整个项目，不是模块。**

### 6.2 关键认知：模块在运行时"不存在"

**"模块"是源码组织层面的概念，编译打包之后就蒸发了。**
JVM 眼里只有**类**。`com.hify.knowledge.service.RetrievalService` 在运行时就是一个类名字符串，
**JVM 根本不知道"knowledge 模块"是什么东西。**

| 东西 | 何时起作用 | 运行时 |
|---|---|---|
| `@ApplicationModule(allowedDependencies)` | **测试期** | 注解还在，但没人读，不起作用 |
| ArchUnit 规则 | **测试期** | 完全不存在 |
| Facade 接口 | 运行时是一次普通方法调用 | 在，但就是个普通接口 |

> **模块边界是给"人"和"CI"看的，不是给 JVM 看的。它管"代码怎么写"，不管"程序怎么跑"。**
> **因此"单独部署某个模块"在单体里物理上不成立。**

### 6.3 分界线是进程，不是 jar 文件个数

常见误解：Maven 多模块 = 微服务。**错。**

```
project/
├── project-user/    → project-user.jar
├── project-order/   → project-order.jar
└── project-web/     → project-web.jar（依赖上面）
```

打出 4 个 jar，但**最后塞进同一个进程跑**，模块间还是方法调用。**这仍是单体**，
而且往往是"伪模块化"——jar 之间能互相调所有 `public` 类，边界照样没有。

| | 进程数 | 通信方式 | 是什么 |
|---|---|---|---|
| 单 Maven 模块单体 | 1 | 方法调用 | 单体 |
| **Maven 多模块单体** | **1** | 方法调用 | **还是单体** |
| **微服务** | **N** | **网络（HTTP/RPC/MQ）** | 微服务 |

> **拆 jar 不叫微服务，拆进程才叫。**
> 判断标准只有一条：**模块之间的调用走内存，还是走网络？**
> jar 是结果，进程独立才是目的。

### 6.4 四种形态谱系

```
① 传统单体      ② 多模块单体     ③ 模块化单体      ④ 微服务
（大泥球）       （构建拆了）     （边界靠工具强制） （进程拆了）
  1 进程          1 进程           1 进程           N 进程
  无边界          弱边界           强边界(测试期)    物理边界
```

多数"传统项目"在 ① 或 ②，Hify 在 ③。

### 6.5 核心对比

| 维度 | 传统单体 | 模块化单体（Hify） | 微服务 |
|---|---|---|---|
| 进程数 | 1 | 1 | N |
| 包结构 | 按技术分层 | **按业务模块** | 按服务 |
| 模块边界 | 无，靠自觉 | **测试期强制** | **物理隔离** |
| 跨模块调用 | 注入任意类 | 只能走 Facade | HTTP/RPC/MQ |
| **一次跨模块调用** | **~纳秒** | **~纳秒** | **~毫秒（慢 10 万倍）** |
| **调用会失败吗** | 不会 | 不会 | **会**（超时/断网/对方挂了） |
| 数据库 | 1 个 | 1 个 | 每服务 1 个 |
| 事务 | `@Transactional` | `@Transactional` + 事件补偿 | **分布式事务/Saga** |
| 本地调试 | 起 1 个 | 起 1 个 | **起 N 个 + 中间件** |
| 必需基础设施 | Nginx + DB | Nginx + DB | **+注册中心+网关+配置中心+链路追踪+日志聚合+MQ** |
| 适合团队 | 1~10 人 | **1~20 人** | **多个独立团队** |

### 6.6 跨模块调用代价差 10 万倍

```java
// 单体：~10 纳秒，一定成功（除非业务异常）
List<Chunk> chunks = knowledgeFacade.retrieve(ids, query);

// 微服务：~1~5 毫秒 = 1,000,000 纳秒，且【可能失败】
List<Chunk> chunks = knowledgeClient.retrieve(ids, query);
```

**慢 10 万倍还是次要的，真正的代价是"它会失败"。** 于是代码里必须处理：
超时重试（→ 必须幂等）、退避策略、熔断、链路追踪、服务发现。

> 本项目已经有这套东西（`ResilientChatModel`、traceId 传播），
> 区别在于：**你只对"真正的外部调用"付这个代价；微服务是对"每一次跨模块调用"都付。**

### 6.7 微服务的代价与收益

**代价（普遍被低估）**：
1. **分布式事务**——最痛。Saga / 本地消息表 / TCC，一个原本 5 行的功能变成 100 行 + 一张消息表 + 补偿任务
2. **数据不能 join 了**——两个库，只能查完在内存拼，性能更差、代码更长、容易 N+1
3. 基础设施从 2 个变 8 个
4. 本地开发体验崩塌（改一行代码要起 5 个服务）
5. 契约管理（改字段谁在用？编译器不知道了）

**收益**：

| 收益 | 模块化单体能拿到吗 |
|---|---|
| 独立扩容 | **能拿到大部分**（按角色部署） |
| 故障隔离 | 部分 |
| 技术栈异构 | ❌ |
| **独立发版 / 团队并行** | ❌ **完全拿不到** |

> **微服务是"组织扩展"的解药，不是"性能扩展"的解药。**
> **性能问题加副本能解决；组织问题加副本解决不了。**
> **一个人的项目，永远不会有组织问题。**

### 6.8 "某个模块撑不住能单独扩吗"

单体做不到"只扩一个模块"。四个档，代价从低到高：

**档 1：优化那个查询本身**——90% 的情况到这里就结束了。一个缺失的索引可能让查询慢 100 倍。

**档 2：整体加副本——"浪费"往往是正确答案**
多出来的成本就是几百 MB 内存。而"精确只扩一个模块"要付出的代价是拆服务。
> **内存很便宜，架构复杂度很贵。能用浪费内存解决的，不要用架构解决。**

**档 3：按角色拆部署** ⭐（`scaling-path.md` 阶段 3）
> **workflow 执行器独立部署——拆部署，不拆代码**：同一个 jar，用 Spring profile 区分角色：
> `role=web`（只接 HTTP）和 `role=worker`（只消费任务表）。两个 Deployment 独立扩缩。
> **不需要拆仓库、不需要拆库、不需要 RPC**——这是当初坚持模块边界换来的最大一笔回报。

实现简单到不可思议：`@Profile("worker")` / `@Profile("web")`。
**拿到了微服务"独立扩容"这个最主要的技术收益，却一分钱复杂度都没付。**

**档 4：真拆服务**（阶段 4）
三个条件**必须同时成立**：独立的负载特征 + 独立的发版节奏 + **独立的团队**。
**一个人 → 第三条永远不成立 → 永远不该走到档 4。**

且注意"**沿 Facade 边界**"——真到那天，接口不变，只把实现换成 HTTP 客户端，调用方零改动。
**这就是 Facade 作为期权的行权时机。**

---

## 7. 单实例 / 同机多实例 / 多机多实例

### 7.1 同机多实例：需要 nginx（端口冲突）

一台机器一个端口只能被一个进程监听，所以必须 8081/8082/8083，
而用户不可能记住端口，于是需要统一入口：

```nginx
upstream app_backend {
    server 127.0.0.1:8081 max_fails=3 fail_timeout=30s;
    server 127.0.0.1:8082 max_fails=3 fail_timeout=30s;
    server 127.0.0.1:8083 max_fails=3 fail_timeout=30s;
}

server {
    listen 80;
    location / {
        proxy_pass http://app_backend;
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

`max_fails`/`fail_timeout` 是**被动**健康检查（要先有真实请求失败才发现）；
主动健康检查是 nginx 商业版/OpenResty 的功能。

### 7.2 但同机多实例通常不是好主意

**它不解决最主要的问题：机器一挂，三个实例一起挂。单点还是单点。**
CPU/内存/磁盘/网卡还是那一台的总量，你只是把同一块蛋糕切成三份。

**真正值得同机多实例的场景只有三个**：

| 场景 | 说明 |
|---|---|
| **① 堆太大，GC 停顿难受** ⭐ | 32GB 堆的 Full GC 可能停顿数秒；拆成 4 个 8GB 堆，停顿短且只影响 1/4 请求 |
| **② 想要零停机发版** | 滚动重启需要至少 2 个实例 |
| ③ 单进程吃不满多核 | JVM 通常能吃满，**这条很少成立，别拿它当理由** |

**除此之外，要多实例就直接上多机。** 同机多实例是"付出了多实例的全部复杂度，
却没拿到最大的那个收益（抗机器故障）"。

### 7.3 多机多实例

nginx 配置几乎不变，只是 IP 变了（nginx 只认 `IP:端口`，不关心是否同机）。

**但 nginx 自己成了新单点**。解法阶梯：

| 方案 | 代价 | 适合 |
|---|---|---|
| 单台 nginx | 零成本 | **多数内部系统够用**（nginx 本身极稳） |
| Keepalived + 虚拟 IP | 一台备机 + 配置 | 自建要求高 |
| **云负载均衡（SLB/ALB）** ⭐ | 花钱，省心 | **推荐** |
| DNS 轮询 | 便宜但**故障切换极慢** | 不推荐单独用 |

> **你消除应用的单点，就会把单点转移到共享组件上。**
> 高可用要一层层往下问：应用、负载均衡、Redis、数据库，每一层"这个挂了会怎样"。

### 7.4 ⚠️ 多实例之前必须解决的四件事

**很多传统项目"加了台机器结果一堆诡异 bug"，都踩在这四条上：**

| 单实例能用 | 多实例会坏 | 症状 | 解法 |
|---|---|---|---|
| **Session 存内存** | ❌ | **一会儿登录一会儿掉线** | Spring Session + Redis，或 **JWT** |
| **本地缓存** | ❌ | 改了配置，**刷新一下生效一下不生效** | Redis，或缩短 TTL 忍受不一致 |
| **`@Scheduled`** | ❌ | **报表邮件发了 3 封**、账算了 3 遍 | 分布式锁，或**写成幂等**（更推荐） |
| **文件传本地磁盘** | ❌ | 上传成功，**下载 404** | 对象存储 / NAS / 存数据库 |

第四条最隐蔽：**上传当时是成功的**，测试也能过，过一会儿才发现文件找不到。

**"无状态"的完整含义就是这四条**：实例的内存和磁盘里，不能存任何"下一个请求还要用"的东西。

> 偷懒方案**会话粘滞**（nginx `ip_hash`）能绕过 session 问题，但负载会不均、
> 实例重启用户照样掉线、扩缩容时大面积失效。**它是创可贴，不是解药。**

### 7.5 取舍表

| | **单实例** | **同机多实例** | **多机多实例** |
|---|---|---|---|
| 抗进程崩溃 | ❌ | ✅ | ✅ |
| **抗机器故障** | ❌ | ❌ **还是全挂** | ✅ |
| CPU/内存上限 | 1 台 | **1 台（没变多）** | **N 台** |
| 零停机发版 | ❌ | ✅ | ✅ |
| 缓解 GC 停顿 | ❌ | ✅ | ✅ |
| 需要负载均衡 | 否 | **是** | **是** |
| 需要无状态化 | 否 | **是** | **是** |
| 复杂度 | ★ | ★★★ | ★★★★ |

### 7.6 三条经验

1. **垂直扩容永远先于水平扩容**——换台大机器零代码改动，多实例要改 session/缓存/定时任务/文件存储，工作量差一个数量级。
2. **多实例的第一动机往往不是性能，是可用性**——"一台机器重启几百人同时掉线"是事故。这个理由比性能更常见也更正当。
3. **"2"这个数字很特殊**——从 1 到 2 最难（要做完全部无状态化），从 2 到 10 几乎免费（改一行 upstream）。
   **最亏的是为了同机多实例做完全部改造，却还是死在同一台机器上。**

### 7.7 本项目的"门票"状态

| 无状态化四件事 | 状态 |
|---|---|
| Session | ✅ **JWT**，天生无状态 |
| 本地缓存 | ⚠️ Caffeine，但走 **Spring Cache 抽象**——切 Redis 只改配置 |
| 定时任务 | ✅ **已幂等**（`create table if not exists`），三实例同跑安全 |
| 文件存储 | ✅ **文档原始文件存 PG 的 bytea 列**，不落本地盘，天然免疫 |
| 负载均衡 | ✅ nginx 已在架构里，加实例只改 upstream |

这就是 `scaling-path.md` 阶段 2 敢写"副本本身零改动"的底气。

> **"不做预防式建设，但要买好期权"的分寸**：现在不引 Redis（那是预防式建设），
> 但坚持用 JWT、用缓存抽象、任务幂等、文件不落本地盘——
> **这些期权成本几乎为零，收益是将来那一步从"重构"变成"改配置"。**

---

## 8. Redis 是什么，能干什么

### 8.1 心智模型

**Redis 是一个独立的进程**，监听端口（默认 6379）。你的 Java 程序连它，
跟连 MySQL 是**完全一样的关系**。

**Redis 里的数据根本不在你的 JVM 里**——所以"多实例共享 Redis"不需要任何特殊设计。
对比 Caffeine（在进程里，各存各的）：**这就是为什么本地缓存多实例会坏，而 Redis 不会。**

### 8.2 校准：Redis 快不是因为单线程

> **Redis 快，是因为数据在内存里（不碰磁盘）。**
> **Redis 安全，才是因为单线程（天然原子，无锁）。**

**这是两件事。** 单线程本身**不是优点，是一个取舍**——换来"简单 + 原子"，
代价是"一条慢命令能卡死所有人"。

**更好的模型**（官方定义 "in-memory data structure store"）：

> **Redis = 把 Java 的集合类搬到进程外面，架在网络上，让所有实例共用。**

| Redis 类型 | 就是 Java 的 |
|---|---|
| String | `String` / `AtomicLong` |
| Hash | `HashMap` |
| List | `LinkedList` / `Deque` |
| Set | `HashSet` |
| ZSet | `TreeMap`（按分数排序） |

### 8.3 单线程的真相与危险

Redis 6.0+ 的**网络读写**是多线程，**命令执行仍是单线程**，持久化/大 key 删除走后台线程。

**危险：一条慢命令 = 全站卡死**（所有命令排一个队）：

| 危险操作 | 后果 | 正确做法 |
|---|---|---|
| **`KEYS *`** | O(n) 扫全库，百万 key 卡几秒，**期间完全无响应** | 用 **`SCAN`** |
| **大 key** | 500 万元素的 List，`DEL` 一下卡住整个 Redis | 拆分；`UNLINK` 异步删 |
| `FLUSHALL` | 同上 | 生产用 `rename-command` 禁掉 |

> **Redis 里没有"只慢一个请求"这回事，慢就是全部一起慢。**

### 8.4 数据结构与场景

| 类型 | 典型用途 | 关键命令 |
|---|---|---|
| **String** | 缓存 JSON、**计数**（PV/配额/限流）、**分布式锁** | `SET` `INCR` `SET k v NX EX 30` |
| **Hash** | 存对象，**能单独改一个字段** | `HSET` `HGET` `HINCRBY` |
| **List** | 简单消息队列、最新 N 条 | `LPUSH` `BRPOP`（阻塞取） |
| **Set** | **去重**、共同关注（交集）、随机抽奖 | `SADD` `SINTER` `SPOP` |
| **ZSet** ⭐ | **排行榜**、**延迟队列**（score=时间戳）、范围查询 | `ZADD` `ZRANGEBYSCORE` |

进阶：**Bitmap**（1 亿用户在线状态只要 12MB）、**HyperLogLog**（12KB 统计上亿 UV，误差 0.81%）、
**GEO**、**Stream**（5.0+ 真正的消息队列）。

### 8.5 数据结构之外的核心能力（更重要）

| 能力 | 说明 | 为什么重要 |
|---|---|---|
| **过期 TTL** | `EXPIRE key 3600` | **几乎所有缓存都靠它**；数据库做这个要写清理任务 |
| **持久化** | RDB（快照）/ AOF（命令日志） | 生产一般两个都开 |
| **Lua 脚本** ⭐ | 一段脚本原子执行 | **保证多条命令原子性** |
| Pub/Sub | 发布订阅 | 简单广播；**消息不持久化，掉线即丢**，别当 MQ 用 |
| 事务 MULTI/EXEC | ⚠️ **不是真事务** | 中途出错**不回滚**；要原子性用 Lua |
| 主从/哨兵/集群 | Redis 自己的高可用 | — |

**Lua 为什么重要**——分布式锁的正确释放必须用它：

```lua
if redis.call("get", KEYS[1]) == ARGV[1] then
    return redis.call("del", KEYS[1])
else
    return 0
end
```

分成 Java 里的两步（先 get 判断再 del），中间锁可能刚好过期被别人拿到，
**你就把别人的锁删了**——经典 bug。

分布式锁本体：`SET key val NX EX 30`。`NX`（不存在才设）+ `EX`（自动过期防死锁）
**必须是一条命令**；拆成 SET + EXPIRE 两条，中间崩了就是永久死锁。

> ⚠️ **能幂等就别加锁**——跑 N 遍和跑 1 遍结果一样，就根本不需要锁。锁有成本（超时、死锁、代码复杂）。

### 8.6 单实例到底要不要 Redis

单实例用 Redis 当**缓存**很可疑（比 Caffeine 慢 2000 倍），但有三个正当理由：

| 理由 | 说明 |
|---|---|
| **① 不占 JVM 堆，不影响 GC** ⭐ | 10GB 数据放堆里 = Full GC 停顿数秒；放 Redis = 与你的 GC 无关。**缓存越大越决定性** |
| **② 数据能活过重启** | 避免"重启瞬间流量全打到数据库"的雪崩 |
| **③ 有本地缓存没有的数据结构** | 过期语义、`INCR`、ZSet、Bitmap |

```
缓存量小 + 变化不频繁 + 单实例  → Caffeine 就够，别引 Redis
缓存量大 / 需要过期语义 / 原子计数 / 活过重启  → 单实例也值得上
多实例  → 必须上
```

### 8.7 多实例共享 Redis：零改动

三个实例配同一个 `host:port`，就这样。**因为 Redis 本来就在进程外面，"共享"是它的默认状态。**

**两个前提**：
1. **网络可达**（同内网/VPC）
2. ⚠️ **安全：Redis 绝不能裸奔**——默认无密码、监听所有网卡，有公网 IP 又没防火墙的话，
   几小时内就会被扫到，**轻则被植入挖矿，重则数据被删然后勒索**。

```conf
bind 192.168.1.100          # 只监听内网网卡
requirepass 很长的随机密码    # 必须设
protected-mode yes
```
**6379 永远不要对公网开放。**

### 8.8 Redis 不适合做什么

| 别这么用 | 为什么 |
|---|---|
| **当主数据库** | 内存比磁盘贵几十倍；RDB 可能丢数据。**关系库才是可信数据源** |
| **存大对象** | 阻塞单线程。**单个 value 建议 ≤ 10KB** |
| **复杂查询** | 没有 SQL/join/条件查询，**只能按 key 精确查** |
| **当正经消息队列** | List/PubSub 太简陋（丢消息、无重试、无死信）。要可靠投递用 RabbitMQ/Kafka |
| **缓存一切** | 每加一个缓存就多一处不一致。**先确认这个查询真的慢** |

> **Redis 是加速器和协调者，不是真相来源。Redis 挂了业务可以变慢，但不能丢数据。**

---

## 9. 登录态：Session / SSO / JWT

> 术语：**单点登录是 SSO**（Single Sign-On）。**OSS 是对象存储**（Object Storage Service），两回事。

### 9.1 多实例 session 存 Redis：机制

**客户端完全无感**——浏览器始终只拿着一个 `JSESSIONID` cookie，一模一样。
**变的只是服务端去哪查**：

```
【多实例 + 内存 session】浏览器 → 实例B → 自己内存里没有 abc123 ✗ → 踢回登录页
【多实例 + Redis session】浏览器 → 实例B → 去 Redis 找 abc123 ✓
```

实现（Spring Session，**业务代码零改动**）：

```xml
<dependency>
    <groupId>org.springframework.session</groupId>
    <artifactId>spring-session-data-redis</artifactId>
</dependency>
```
```yaml
spring:
  session:
    store-type: redis
    timeout: 30m
```

原来的 `session.setAttribute(...)` 一个字不用改——Spring Session 用 Filter 换掉了
`HttpSession` 的实现。**Redis 的 TTL 自动过期在这里派上大用场**（不需要写清理任务）。

### 9.2 SSO 的两种做法

**方案一：共享 Session**（所有系统直连同一个 Redis 读登录态）

国内企业内部系统很常见，**能用**，前提三个都满足：
- **同一个主域**（cookie 要能共享，都在 `*.company.com` 下）——**跨主域直接失效**
- 同一个团队/技术栈（能连同一个 Redis、session 格式一致）
- 系统数量少，都是自研

问题：❌ 第三方系统绝不可能连你的 Redis；❌ Redis 挂了所有系统同时全员掉线；
❌ 任一系统被攻破就能读写所有人的登录态；❌ 换技术栈要重实现序列化格式。

**方案二：标准 SSO 协议（CAS / OIDC）**

```
① 访问 OA（未登录）→ ② 重定向到认证中心
③ 认证中心检查自己域下的 cookie
     ├─ 没登录 → 登录页 → 输密码 → 在【认证中心域】种 cookie
     └─ 已登录 → 跳过 ★ 这就是"单点登录"的关键
④ 生成一次性 ticket，重定向回 OA?ticket=xxx
⑤ OA【后端】拿 ticket 去认证中心校验（服务器→服务器，不经过浏览器）
⑥ 校验通过 → OA 建立【自己的】会话
⑦ 之后访问 OA 用自己的会话，不再经过认证中心
```

再访问 CRM 时同样跳认证中心，但 cookie 还在 → 不用重新输密码。

**关键区别**：认证中心内部登录态**多半就是存在 Redis 里的**，
**但那是它的内部实现细节，不是对外接口**——业务系统调的是认证中心的 HTTP 接口。

| | 共享 Session | SSO 协议 |
|---|---|---|
| 业务系统怎么拿登录态 | **直连 Redis 读** | **调认证中心接口** |
| 换存储 | 所有系统都要改 | **只改认证中心** |
| 接第三方 / 跨主域 / 跨技术栈 | ❌ | ✅ |

> 这就是"接口 vs 实现"的分离——和 Facade 是同一个思想。
> **让业务系统直连那个 Redis，等于让别的模块直接 import 你的 mapper。**

ticket 设计成**一次性、几秒过期**，是防它在地址栏/日志里泄露后被重放；
第 ⑤ 步走服务器到服务器，是让真正的身份信息永远不经过浏览器。

### 9.3 三方案对比

| | 共享 Session (Redis) | SSO 协议 | JWT 无状态 |
|---|---|---|---|
| 需要 Redis | ✅ 必须 | 认证中心内部需要 | ❌ 不需要 |
| **能主动踢下线** | ✅ **删 key 即可** | ✅ | ❌ 需额外黑名单 |
| 跨系统单点登录 | ⚠️ 仅同主域自研 | ✅ **标准方案** | ⚠️ 需额外设计 |
| 每次请求查存储 | 要 | 不要（本地会话） | 不要 |
| 落地复杂度 | ★ | ★★★★ | ★★ |

**JWT 的缺点**：token 签发后到期前一直有效，改了密码/禁用账号也照样能用。
补救：短 access token(15min) + refresh token，或黑名单（**但这就又回到需要 Redis 了**）。

**选择**：
```
单系统 + 多实例 → session 存 Redis（能踢人）或 JWT（不用 Redis）
多系统打通 + 都是自研同主域且就三五个 → 共享 Session（内部系统最省事）
要接第三方/跨主域/跨技术栈 → 标准 SSO（用 Keycloak/CAS 现成的）
```

> ⚠️ **别自己实现 SSO**。认证是安全核心，自己写极易出漏洞（票据重放、登出不彻底）。

**本项目用 JWT 是对的**：单系统、内部使用、一人维护，不需要 SSO，也就不需要为它引 Redis。

### 9.4 统一的思维模型

登录态本质是"**一份需要被多个进程共享的状态**"，和缓存、配额计数面对**同一个问题**。
解法只有两类：

- **放到进程外的共享存储**（Redis/数据库）→ 有状态，**能随时作废**
- **塞进客户端手里的令牌**（JWT）→ 无状态，**不用查存储但难作废**

**取舍本质：能不能主动踢人下线 vs 要不要依赖中心存储。**

---

## 10. 监控体系：日志为什么不够

### 10.1 日志答不了最要紧的那类问题

| 你想知道 | 日志能答吗 |
|---|---|
| 张三刚才那个请求为什么报错 | ✅ **能**，日志的强项 |
| 现在系统健康吗 / 比上周慢了吗 / 还能撑多少人 | ❌ |
| **连接池快满了吗** | ❌ |

**根本原因**：日志只有在你**已经知道要找什么**的时候才有用；
监控要解决的恰恰是你**还不知道出了什么事**的时候。

```
用户："系统今天有点卡。"
【只有日志】grep ERROR → 没有；翻 INFO → 全正常。查不出来。
   ↑ 因为「慢」不是一个事件，是一个分布。每一行日志都正常，
     但 95% 的请求从 80ms 变成 3 秒——这个事实不在任何一行日志里。
【有指标】P95 从 80ms→3200ms + hikaricp_pending 从 0→15 → 3 分钟定位完毕
```

**而且日志无法用来告警**——它是被动的，你不会在凌晨三点想起来去看。

> **监控的目的不是"有图可看"，是"出事时有人被叫醒"。**

### 10.2 可观测性三支柱

| | 回答什么 | 形态 | 存储成本 | 用途 |
|---|---|---|---|---|
| **Metrics 指标** | **有没有问题？趋势？** | 数字时间序列 | **极低**（与流量无关） | **告警、看板** |
| **Logs 日志** | **具体发生了什么** | 离散文本 | 中（随流量增长） | 排查个案 |
| **Traces 链路** | **慢在哪一步** | 请求时间轴 | 高 | 定位瓶颈 |

标准排查流程：`指标告警 →（哪一段慢）链路 →（为什么）按 traceId 捞日志`

**成本那一列解释了为什么告警必须建在指标上而非日志上。**

### 10.3 四个黄金信号（Google SRE）

| 信号 | 指标 | 说明 |
|---|---|---|
| **延迟** | **P50/P95/P99**，区分成功与失败 | ⚠️ **别用平均值** |
| **流量** | QPS、活跃连接 | 知道正常水位，异常才有参照 |
| **错误** | 5xx 率、异常数、业务失败率 | 按接口分组 |
| **饱和度** ⭐ | **连接池、线程、队列、内存、磁盘** | **唯一能"提前"预警的** |

**为什么必须看 P95/P99**：

```
100 个请求：95 个 50ms，5 个 10 秒
平均值 = 547ms  ← 看起来"还行"
P99   = 10000ms ← 真相：5% 的用户在等 10 秒（正在骂人、正在提工单）
```

> **平均值让你安心，P99 让你看见真相。**

**为什么饱和度最关键**：延迟、错误都是**结果**（等它们变差用户已在受苦），
**饱和度是原因，提前给你预警**：

```
连接池 pending 0→5   ← 用户还没感觉，你已经知道要出事 ⭐
    ↓ 半小时后
pending 到 20，请求开始超时  ← 用户开始骂
```
**这半小时就是饱和度给的提前量。**

### 10.4 JVM 特有指标

| 指标 | 危险信号 |
|---|---|
| 堆（老年代） | 持续 > 80% 不下降 → 泄漏或该扩容 |
| **GC（Full GC 频率与耗时）** ⭐ | 几分钟一次，或单次 > 1 秒 → 停顿拖垮 P99 |
| 线程数 | 只增不减 → 泄漏或 pinning |
| **连接池 pending** ⭐ | **> 0 就是明确的报警信号** |

Full GC 是"看起来一切正常但用户觉得卡"的头号元凶——不报错、CPU 不高，
但每隔几分钟全世界停顿两秒。**只有 GC 指标能看见。**

### 10.5 业务指标（最容易忽略，价值最高）

**技术指标全绿，业务照样可能是死的**：支付接口 200 OK、延迟 50ms、错误率 0%，
但订单成功率从 95% 掉到 3%（上游返回"余额不足"业务错误码）——技术指标一片祥和，钱一分没收到。

### 10.6 告警三原则

| 原则 | 反例 |
|---|---|
| **① 可执行** | ❌「CPU 65%」——那我该干嘛？ |
| **② 报症状不报原因** | ❌「某台机器内存高」 ✅「API 5xx 率 > 1%」 |
| **③ 少而准** ⭐ | ❌ 一天 50 条 → 全被静音 → 真出事没人看 |

**第三条是最常见的失效模式（告警疲劳），它比没有告警更危险**——因为你以为自己有监控。

### 10.7 单体的监控比微服务简单太多

| | 单体 | 微服务 |
|---|---|---|
| 指标来源 | 1 个进程 | N 服务 × M 实例 |
| 分布式追踪 | **基本不需要**（traceId 串日志够） | **必须** |
| 日志聚合 | **可选**（`docker logs` 就能看） | **必须**（ELK/Loki） |
| 落地工作量 | **半天** | **数周** |

**但要破一个误区**："我就一个应用，看日志就够了"——**错的**。
单体只是让监控更**容易搭**，不是让它变得**不必要**。

---

## 11. ★ 本项目监控落地清单

> 盘点日期：2026-08-12。基于对 `application.yml`、`pom.xml`、`docker-compose.yml`
> 与相关源码的实地核查。

### 11.1 现状盘点

| 层次 | 现状 | 判定 |
|---|---|---|
| **健康检查** | 四个容器全配了 healthcheck；hify-server 用 `/actuator/health`，`start_period: 60s` 给 Flyway 留了宽限期 | ✅ **到位** |
| **日志** | 纯文本 + **traceId（MDC）**，`MdcTaskDecorator` 让异步线程也带 traceId；容器 json-file **50m×5 滚动** | ✅ **比多数项目好** |
| **链路追踪** | 有 traceId 能串起一次请求的日志，**但没有耗时分段** | ⚠️ 够用 |
| **业务观测** | `llm_call_log` 表 + 用量看板已记录 Token 消耗与调用情况 | ✅ 意外地不错 |
| **指标（Metrics）** | Actuator 只开了 `health,info`；**无 `micrometer-registry-prometheus`，无指标导出** | ❌ **完全空白** |
| **告警** | 无 | ❌ |
| **磁盘监控** | 无 | ❌ **风险点，见 11.5** |

### 11.2 关键发现：resilience4j 指标"有依赖但不生效"

依赖树已确认 **`resilience4j-micrometer:2.2.0` 和 `micrometer-core:1.15.4` 都在 classpath 上**
（经 `resilience4j-spring-boot3` / `spring-boot-starter-actuator` 传递引入）。

**但熔断器/信号量的指标不会自动出现**，原因：

Spring Boot 的自动绑定（`TaggedCircuitBreakerMetrics` 等）只认 Resilience4j 的 **Registry** bean，
而本项目在 `ResilienceBundle` 里是**手工创建独立实例**的：

```java
Bulkhead bulkhead = Bulkhead.of(name, BulkheadConfig.custom()...);
CircuitBreaker circuitBreaker = CircuitBreaker.of(name, CircuitBreakerConfig.custom()...);
```

并用自己的 `ResilienceRegistry`（一个 `ConcurrentHashMap`）缓存。
全项目搜不到 `CircuitBreakerRegistry` / `BulkheadRegistry` / `RetryRegistry` 的使用。

**→ 这些实例不在 Resilience4j 的 Registry 里，自动绑定看不到它们。**

**两条修法**（P1 阶段做）：
- **(a)** 改用 Resilience4j 的 Registry 创建实例，然后 `Tagged*Metrics.of*Registry(reg).bindTo(meterRegistry)` 一次绑定；
- **(b)** 更小改动：在 `ResilienceRegistry` 里对每个 bundle 手工注册 Micrometer `Gauge`，
  暴露「信号量可用许可数」和「熔断器状态」两个值。

推荐 (b)——改动局限在 provider 模块内部，不动已经验证过的韧性编排逻辑。

### 11.3 P0：立刻可做（约半天，零业务代码改动）

**① 加依赖**

```xml
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

**② 放开端点**（`application.yml`，现状只有 `health,info`）

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,prometheus,metrics
  metrics:
    tags:
      application: hify-server
```

⚠️ **安全**：`/actuator/prometheus` 会暴露内部信息，**绝不能对公网开放**。
nginx 配置加 `location /actuator/ { deny all; }`，只让 Prometheus 走容器网络内部访问。

**③ compose 加两个容器**：Prometheus + Grafana（backend 网络，不对外发布端口，
或只绑 127.0.0.1）。

**④ Grafana 导现成看板**（搜 "JVM (Micrometer)" / "Spring Boot Statistics"），不用自己画。

**这一步白拿的指标**（一行业务代码都不用写）：

| 指标 | 覆盖黄金信号 |
|---|---|
| `http_server_requests_seconds{uri,status}` | **延迟 + 流量 + 错误** |
| `jvm_memory_used_bytes` / `jvm_gc_pause_seconds` | JVM 健康 |
| **`hikaricp_connections_pending`** ⭐ / `_active` / `_timeout_total` | **饱和度**——文档点名的核心指标 |
| `jvm_threads_live_threads` | 线程泄漏 / pinning 迹象 |
| **`logback_events_total{level="error"}`** | **错误日志直接变成指标**，很好用 |

> ⚠️ **一个本项目特有的注意**：SSE 流式端点耗时长达 10~120 秒，
> 会把 `http_server_requests` 的整体 P95 拉爆。**看板必须按 `uri` 分组**，
> 把 SSE 端点和普通 CRUD 端点分开看，否则 P95 这个数字毫无意义。

### 11.4 P1：业务指标（约 1~2 天）

按 `scaling-path.md` 阶段 1 点名的四个核心指标 + 本项目实际结构，建议埋这七个：

| # | 指标名 | 类型 | 埋点位置 | 为什么 |
|---|---|---|---|---|
| 1 | `hify.llm.call`（tag: provider/model/outcome） | **Timer** | `ResilientChatModel` 的 call / stream | LLM 调用 P95、成功率——**核心业务延迟** |
| 2 | `hify.llm.first_token` | **Timer** | 流式首元素到达处 | 首 token 延迟是用户实际感知的"快慢" |
| 3 | `hify.llm.rate_limited`（tag: provider） | **Counter** | `ResilienceExceptions` 判定 429 处 | **供应商 429 率**——文档点名，且是"该提额了"的唯一信号 |
| 4 | `hify.resilience.bulkhead.available` / `.circuit_state` | **Gauge** | `ResilienceRegistry`（见 11.2 修法 b） | **信号量余量 = 距离天花板还有多远**；熔断状态 |
| 5 | `hify.kb.document.backlog` | **Gauge** | 定时查 `kb_document where status in ('pending','processing')` | **文档入库队列深度**——文档点名 |
| 6 | `hify.workflow.running` | **Gauge** | 定时查 `workflow_run where status='running'` | 卡住的工作流会一直是 running（有 `ZombieRunResetter` 兜底，但那只在启动时跑） |
| 7 | `hify.usage.quota_rejected` | **Counter** | `UsageService.checkQuota` 抛异常处 | 配额拒绝次数——**有人被挡住了**，业务信号 |

Micrometer 三种类型够用：**Counter**（只增计数）、**Timer**（耗时分布，自动出 P50/P95/P99）、
**Gauge**（当前值）。

```java
// Counter
meterRegistry.counter("hify.llm.rate_limited", "provider", name).increment();

// Timer
Timer.Sample s = Timer.start(meterRegistry);
// ...调用
s.stop(meterRegistry.timer("hify.llm.call", "model", modelKey, "outcome", outcome));

// Gauge
Gauge.builder("hify.resilience.bulkhead.available",
        bulkhead, b -> b.getMetrics().getAvailableConcurrentCalls())
     .tag("provider", name).register(meterRegistry);
```

> #5、#6 用 SQL count 实现，注意**别每次抓取都查**——用 `@Scheduled` 每 30 秒刷新一个
> 内存变量，Gauge 读那个变量。否则 Prometheus 每 15 秒抓一次就是每 15 秒一次全表 count。

### 11.5 P0 里最被低估的一条：磁盘

**单机部署最经典的死法是磁盘写满**，而本项目现在**完全没有磁盘监控**。

风险来源（都在同一块盘上）：

| 来源 | 增长情况 |
|---|---|
| PG 数据（业务表） | 随使用增长 |
| **文档原始文件 bytea** | 每上传一个文档就长一块，**单文件上限 50MB** |
| **向量数据 + HNSW 索引** | chunk 越多越大 |
| **`llm_call_log` 分区表** | ⚠️ **按月建分区，但只建不删**——`PartitionMaintainer` 只有 `create table if not exists`，**没有任何保留期清理**，理论上无限增长 |
| 容器日志 | ✅ 已限制：json-file 50m×5，四服务约 1GB 封顶 |

**`llm_call_log` 只建不删这件事本身不算 bug**——按月分区的设计恰恰让将来清理变得极简单
（`drop table llm_call_log_2026_01` 一句话），只是**目前没有自动保留期**。
50 人规模下短期不会出事，但**这正是为什么磁盘告警必须有**。

**建议**：P0 就把磁盘用量纳入告警（node_exporter 或直接用 compose 里的容器监控），
阈值 85%。等真正接近了再决定是加盘还是加保留期清理。

### 11.6 告警清单（最小集，四条）

| # | 条件 | 通知方式 |
|---|---|---|
| 1 | 健康检查连续失败 / 容器重启 | **立即** |
| 2 | 5xx 错误率 > 1% 持续 5 分钟 | **立即** |
| 3 | **磁盘 > 85%** | 工作时间 |
| 4 | **`hikaricp_connections_pending` > 0 持续 5 分钟** | 工作时间 |

**内部系统不需要 7×24 值班**，微信/钉钉机器人推一条就够，别一上来搭 PagerDuty。

可选第 5 条（等有了基线数据再定阈值）：非 SSE 接口 P95 > 500ms 持续 10 分钟。

### 11.7 明确不建议做的

| 不做 | 原因 |
|---|---|
| ELK / Loki 日志聚合 | 单体一个进程，`docker logs` + traceId 已经够用 |
| Jaeger / Zipkin 分布式追踪 | 单体不跨进程，traceId 串日志就够 |
| 7×24 值班 / PagerDuty | 内部系统，钉钉机器人足够 |
| 一上来埋几十个业务指标 | 告警疲劳的源头。**先上 11.4 那七个，用一个月再说** |

### 11.8 关于时机：监控是唯一该"早于触发条件"的建设

`scaling-path.md` 把"立监控"放在阶段 1（200~500 人），触发条件包括
「**API P95（非 LLM 链路）> 500ms**」和「JVM 老年代持续 > 80%」。

**但这里有个循环：没有监控，你怎么知道 P95 是多少？**
CPU 还能 `docker stats` 手工看一眼，**但 API P95 和老年代趋势，不装监控根本测不出来。**

> **其他优化都遵循"触发式演进"，唯独监控例外——它本身就是测量触发条件的尺子。**
> 没有尺子，你连自己该不该优化都不知道，只能靠感觉，**而靠感觉做性能优化是最贵的做法。**

这不意味着现在就要停下手上的活。而是说：**当你开始认真考虑"要不要优化性能"的那一刻，
第一件事应该是装监控，而不是凭猜测改代码。** P0 的半天投入，换来从此不用再猜。

---

## 附：一句话索引

| 主题 | 一句话 |
|---|---|
| 模块边界 | Java 没有"只给某几个包看"的能力，边界靠 Modulith + ArchUnit 在**测试期**强制 |
| Facade | 外观/门面模式，**是思想不是框架能力**，JDK 1.0 就能写；框架只负责在你违反时拍你一巴掌 |
| 虚拟线程 | 不让计算变快，让**等待变廉价**；解决了 JDK 8"代码好写"与"扛并发"的二选一 |
| 并发上限 | 由**最稀缺的有界资源**决定；本项目是**供应商信号量 10**，加机器无用 |
| 连接池优化 | 顺序是：**事务别套外部 IO → 索引 → 消灭 N+1 → 缓存 → 调大池子**，Redis 排第 4 |
| 实例 | 一个进程 = 一次 `java -jar` = **整个项目**；模块在运行时不存在 |
| 微服务分界 | **拆 jar 不叫微服务，拆进程才叫**；它是组织扩展的解药，不是性能的 |
| 多实例前提 | **无状态**四件事：session / 本地缓存 / 定时任务 / 本地文件 |
| Redis | **内存**让它快，**单线程**让它安全；价值是"多进程共享"不是"快" |
| 登录态 | 本质是"多进程共享的状态"；取舍在**能否主动踢人** vs **是否依赖中心存储** |
| 监控 | 日志答"张三那个请求怎么了"，指标答"现在所有人过得好吗"；**先发现，才知道要排查什么** |
