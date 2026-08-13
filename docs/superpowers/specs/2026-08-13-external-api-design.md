# 应用对外 API（`/v1/apps/{appKey}/**`）设计

> 日期：2026-08-13　范围：路由三族的第三族落地，本轮只做 workflow 触发
> 关联文档：`api-standards.md` §1/§2.1/§3.1/§4/§6、`code-organization.md` §4.4、
> `data-model.md` §1/§3、`database-standards.md` §1.3/§7、`deployment.md` 第 4 条请求流

## 1. 背景与本轮目标

`api-standards.md` 第 1 节定义了路由三族，第三族 `/v1/apps/{appKey}/**` 的契约写得很完整
（认证方式、id 不暴露自增、游标分页、`API Key → 配额 → 业务` 的顺序），`data-model.md`
也登记了 `app_api_key` 表——**但代码里一行都没有**。

现状是「门开着，门后没房间」：`SecurityConfig.java:56` 有

```java
.requestMatchers("/v1/apps/**").permitAll()
```

而全仓库再无第二处 `/v1/apps` 的出现。当前是 404，不构成漏洞，但这是个埋着的坑——
**谁将来加了第一个 controller，安全管道不会拦他**。本轮顺带把这个坑焊死。

`deployment.md` 第 4 条请求流「工作流 API 触发：第三方系统 → nginx `/v1/apps/{appKey}/**`
→ server（API Key 校验 → 配额）」当前跑不通，这是唯一一条文档承诺但不可用的链路。

### 本轮做

| # | 内容 |
|---|---|
| 1 | `app.app_key` 列（应用公开随机标识）+ `app_api_key` 表 + `workflow_run.external_id` 列 |
| 2 | infra：`ApiKeyAuthenticator` 接口（依赖倒置）+ `ApiKeyAuthenticationFilter` + 安全管道接线 |
| 3 | app：API Key 生成/校验/CRUD + `AppApiKeyAuthenticator` 实现 + 站内管理接口 |
| 4 | workflow：`POST /v1/apps/{appKey}/workflows/run`、`GET /v1/apps/{appKey}/workflows/runs/{runId}` |
| 5 | 前端：应用列表页「API 密钥」对话框（无 UI 就无法生成 key = 功能不可用，必须做） |
| 6 | 测试、文档回写、自检手册、人工验收 |

### 本轮不做（记账，别以为漏了）

- **对话族对外 API**（`/v1/apps/{appKey}/chat/**`）与 `conversation.external_id` 列。
  用户 2026-08-13 已拍板机制（加随机外部标识列），但本轮范围是 workflow 触发；
  没有调用方就加列属于预防式建设，违反 `scaling-path.md` 开篇原则。**机制已定，下轮直接照做，不用再议。**
- **对外 API 的 SSE**。workflow 同步执行，一次 POST 拿完整结果即可。
- **`last_used_at`（key 最后使用时间）**。每次请求一次 UPDATE 是写放大，为一个
  nice-to-have 不值得。真需要时加一列即可。
- **key 级启停开关**。一期从简：不用了就删（软删）。
- **对外 API 的 IP/Key 级限流**。一期限流口径是「供应商并发信号量 + 每日 Token 配额」
  （CLAUDE.md），配额已在 `WorkflowRunService.run` 里查。`infra/ratelimit/` 目前是空目录，本轮不填。
- **`Idempotency-Key`**。`api-standards.md` §6 末条已明确列为二期观察项。
- **运行历史列表对外**（`GET .../workflows/runs` 游标分页）。第三方拿得到自己那次的
  `runId`，不需要翻别人的历史；开列表接口等于给第三方开一扇看全 app 运行记录的窗。

## 2. 现状核查（2026-08-13 逐项读过代码）

