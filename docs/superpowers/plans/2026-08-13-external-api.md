# 应用对外 API（workflow 触发）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让第三方系统凭 App API Key 通过 `/v1/apps/{appKey}/workflows/run` 触发工作流并取回结果，
把 `api-standards.md` 路由三族里唯一没实现的一族补齐，同时焊死 `SecurityConfig` 里
「permitAll 但门后没房间」的隐患。

**Architecture:** 一个 Flyway 迁移（`app.app_key` 列 + `app_api_key` 表 + `workflow_run.external_id` 列）；
infra 用**依赖倒置**接一条 API Key 鉴权管道（接口在 infra、实现在 app，绕开「infra 不能依赖业务模块」）；
app 模块负责 token 生成/SHA-256 校验/站内 CRUD；workflow 新增一个薄的对外 controller，
`WorkflowRunService.run` **签名与实现一字不改**直接复用。前端在应用列表加一个密钥对话框。

**Tech Stack:** Spring Boot 3 + Spring Security 6 + MyBatis-Plus + PostgreSQL 16 +
JUnit5/Mockito/AssertJ + ArchUnit 1.4；前端 Vue 3 + Element Plus + vitest。

**Spec:** `docs/superpowers/specs/2026-08-13-external-api-design.md`

## Global Constraints

- **一个新错误码都不加**（spec 决策 10）。凭证无效=`CommonError.UNAUTHORIZED`(10002)、
  不存在=`NOT_FOUND`(10005)、停用=`CONFLICT`(10006)、配额=usage 既有 14001。
  看到自己想写 `AppError.API_KEY_xxx` 就是走错了。
- **`WorkflowRunService.run(Long, Map, CurrentUser)` 签名与方法体一字不改。** 对外链路复用它，
  配额检查、图校验、状态机收尾全部白拿。已全量 grep 确认调用点仅
  `WorkflowController:54` 一处，本轮新增第二处。
- **禁止 import `com.hify.identity.**`。** 创建者账号是否停用查不了，这是已知限制
  （spec §6.3），照实留账，不要为了「更完整」偷偷加依赖破坏 Modulith。
- **不动 conversation 模块任何文件。** 对话族对外 API 不在本轮（spec §1）。
- **对外响应体禁止复用 `RunResponse`。** 它带 `nodeRuns`，泄露画布内部结构（spec 决策 9）。
- 后端 TDD：先写失败测试、**亲眼看红并贴输出**，再实现看绿。
- 跑测试**不要 grep `BUILD SUCCESS`**（`-q` 会静音，见 memory `mvn-quiet-verify-pitfall`），
  看 `Tests run:` 汇总行与 EXIT 码。
- 前端：优先用 Element Plus 现成组件与 `@element-plus/icons-vue`，不自造轮子
  （`frontend-standards.md` §5.9）；**框架警告零容忍**，控制台出现 Vue warn 即算失败。
- 每 Task 一次 commit，中文 commit message。
- **不 push**（由用户决定）。

---

### Task 1: 数据层——V28 迁移 + 三处实体字段

**Files:**
- Create: `server/src/main/resources/db/migration/V28__create_app_api_key.sql`
- Create: `server/src/main/java/com/hify/app/entity/AppApiKey.java`
- Create: `server/src/main/java/com/hify/app/mapper/AppApiKeyMapper.java`
- Modify: `server/src/main/java/com/hify/app/entity/App.java`（加 `appKey` 字段 + getter/setter）
- Modify: `server/src/main/java/com/hify/workflow/entity/WorkflowRun.java`（加 `externalId`）

**Interfaces:**
- Produces: `AppApiKey` 实体、`AppApiKeyMapper extends BaseMapper<AppApiKey>`，
  `App.getAppKey()`、`WorkflowRun.getExternalId()`。Task 3/5 消费。
- 本 Task **不接线任何业务逻辑**，跑完系统行为与现在完全一致。

- [ ] **Step 1: 写 V28 迁移**

按 spec §4.3 的 SQL 逐字写。三处必须带注释说明**为什么**：

```sql
-- V28：应用对外 API 地基（spec 2026-08-13-external-api-design.md §4.3）。
-- 跨模块 app_id/creator_id 只存 id 不建外键（data-model.md §3 条1）。

-- ① app 公开随机标识。gen_random_uuid() 是 PG13+ 内建，不需要 pgcrypto
--    （V1 只启用了 vector），去横线得 32 位十六进制。
alter table app add column app_key text;
update app set app_key = replace(gen_random_uuid()::text, '-', '') where app_key is null;
alter table app alter column app_key set not null;
-- ⚠️ 刻意不带 where deleted = false（与本项目其它唯一索引的习惯不同，别"顺手修正"）：
--    appKey 必须全局唯一，含软删行。否则删掉重建的应用可能撞上旧 key，
--    让还在用旧 key 的调用方静默打到一个全新的应用上。
create unique index app_app_key_uq on app (app_key);
comment on column app.app_key is '应用公开随机标识，出现在对外 API 路径 /v1/apps/{appKey}/**；非密钥，可入日志';
```

`app_api_key` 表与 `workflow_run.external_id` 照 spec §4.3 写完。
`token_hash` 的唯一索引带 `where deleted = false`（软删的 key 释放哈希占用，语义正确）。

- [ ] **Step 2: 三个实体类**

`AppApiKey` 继承 `common.BaseEntity`，`@TableName("app_api_key")`，字段
`appId / name / tokenHash / tokenPrefix / creatorId`。类注释写明「tokenHash 是 SHA-256 hex，
明文不落库、只在创建响应里出现一次」。

`App` 加 `private String appKey;` 与 getter/setter，注释指向 spec 决策 1。
`WorkflowRun` 加 `private String externalId;` 与 getter/setter。

- [ ] **Step 3: 跑迁移验证**

```bash
cd server && mvn -q flyway:info 2>/dev/null || true
mvn test -Dtest=ModularityTests
docker compose --profile db up -d postgres   # 若未起
```

启动一次应用让 Flyway 跑 V28，然后核对：

```bash
docker compose exec postgres psql -U hify -d hify -c "\d app_api_key"
docker compose exec postgres psql -U hify -d hify -c "select id, name, app_key from app limit 5;"
```

**红灯**：`app_key` 有 null 或有重复 → V28 的回填写错了，修脚本重来（此时 V28 尚未合并，可改）。

- [ ] **Step 4: commit**

```bash
git add -A && git commit -m "feat(app): V28 对外 API 地基——app_key 列、app_api_key 表、workflow_run.external_id"
```

---

### Task 2: infra 安全管道——API Key 过滤器（原子单元，不可拆）

> **为什么这三个文件必须同一个 Task**：注册新过滤器、让 JWT 过滤器让路、安全配置接线
> 是一个耦合整体。只做其中一两个，要么站内接口集体 401，要么对外请求被 JWT 过滤器打成 401
> （见 spec §4.1 的坑）。中间态不可交付。

**Files:**
- Create: `server/src/main/java/com/hify/infra/security/ApiKeyAuthenticator.java`
- Create: `server/src/main/java/com/hify/infra/security/ApiKeyIdentity.java`
- Create: `server/src/main/java/com/hify/infra/security/ApiKeyAuthenticationFilter.java`
- Modify: `server/src/main/java/com/hify/infra/security/JwtAuthenticationFilter.java`
- Modify: `server/src/main/java/com/hify/infra/security/SecurityConfig.java`
- Test: `server/src/test/java/com/hify/infra/security/ApiKeyAuthenticationFilterTest.java`

**Interfaces:**
- Produces: `ApiKeyAuthenticator`（Task 3 由 app 模块实现）、`ApiKeyIdentity(Long appId, CurrentUser user)`。
- **本 Task 结束时 `/v1/apps/**` 一律 401**（还没有 authenticator 实现）。这是预期中间态，
  且比当前的 permitAll **更安全**，可以交付。

- [ ] **Step 1: 写失败测试**

`ApiKeyAuthenticationFilterTest` 用 `MockHttpServletRequest/Response` + `MockFilterChain`
直接驱动过滤器（不起 Spring 上下文）。六条：

```java
@Test void 无Authorization头返回401() { ... }
@Test void 非Bearer前缀返回401() { ... }
@Test void authenticator返回empty时401且message为凭证无效() { ... }
@Test void 校验通过时上下文里是member角色即使创建者是admin() {
    // authenticator 返回 CurrentUser(7L, "apikey:hfy_abc", ROLE_ADMIN) —— 故意给 admin
    // 断言 SecurityContext 里的权限只有 ROLE_MEMBER（spec 决策 6）
}
@Test void 非v1apps路径不进入本过滤器() { /* shouldNotFilter 返回 true */ }
@Test void authenticator缺失时一律401不放行() { /* ObjectProvider 空 */ }
```