| 项 | 结论 |
|---|---|
| `/v1/apps/**` 实现 | **零**。仅 `SecurityConfig.java:56` 一行 permitAll |
| `app_api_key` 表 | **不存在**。27 个迁移脚本全文搜不到 |
| `app.app_key` 列 | **不存在**（`V7__create_app.sql` 无此列） |
| `workflow_run.external_id` | **不存在**（`V21` 无此列） |
| `WorkflowRunService.run(appId, inputs, user)` | 存在，前置检查顺序含 `usageFacade.checkQuota`，**可直接复用，签名不改** |
| `AppFacade` | 有 `findRunnableChatApp` / `findWorkflowApp`，**缺按 appKey 查**，本轮加方法（只增不改） |
| `CurrentUser(userId, username, role)` | infra 提供，`WorkflowRunService` 只用到 `userId()` |
| `identity` 模块 | `api/` 包**是空的**，无 Facade；`code-organization.md` §1 明文「禁止依赖 identity」 |
| `SecretCipher` | infra 已有（AES 加解密），但**本轮不用**——理由见决策 3 |
| `infra/ratelimit/` | 空目录 |

## 3. 决策记录

| # | 决策 | 选择 | 理由 |
|---|---|---|---|
| 1 | `appKey` 是什么 | `app` 表加 `app_key` 列，32 位十六进制（`gen_random_uuid()` 去横线），**全局唯一（不带 `where deleted=false`）** | `api-standards.md` §1「appKey 是应用的公开随机标识，仅定位应用」。唯一索引不排除软删行——否则删掉重建可能撞上旧 key，让旧调用方误打到新应用。它**不是密钥**，可以出现在日志和 URL 里 |
| 2 | 用什么生成随机串 | PG 内建 `gen_random_uuid()`，且**由 DB column default 生成，不在 Java 里生成**，统一 32 hex | PG13+ 内建，**不需要 pgcrypto 扩展**（`V1__init_extensions.sql` 只启用了 vector）。122 位熵，防枚举足够。<br>**2026-08-13 执行中修正**：原方案是 Java 侧在 `AppService.create` / `WorkflowRunStore.createRun` 生成，实施 Task 2 时全量回归炸出 21 个错——大量测试**直接用 mapper 插实体**、不走 service，NOT NULL 立刻违约。改用 DB default 后零测试改动全绿。更本质的理由：它是「每行都必须有」的不变量而非业务决策，放 default 则任何插入路径（service / 测试直插 / 手工 SQL / 将来的新代码）都不可能产出没有标识的行；放 Java 里则每个插入点都得记得写，漏一个就是线上 500 |
| 3 | token 怎么存 | **SHA-256 哈希（hex，无盐）**，明文只在创建时返回一次 | ①不存明文、不可逆，库泄露不等于 key 泄露；②**刻意不用 BCrypt**——BCrypt 故意慢（~100ms），对外 API 每个请求验一次是纯延迟税，而 token 是 32 字节 `SecureRandom`（256 位熵），字典/彩虹表在数学上不可能，慢哈希收益为零。这是与用户密码的关键区别；③**刻意不用 `SecretCipher`**——加密意味着可解密回显，我们不需要回显，哈希更安全；④无盐是必要的：确定性哈希才能建唯一索引做 O(1) 查找 |
| 4 | token 格式 | `hfy_` + Base64URL(32 随机字节) 无填充 = 47 字符 | 固定前缀便于日志识别与泄露扫描（GitHub secret scanning 的通行做法）。库里另存 `token_prefix`（明文前 12 字符）供 UI 列表展示 |
| 5 | 外部调用的身份主体 | **key 的创建者**（`app_api_key.creator_id`），用户 2026-08-13 拍板 | 谁开的 key 谁担责，配额可按人区分；对比「算 app owner」——多人给同一 app 开 key 时用量混在一起，追不到人 |
| 6 | 合成的 `CurrentUser` | `new CurrentUser(creatorId, "apikey:" + tokenPrefix, ROLE_MEMBER)` | **role 恒为 member，即使创建者是 admin**——对外调用永远不该携带管理员权限，这是安全增益不是妥协。username 用 `apikey:hfy_xxxxxxxx` 让日志能定位到具体哪把 key |
| 7 | 鉴权代码放哪 | **依赖倒置**：`infra` 定义 `ApiKeyAuthenticator` 接口，`app` 模块提供实现，`infra` 的过滤器注入接口 | 数据在 app 模块，但 `infra` 只能依赖 `common`（`code-organization.md` §1），不能 import app。倒置后：app→infra（白名单已允许）、infra→自己的接口，无违规，Modulith 通过。好处是鉴权留在安全管道里，`API Key(401) → 配额(429) → 业务` 的顺序天然成立 |
| 8 | 对外 run id | `workflow_run` 加 `external_id`（32 hex，唯一），对外只出它 | `api-standards.md` §4「对外 API 只出现随机标识」。用户 2026-08-13 拍板此机制 |
| 9 | 对外响应体 | 新建 `ExternalRunResponse`，**不复用站内 `RunResponse`** | 站内 `RunResponse` 带 `nodeRuns`（逐节点日志，含内部节点 id 与每个节点的输入输出）——那是内部实现细节，泄露给第三方等于把画布结构和中间数据全给出去 |
| 10 | 错误码 | **一个新码都不加**，全部复用通用段 10xxx | `api-standards.md` §5.4 条 1「优先复用通用段」。凭证无效=10002/401、应用不存在=10005/404、应用停用=10006/409（沿用 `run()` 现有行为）、配额=14001/429（usage 已有）。AI 最容易在这里乱发明 16003，明令禁止 |
| 11 | 401 的 message | **统一「凭证无效」，不区分**「应用不存在 / token 错 / token 不属于该 app」 | 区分等于给攻击者一个 appKey 枚举探针。三种情况同一响应 |
| 12 | 站内管理接口路由 | `/api/v1/app/apps/{id}/api-keys`（GET/POST）、`/api/v1/app/apps/{id}/api-keys/{keyId}`（DELETE） | 复数 kebab-case、嵌套两级——`api-standards.md` §2.1 正好拿 `/api-keys` 举过例。**不用 PATCH**（本轮无更新语义） |
| 13 | 管理接口权限 | owner 或 Admin | `data-model.md` §3「从属对象随父资源判定」，与 `AppService.assertCanModify` 同一把尺子 |
| 14 | 前端放哪 | `AppList.vue` 行操作加「API 密钥」按钮 → 对话框，**仅 `type=workflow` 的行显示** | 目前没有应用详情页（`views/app/` 只有 AppList.vue），为一个卡片新建整页不划算。本轮对外 API 只有 workflow 族，非 workflow 应用显示按钮属误导 |