跑一次，**贴出红色输出**。

- [ ] **Step 2: 接口与 record**

```java
public interface ApiKeyAuthenticator {
    Optional<ApiKeyIdentity> authenticate(String appKey, String rawToken);
}

public record ApiKeyIdentity(Long appId, CurrentUser user) {}
```

`ApiKeyAuthenticator` 的 javadoc 必须写清「三种失败（appKey 不存在 / token 错 /
token 不属于该 app）一律返回 empty，不区分——区分等于给攻击者枚举探针」。

- [ ] **Step 3: `ApiKeyAuthenticationFilter`**

关键点逐条落地：

```java
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final String PREFIX = "/v1/apps/";

    private final ObjectProvider<ApiKeyAuthenticator> authenticatorProvider;  // ← 可缺失
    private final SecurityResponseWriter responseWriter;

    /** 只处理对外族；其余路径交给 JwtAuthenticationFilter。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(PREFIX);
    }

    /** 照抄 JwtAuthenticationFilter：异步分派时必须重跑，否则上下文丢失被打成 403。 */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(...) {
        String appKey = extractAppKey(request.getRequestURI());   // path 第 3 段
        String header = request.getHeader("Authorization");
        if (appKey == null || !StringUtils.hasText(header) || !header.startsWith("Bearer ")) {
            reject(response); return;
        }
        ApiKeyAuthenticator authenticator = authenticatorProvider.getIfAvailable();
        if (authenticator == null) { reject(response); return; }   // 降级：拒绝，不放行

        Optional<ApiKeyIdentity> identity =
                authenticator.authenticate(appKey, header.substring("Bearer ".length()));
        if (identity.isEmpty()) { reject(response); return; }

        // role 恒 member：对外调用永不携带管理员权限（spec 决策 6）
        var auth = new UsernamePasswordAuthenticationToken(
                identity.get().user(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + CurrentUser.ROLE_MEMBER.toUpperCase())));
        auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(auth);
        filterChain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response) throws IOException {
        SecurityContextHolder.clearContext();
        responseWriter.write(response, CommonError.UNAUTHORIZED, "凭证无效");
    }
}
```

`extractAppKey`：`/v1/apps/{appKey}/...` 按 `/` 切，取下标 3；越界或空返回 null。

⚠️ **合成 CurrentUser 的 role 必须在这里强制成 member**，不能信 authenticator 传回来的
（Task 3 那侧也会传 member，两层都写死是刻意的冗余——安全约束值得写两遍）。

- [ ] **Step 4: JwtAuthenticationFilter 让路**

只加一个方法，其余一字不动：

```java
    /**
     * 对外族 /v1/apps/** 由 ApiKeyAuthenticationFilter 独占，本过滤器必须让路。
     * ⚠️ 不加这个会静默炸：API Key 也是 "Bearer " 开头，本过滤器会把它当 JWT 解析失败
     * 并直接写 401 终止链，对外 API 永远调不通（spec §4.1）。
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/v1/apps/");
    }
```

- [ ] **Step 5: SecurityConfig 接线**

`/v1/apps/**` 的 `permitAll` **保留**（Spring Security 层不认识 API Key，鉴权在过滤器里做），
但把注释从「后续在该前缀加独立过滤器」改成事实描述。加：

```java
.addFilterBefore(new ApiKeyAuthenticationFilter(apiKeyAuthenticatorProvider, responseWriter),
        UsernamePasswordAuthenticationFilter.class)
```

注意放在 `JwtAuthenticationFilter` 之前或之后都可以（两者路径互斥），但**写在前面**更符合阅读顺序。
`ObjectProvider<ApiKeyAuthenticator>` 作为 `securityFilterChain` 的方法参数注入。

- [ ] **Step 6: 看绿 + 全量回归**

```bash
cd server && mvn test -Dtest='ApiKeyAuthenticationFilterTest'
mvn test    # 全量：确认站内接口没被误伤，尤其 ConversationControllerTest 的 SSE
```

- [ ] **Step 7: commit**