## 4. 目标形态

### 4.1 鉴权管道（本轮的核心改动）

```
请求 /v1/apps/{appKey}/workflows/run
  │
  ├─ ApiKeyAuthenticationFilter        ← 新增。只处理 /v1/apps/**
  │    ├─ 取 path 第 3 段 = appKey
  │    ├─ 取 Authorization: Bearer <token>
  │    ├─ 缺失/格式错          → 401 (10002) 终止
  │    ├─ ApiKeyAuthenticator.authenticate(appKey, rawToken)
  │    │    └─ SHA-256(rawToken) → 查 app_api_key → 校验 app_id 与 appKey 对应的 app 一致
  │    ├─ 空                   → 401 (10002)「凭证无效」终止（三种失败同一响应，决策 11）
  │    └─ 有值                 → SecurityContext 放入合成 CurrentUser(creatorId, "apikey:xxx", member)
  │
  ├─ JwtAuthenticationFilter           ← 改动：shouldNotFilter 跳过 /v1/apps/**
  │
  └─ ExternalWorkflowController → WorkflowRunService.run(appId, inputs, user)
                                    └─ 内部已有 usageFacade.checkQuota → 429
```

**⚠️ 这里有一个会静默炸掉的坑，必须按上面这样做**：`JwtAuthenticationFilter` 见到
`Authorization: Bearer ...` 就会当 JWT 解析，解析失败直接写 401 并终止链
（见该类第三种走向）。API Key 也是 `Bearer` 开头，所以**不隔离的话，无论 ApiKey 过滤器
放前放后，请求都会被 JWT 过滤器打成 401**。两个过滤器必须按路径互斥：

- `ApiKeyAuthenticationFilter.shouldNotFilter()` → `!path.startsWith("/v1/apps/")`
- `JwtAuthenticationFilter.shouldNotFilter()` → `path.startsWith("/v1/apps/")`