```bash
git add -A && git commit -m "feat(infra): API Key 鉴权管道——依赖倒置接口 + 过滤器 + 与 JWT 路径互斥"
```

---

### Task 3: app 模块——token 生成/校验 + Authenticator 实现 + Facade

**Files:**
- Create: `server/src/main/java/com/hify/app/service/AppApiKeyService.java`
- Create: `server/src/main/java/com/hify/app/service/AppApiKeyAuthenticator.java`
- Modify: `server/src/main/java/com/hify/app/api/AppFacade.java`（**只增方法**）
- Modify: `server/src/main/java/com/hify/app/service/AppFacadeImpl.java`
(本轮不改 AppService——app_key 由 DB default 生成，见计划修正)
- Test: `server/src/test/java/com/hify/app/service/AppApiKeyServiceTest.java`

**Interfaces:**
- Produces: `AppApiKeyService.create/list/delete/verify`、`AppFacade.findAppIdByKey(String)`。
  Task 4（controller）与 Task 5（workflow）消费。
- `AppFacade` 是**加方法**，既有两个方法签名不动 → 现有调用方
  （`ConversationService`、`WorkflowDraftService`）零改动。已 grep 确认。

- [ ] **Step 1: 写失败测试**

`AppApiKeyServiceTest`（mock `AppApiKeyMapper` + `AppMapper`）：

```java
@Test void 生成的token以hfy_开头且长度47()
@Test void 同一明文哈希稳定()                     // 调两次 sha256 相同
@Test void 创建响应含明文token而实体只存哈希()
@Test void 校验成功返回creator身份且role为member()
@Test void token正确但appKey属于另一个app时返回empty()   // ← 跨 app 越权，重点
@Test void appKey不存在时返回empty()
@Test void 非owner非admin创建key抛403()
@Test void 删除不存在的key不抛异常()              // 幂等
```

跑一次贴红。

- [ ] **Step 2: `AppApiKeyService`**

```java
@Service
public class AppApiKeyService {

    private static final String TOKEN_PREFIX = "hfy_";
    private static final int PREFIX_DISPLAY_LEN = 12;
    private final SecureRandom random = new SecureRandom();

    @Transactional
    public CreatedKey create(Long appId, String name, CurrentUser current) {
        App app = loadAppOrThrow(appId);
        assertCanModify(app, current);              // 与 AppService 同一把尺子（owner 或 admin）
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        AppApiKey entity = new AppApiKey();
        entity.setAppId(appId);
        entity.setName(name);
        entity.setTokenHash(sha256Hex(token));
        entity.setTokenPrefix(token.substring(0, PREFIX_DISPLAY_LEN));
        entity.setCreatorId(current.userId());
        mapper.insert(entity);
        return new CreatedKey(entity.getId(), name, entity.getTokenPrefix(), token, entity.getCreateTime());
    }

    /** 供 Authenticator 调用。三种失败一律 empty（spec 决策 11）。 */
    public Optional<ApiKeyIdentity> verify(String appKey, String rawToken) { ... }
}
```

`verify` 的实现顺序：
1. `appMapper` 按 `app_key` 查（未软删）→ 无 → empty
2. `mapper` 按 `sha256Hex(rawToken)` 查（未软删）→ 无 → empty
3. `key.getAppId().equals(app.getId())` → 不等 → empty
4. 返回 `new ApiKeyIdentity(app.getId(), new CurrentUser(key.getCreatorId(),
   "apikey:" + key.getTokenPrefix(), CurrentUser.ROLE_MEMBER))`

`sha256Hex` 私有静态方法，JDK `MessageDigest.getInstance("SHA-256")`，
`HexFormat.of().formatHex(...)`，**不引第三方依赖**。

`assertCanModify` 与 `AppService` 里的同名私有方法逻辑一致（owner 或 admin，否则
`BizException(CommonError.FORBIDDEN)`）。两处各自私有，不提取公共类——rule of three 还没到。

- [ ] **Step 3: `AppApiKeyAuthenticator`**

```java
/** infra 的 ApiKeyAuthenticator 在 app 模块的实现（spec 决策 7：依赖倒置，infra 不能 import app）。 */
@Component
public class AppApiKeyAuthenticator implements ApiKeyAuthenticator {
    private final AppApiKeyService service;
    @Override public Optional<ApiKeyIdentity> authenticate(String appKey, String rawToken) {
        return service.verify(appKey, rawToken);
    }
}
```

放在 `app/service/` 下（`code-organization.md` §2：service 是业务逻辑唯一所在地；
它不是 Facade，不放 `api/`）。

- [ ] **Step 4: `AppFacade` 加方法**

```java
    /** 按对外公开标识定位应用；不存在或已软删返回 empty。对外 API 鉴权后用它换内部 appId。 */
    Optional<Long> findAppIdByKey(String appKey);
```

> **⚠️ 计划修正（2026-08-13，执行 Task 2 时发现）**：原计划这一步还要在 `AppService.create`
> 里 `setAppKey(...)`。**取消**——`app_key` 改由 V28 的 column default 生成（spec 决策 2 已更新）。
> 原因：全量回归炸出 21 个错，大量测试直接用 mapper 插实体、不走 service，Java 侧生成救不了。
> `AppService` 本轮**一个字都不用改**。

- [ ] **Step 5: 看绿 + Modulith**

```bash
cd server && mvn test -Dtest='AppApiKeyServiceTest,ModularityTests,LayerRulesTest'
```

**红灯**：Modulith 报环 → 说明 `AppApiKeyAuthenticator` 的位置或 import 写错了，
检查是不是不小心让 infra 反向 import 了 app。

- [ ] **Step 6: commit**

```bash
git add -A && git commit -m "feat(app): API Key 生成与 SHA-256 校验 + Authenticator 实现 + Facade 按 key 定位"
```

---

### Task 4: app 模块——站内管理接口

**Files:**
- Create: `server/src/main/java/com/hify/app/controller/AppApiKeyController.java`
- Create: `server/src/main/java/com/hify/app/dto/CreateApiKeyRequest.java`
- Create: `server/src/main/java/com/hify/app/dto/ApiKeyResponse.java`
- Test: `server/src/test/java/com/hify/app/controller/AppApiKeyControllerTest.java`

**Interfaces:**
- Produces: 三个站内接口（spec §4.2）。Task 6（前端）消费。

- [ ] **Step 1: 写失败测试**（`@WebMvcTest` + mock service，照 `AppControllerTest` 的写法）

```java
@Test void 创建返回明文token()
@Test void 列表响应的token字段为null()      // ← 明文不可再次查看
@Test void 名称为空返回400()
```

- [ ] **Step 2: DTO**

```java
public record CreateApiKeyRequest(@NotBlank @Size(max = 50) String name) {}

/** token 仅创建响应有值，列表恒为 null（JsonInclude.ALWAYS 会输出 null 字段，前端据此提示）。 */
public record ApiKeyResponse(Long id, String name, String tokenPrefix, String token,
                             OffsetDateTime createTime) {}
```

- [ ] **Step 3: Controller**

挂 `@RequestMapping("/api/v1/app/apps/{appId}/api-keys")`，三个方法，
`CurrentUserHolder.current()` 取用户，只组装 `Result`，**无 try-catch、无 @Transactional、
不注入 mapper**。

- [ ] **Step 4: 看绿 + commit**

```bash
cd server && mvn test -Dtest='AppApiKeyControllerTest'
git add -A && git commit -m "feat(app): API Key 站内管理接口（创建/列表/删除）"
```

---

### Task 5: workflow 模块——对外触发与查询

**Files:**
- Create: `server/src/main/java/com/hify/workflow/controller/ExternalWorkflowController.java`
- Create: `server/src/main/java/com/hify/workflow/dto/ExternalRunResponse.java`
- Create: `server/src/main/java/com/hify/workflow/service/ExternalWorkflowService.java`
(本轮不改 WorkflowRunStore——external_id 由 DB default 生成，见计划修正)
- Modify: `server/src/main/java/com/hify/workflow/mapper/WorkflowRunMapper.java`（byExternalId）
- Test: `server/src/test/java/com/hify/workflow/service/ExternalWorkflowServiceTest.java`
- Test: `server/src/test/java/com/hify/workflow/controller/ExternalWorkflowControllerTest.java`

**Interfaces:**
- Produces: 两个对外接口。
- Consumes: `AppFacade.findAppIdByKey`（Task 3）、`WorkflowRunService.run`（既有，不改）。

- [ ] **Step 1: 写失败测试**

`ExternalWorkflowServiceTest`（mock `AppFacade` + `WorkflowRunService` + `WorkflowRunMapper`）：