另外照抄 `JwtAuthenticationFilter` 的 `shouldNotFilterAsyncDispatch() → false`
（否则异步分派时安全上下文丢失而 403，那个坑已经踩过一次）。

**降级行为**：`ApiKeyAuthenticator` bean 不存在时（测试切片、或将来 app 模块被裁剪），
过滤器一律返回 401，**不放行**。这就是把「门后没房间」的隐患焊死的地方。

### 4.2 接口清单

**对外族（本轮新增，2 个）**

```
POST /v1/apps/{appKey}/workflows/run
Authorization: Bearer hfy_xxxxx...
{ "inputs": { "topic": "..." } }
→ 200 { "code":200, "message":"success", "data": {
     "runId": "9f2c...32hex", "status": "succeeded",
     "outputs": {...}, "errorMessage": null, "elapsedMs": "1234",
     "createTime": "2026-08-13T10:30:00+08:00" }, "traceId": "..." }

GET /v1/apps/{appKey}/workflows/runs/{runId}
→ 同上结构
```

- 运行失败是**合法终态**：`status=failed` + `errorMessage`，HTTP 仍 200（沿用 W1 拍板 #7）。
- `elapsedMs` 是 Long → 全局序列化为字符串（`api-standards.md` §4，一刀切无例外）。
- `GET` 必须校验**该 run 属于该 appKey 对应的 app**，否则拿别人的 runId 能跨 app 读——
  返回 10005/404，不返回 403（不确认存在性）。

**站内族（本轮新增，3 个）**

```
GET    /api/v1/app/apps/{id}/api-keys          → [{ id, name, tokenPrefix, createTime }]
POST   /api/v1/app/apps/{id}/api-keys          { "name": "生产环境" }
                                               → { id, name, tokenPrefix, token, createTime }
                                                 ↑ token 明文，只此一次
DELETE /api/v1/app/apps/{id}/api-keys/{keyId}  → 软删，幂等
```

`GET` 响应**永远不含 `token` 字段**（`JsonInclude.ALWAYS` 会输出 null，前端据此显示
「创建时已展示，无法再次查看」）。

### 4.3 数据模型（V28 一个迁移搞定）

```sql
-- app 表加公开标识
alter table app add column app_key text;
update app set app_key = replace(gen_random_uuid()::text, '-', '') where app_key is null;
alter table app alter column app_key set not null;
create unique index app_app_key_uq on app (app_key);   -- 刻意不带 where deleted=false（决策 1）

-- API Key 表
create table app_api_key (
    id           bigint      generated always as identity primary key,
    app_id       bigint      not null,
    name         text        not null check (char_length(name) <= 50),
    token_hash   text        not null,
    token_prefix text        not null,
    creator_id   bigint      not null,
    deleted      boolean     not null default false,
    create_time  timestamptz not null default now(),
    update_time  timestamptz not null default now()
);
create unique index app_api_key_hash_uq on app_api_key (token_hash) where deleted = false;
create index app_api_key_app_idx on app_api_key (app_id) where deleted = false;

-- 对外运行标识
alter table workflow_run add column external_id text;
update workflow_run set external_id = replace(gen_random_uuid()::text, '-', '') where external_id is null;
alter table workflow_run alter column external_id set not null;
create unique index workflow_run_external_id_uq on workflow_run (external_id);
```

DDL 安全（`database-standards.md` §7）：`add column` 无默认值是 O(1) 元数据操作；
两处全表 `update` 在当前规模（app 数十行、workflow_run 数千行）是秒级，可接受。
`app_id`/`creator_id` 跨模块弱引用不建外键（`data-model.md` §3 条 1）。

## 5. 文件清单

**新增（后端 14）**