```java
@Test void appKey解析不到时抛404()
@Test void 触发成功返回externalId而非自增id()
@Test void 运行失败返回status_failed且不抛异常()
@Test void 查询他app的run返回404()          // ← 跨 app 越权，重点
```

`ExternalWorkflowControllerTest`：

```java
@Test void 响应体不含nodeRuns字段()          // ← 断言 JSON 里没有该 key
@Test void runId是32位十六进制()
```

- [ ] **Step 2: `ExternalRunResponse`**

```java
/**
 * 对外运行视图。<b>刻意不复用站内 RunResponse</b>——那个带 nodeRuns（逐节点日志、
 * 内部节点 id、每个节点的中间输入输出），泄露给第三方等于把画布结构全给出去（spec 决策 9）。
 */
public record ExternalRunResponse(String runId, String status, Map<String, Object> outputs,
                                  String errorMessage, Long elapsedMs, OffsetDateTime createTime) {}
```

- [ ] **Step 3: `WorkflowRunMapper` 加按 externalId 查询**

`@Select` 的 `selectByExternalId(String externalId)`。

> **⚠️ 计划修正（2026-08-13）**：原计划这一步还要改 `WorkflowRunStore.createRun` 生成 externalId。
> **取消**——同 Task 3 Step 4，改由 V28 的 column default 生成。`WorkflowRunStore` 本轮不用改。

- [ ] **Step 4: `ExternalWorkflowService`**

```java
@Service
public class ExternalWorkflowService {

    /** appKey → appId → 复用站内 run（配额/图校验/状态机全部白拿）。 */
    public ExternalRunResponse run(String appKey, Map<String, Object> inputs, CurrentUser user) {
        Long appId = appFacade.findAppIdByKey(appKey)
                .orElseThrow(() -> new BizException(CommonError.NOT_FOUND, "应用不存在"));
        RunResponse internal = runService.run(appId, inputs, user);
        return toExternal(internal, ...);
    }

    /** 必须校验 run 归属该 app，否则拿别人的 runId 能跨 app 读（返回 404 不返回 403）。 */
    public ExternalRunResponse getRun(String appKey, String externalRunId) { ... }
}
```

⚠️ `run()` 返回的站内 `RunResponse` 没有 `externalId`。两条路二选一，**选 B**：
- ~~A：改 `RunResponse` 加字段~~ —— 污染站内 DTO，且 `WorkflowController` 也会跟着变
- **B：`ExternalWorkflowService` 拿 `internal.id()` 回查一次 `runMapper.selectById` 取 `externalId`**
  —— 一次主键查询，站内零污染

- [ ] **Step 5: `ExternalWorkflowController`**

```java
@RestController
@RequestMapping("/v1/apps/{appKey}/workflows")
public class ExternalWorkflowController {

    @PostMapping("/run")
    public Result<ExternalRunResponse> run(@PathVariable String appKey,
                                           @RequestBody(required = false) RunRequest request) {
        return Result.ok(service.run(appKey,
                request == null ? Map.of() : request.inputs(), CurrentUserHolder.current()));
    }

    @GetMapping("/runs/{runId}")
    public Result<ExternalRunResponse> getRun(@PathVariable String appKey, @PathVariable String runId) {
        return Result.ok(service.getRun(appKey, runId));
    }
}
```

`CurrentUserHolder.current()` 在这里取到的是**过滤器合成的身份**（Task 2），不是 JWT 用户。
类注释要写明这一点，否则下一个读代码的人会以为对外接口也要登录。

- [ ] **Step 6: 看绿 + 全量回归 + commit**

```bash
cd server && mvn test
git add -A && git commit -m "feat(workflow): 对外 API 触发与查询（/v1/apps/{appKey}/workflows/**）"
```

---

### Task 6: 前端——API 密钥对话框

**Files:**
- Create: `web/src/views/app/components/ApiKeyDialog.vue`
- Create: `web/src/views/app/__tests__/ApiKeyDialog.spec.ts`
- Modify: `web/src/views/app/AppList.vue`
- Modify: `web/src/api/app.ts`

- [ ] **Step 1: 写失败测试**（vitest，先红）

```ts
it('新建后展示明文 token 并可复制')
it('列表只显示前缀，不显示明文')
it('删除有二次确认')
```