```
server/src/main/resources/db/migration/V28__create_app_api_key.sql
server/src/main/java/com/hify/infra/security/ApiKeyAuthenticator.java
server/src/main/java/com/hify/infra/security/ApiKeyIdentity.java
server/src/main/java/com/hify/infra/security/ApiKeyAuthenticationFilter.java
server/src/main/java/com/hify/app/entity/AppApiKey.java
server/src/main/java/com/hify/app/mapper/AppApiKeyMapper.java
server/src/main/java/com/hify/app/service/AppApiKeyService.java
server/src/main/java/com/hify/app/service/AppApiKeyAuthenticator.java
server/src/main/java/com/hify/app/controller/AppApiKeyController.java
server/src/main/java/com/hify/app/dto/CreateApiKeyRequest.java
server/src/main/java/com/hify/app/dto/ApiKeyResponse.java
server/src/main/java/com/hify/workflow/controller/ExternalWorkflowController.java
server/src/main/java/com/hify/workflow/dto/ExternalRunResponse.java
server/src/main/java/com/hify/workflow/service/ExternalWorkflowService.java
```

**修改（后端 7）**

```
server/src/main/java/com/hify/infra/security/SecurityConfig.java     ← 接线新过滤器
server/src/main/java/com/hify/infra/security/JwtAuthenticationFilter.java ← shouldNotFilter
server/src/main/java/com/hify/app/entity/App.java                    ← appKey 字段
server/src/main/java/com/hify/app/service/AppService.java            ← create 时生成 appKey
server/src/main/java/com/hify/app/api/AppFacade.java                 ← 加 findAppIdByKey（只增）
server/src/main/java/com/hify/app/service/AppFacadeImpl.java         ← 实现
server/src/main/java/com/hify/workflow/entity/WorkflowRun.java       ← externalId 字段
server/src/main/java/com/hify/workflow/service/WorkflowRunStore.java ← createRun 生成 externalId
server/src/main/java/com/hify/workflow/mapper/WorkflowRunMapper.java ← byExternalId 查询
```

**新增（测试 6）**

```
server/src/test/java/com/hify/app/service/AppApiKeyServiceTest.java
server/src/test/java/com/hify/app/controller/AppApiKeyControllerTest.java
server/src/test/java/com/hify/infra/security/ApiKeyAuthenticationFilterTest.java
server/src/test/java/com/hify/workflow/controller/ExternalWorkflowControllerTest.java
server/src/test/java/com/hify/workflow/service/ExternalWorkflowServiceTest.java
web/src/views/app/__tests__/ApiKeyDialog.spec.ts
```

**新增/修改（前端 3）**

```
web/src/views/app/components/ApiKeyDialog.vue   （新增）
web/src/views/app/AppList.vue                   （改：行操作加按钮）
web/src/api/app.ts                              （改：三个 key 接口）
```

**文档（4）**

```
docs/architecture/api-standards.md    ← §1 补「对外 API 已落地范围」
docs/architecture/data-model.md       ← 表清单 19→21，补 app_api_key 字段说明与 external_id
docs/architecture/deployment.md       ← 第 4 条请求流从「规划」变「已实现」
docs/self-check.md                    ← 追加本轮验收章节
```

## 6. 契约与关键细节

### 6.1 `ApiKeyAuthenticator`（infra 侧接口，签名只用 JDK + infra 类型）

```java
public interface ApiKeyAuthenticator {
    /** 校验通过返回身份；appKey 不存在 / token 错 / token 不属于该 app 一律返回 empty（决策 11）。 */
    Optional<ApiKeyIdentity> authenticate(String appKey, String rawToken);
}

public record ApiKeyIdentity(Long appId, CurrentUser user) {}
```

### 6.2 token 生成与校验

```java
// 生成（创建 key 时，一次）
byte[] raw = new byte[32];
new SecureRandom().nextBytes(raw);
String token = "hfy_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
String hash = sha256Hex(token);              // 存库
String prefix = token.substring(0, 12);      // 存库，供 UI 展示

// 校验（每次请求）
String hash = sha256Hex(rawToken);           // 按唯一索引查，O(1)
```

`sha256Hex` 用 JDK `MessageDigest`，不引第三方依赖。

### 6.3 已知限制（诚实记账，不要假装解决）

**无法感知创建者账号被停用/删除。** `app_api_key.creator_id` 指向 `sys_user`，但
`code-organization.md` §1 明文禁止依赖 `identity`，且 `identity/api/` 目前是空包、无 Facade。
所以某人被停用后，他之前开的 key 仍然可用。