- [ ] **Step 2: api 层**

`web/src/api/app.ts` 加三个函数，类型定义 `ApiKeyItem`（`token` 为 `string | null`）。

- [ ] **Step 3: `ApiKeyDialog.vue`**

`el-dialog` + `el-table`（列：名称、前缀、创建时间、操作）+ 顶部 `el-input` & `el-button` 新建。
新建成功后用 `el-alert`（`type="success"`、`:closable="false"`）展示明文 + 复制按钮，
文案写明「**此 token 只显示这一次，关闭后无法再查看**」。
复制用现有的复制方案（会话管理轮已有，照抄，别新引剪贴板库）。

- [ ] **Step 4: `AppList.vue` 接线**

行操作加「API 密钥」按钮，`v-if="row.type === 'workflow'"`（spec 决策 14）。

- [ ] **Step 5: 看绿 + 控制台零警告**

```bash
cd web && pnpm test
pnpm build     # 确认无类型错误
```

启动前端手点一遍，**控制台不得出现任何 Vue warn**。

- [ ] **Step 6: commit**

```bash
git add -A && git commit -m "feat(web): 应用列表 API 密钥对话框（新建/列表/删除，明文只显一次）"
```

---

### Task 7: 故意搞错 + 文档回写 + 人工验收

- [ ] **Step 1: 故意搞错（证明 §4.1 的坑真被测试守着）**

把 `JwtAuthenticationFilter.shouldNotFilter` 的返回值取反：

```java
return !request.getRequestURI().startsWith("/v1/apps/");   // 故意改错
```

跑 `mvn test -Dtest=ExternalWorkflowControllerTest`。

**必须变红**。若仍然绿 → 测试没真正走过滤器链，测试是假的，必须补到能抓住为止。
确认变红后**改回来**再跑一次确认变绿。

- [ ] **Step 2: 文档回写**

- `api-standards.md` §1：第三族那行补一句「2026-08-13 落地：workflow 触发已实现，对话族待有调用方」
- `data-model.md` §1：表数 19 → 21（`app_api_key` 已在册，补字段说明；补 `app.app_key`、
  `workflow_run.external_id` 两列），§4 不变
- `deployment.md` 第 4 条请求流：从规划描述改为已实现，补 curl 示例
- `deploy/nginx/nginx.conf:64` 的注释「第 4 轮做后端，先把门开好」→ 改成「2026-08-13 已落地」
  （**只改注释，location 块一字不动**——它本来就是对的）
- `code-organization.md`：**不需要改**（依赖白名单没变；app 实现 infra 接口是既有允许方向）

- [ ] **Step 3: 人工验收，逐条写进 `docs/self-check.md`**

照 spec §7.2 的九条走一遍，把真实 curl 命令与真实输出贴进自检手册。
第 4 条（错 token 与错 appKey 的 message 必须**完全一致**）和第 6 条（带 JWT 调对外 API 必须 401）
是本轮最重要的两条，不能省。

同时在自检手册里写下 spec §6.3 的运维提示：**停用某个用户时，记得删掉他名下的 API Key**
——系统当前查不到创建者是否已停用。

- [ ] **Step 4: commit**

```bash
git add -A && git commit -m "docs: 对外 API 入档——三份架构文档回写 + 自检九条与已知限制"
```

---

## 计划外事项（执行者禁做）

- 新增任何错误码（spec 决策 10：全部复用 10xxx 通用段）。
- 改 `WorkflowRunService.run` 的签名或方法体。
- 改 `RunResponse`、`WorkflowController` 或任何站内 workflow 接口。
- 动 `conversation` 模块任何文件，或给 `conversation` 表加 `external_id`
  （机制已定但不在本轮，spec §1）。
- import `com.hify.identity.**` 或给 identity 加 Facade（spec §6.3 留账项）。
- 加 `last_used_at`、key 启停开关、对外运行历史列表、`Idempotency-Key`、
  对外 API 限流（spec §1「本轮不做」全部条目）。
- 用 BCrypt 或 `SecretCipher` 处理 token（spec 决策 3 已论证为什么是 SHA-256）。
- 为了「安全起见」把 401 的 message 按失败原因细分（spec 决策 11：那是枚举探针）。
- 改 V28 之外的任何既有迁移脚本。
- push 到远程（由用户决定）。