缓解与留账：
- 短期：管理员停用用户时，需手动删除其名下 key（写进自检手册的运维提示）；
- 长期：`identity` 出 `IdentityFacade.isActive(userId)`，`app` 模块加依赖后在校验链里补一步。
  这是个真实的架构缺口，**不要在本轮偷偷 import identity 绕过 Modulith**。

### 6.4 nginx

**无需改 nginx 配置**——已核实 `deploy/nginx/nginx.conf:65` 有

```nginx
    # 应用对外 API（第 4 轮做后端，先把门开好）
    location /v1/ {
        proxy_pass http://hify-server:8080;
        ...
    }
```

容器化那轮就把门开好了，本轮正好把门后的房间盖上。注释里的「第 4 轮」是当时的排期说法，
文档回写时顺手改成「2026-08-13 已落地」。

## 7. 测试与验收计划

### 7.1 自动化测试

| 测试 | 覆盖 |
|---|---|
| `AppApiKeyServiceTest` | 生成的 token 前缀/长度；同一明文哈希稳定；校验成功/token 错/跨 app（token 属于 A 却用 B 的 appKey）；非 owner 非 admin 创建→403；删除幂等 |
| `ApiKeyAuthenticationFilterTest` | 无 Authorization→401；非 Bearer→401；authenticator 返回 empty→401 且 message 为「凭证无效」；成功→SecurityContext 里是 member 角色（**即使 creator 是 admin**）；非 `/v1/apps/**` 路径不经过本过滤器 |
| `ExternalWorkflowControllerTest` | 触发返回 `ExternalRunResponse` 且**不含 nodeRuns 字段**；`runId` 是 32 hex 不是自增 id；查询他 app 的 runId→404 |
| `ExternalWorkflowServiceTest` | appKey→appId 解析失败→404；失败运行返回 status=failed 且 HTTP 200 |
| `AppApiKeyControllerTest` | POST 响应含 token；GET 响应 token 为 null |
| `ApiKeyDialog.spec.ts` | 新建后展示明文并可复制；列表只显示前缀；删除二次确认 |
| 既有 `ModularityTests` / `LayerRulesTest` | 必须全绿——尤其确认 app→infra 的接口实现没触发环 |

**故意搞错（`testing-standards.md` 的用法）**：把 `JwtAuthenticationFilter.shouldNotFilter`
的判断改反，确认 `ExternalWorkflowControllerTest` 变红。这一步证明 §4.1 那个坑真的被测试守着，
而不是碰巧没触发。

### 7.2 人工验收（写进 `docs/self-check.md`）

1. 前端建一个 workflow 应用 → 画布拉通 → 「API 密钥」新建一把 → 复制明文
2. `curl -X POST http://localhost/v1/apps/<appKey>/workflows/run -H "Authorization: Bearer <token>" -d '{"inputs":{...}}'`
   → 返回 succeeded + outputs
3. 用**错的 token** 调 → 401 `{"code":10002,"message":"凭证无效"}`
4. 用**别的 app 的 appKey** 配这把 token 调 → 同样 401，且 message 完全一致（决策 11）
5. 拿 `runId` 调 GET → 同一份结果；把 appKey 换成另一个 app 的 → 404
6. 带**站内 JWT**（不带 API Key）调对外 API → 401（证明对外族不吃 JWT）
7. 站内 GET 列表 → `token` 字段为 null
8. 把当日配额调到 0 → 调对外 API → 429 `{"code":14001}`（证明配额顺序在鉴权之后）
9. 前端删除 key → 再用它调 → 401

### 7.3 已知风险与逃生路

| 风险 | 逃生 |
|---|---|
| 两个过滤器路径互斥写错，站内接口集体 401 | 改动只在 `shouldNotFilter` 两个方法，回滚即恢复；验收第 6 条专门测这个 |
| V28 全表 update 在大表上卡住 | 当前 workflow_run 规模是千行级；真卡了可拆成分批 update 的补充脚本，**禁止改 V28**（已合并迁移不可改） |
| `app_key` 唯一索引不带 `where deleted` 与既有软删习惯不一致 | 这是刻意的（决策 1），在迁移脚本里写注释说明，避免下次有人「顺手修正」 |
