# 监控地基 P0 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 Hify 从"只有日志"变成"有指标、有看板、有告警"。具体交付五件：
① 后端导出 `/actuator/prometheus`；② compose 加 Prometheus / Grafana / node_exporter 三容器
（独立 `monitoring` profile）；③ 一张按本项目实际情况裁剪的看板；④ 四条告警规则；
⑤ nginx 纵深防御 + 文档与自检手册。**零业务代码改动。**

**Architecture:** 应用侧只加一个依赖 + 一段 `management` 配置，指标全部白拿
（HTTP / JVM / GC / HikariCP / logback）。采集侧新开一张 `monitoring` docker 网络，
Prometheus 从这张网抓 `hify-server:8080` 与 `node-exporter:9100`，Grafana 只连 Prometheus——
**监控栈够不到 postgres 与 sandbox**。Grafana 的数据源、看板、告警规则全部走 provisioning 文件入库，
容器重建不丢、可 code review。

**Tech Stack:** Spring Boot 3.5.6 + `micrometer-registry-prometheus`（版本由 Boot 父 pom 管）
+ Prometheus + Grafana + node_exporter（均为官方镜像，pin 到具体 tag）+ JUnit5/MockMvc。

**Spec:** `docs/superpowers/specs/2026-08-12-monitoring-p0-design.md`

## Global Constraints

- **本轮零业务代码改动。** 除 `server/pom.xml`、`application.yml` 和一个**新增测试类**外，
  不碰 `server/src/main/java` 下任何文件。发现自己想改 `ResilienceBundle` / `ResilienceRegistry`
  就停下来——那是 P1（spec §1「本轮不做」），改了就说明范围失守。
- **exposure 里只加 `prometheus,metrics`。** 绝不加 `env` / `configprops` / `heapdump` /
  `threaddump` / `loggers`——前两个泄露配置（含 `.env` 注入的密钥名与部分值），后三个可被用来
  拖内存快照或改运行时日志级别。`/actuator/**` 在 `SecurityConfig.java:49` 是 `permitAll()`，
  **开出去就是无鉴权的**。
- **镜像必须 pin 到具体 tag**，禁止 `:latest`。理由与 `pgvector/pgvector:pg16` 一致：
  单机部署、一人维护，重建镜像时静默升个大版本是最难查的一类故障。
- **新容器一律配 `mem_limit` + `healthcheck` + `logging: *log-rotate` + `restart: unless-stopped`**，
  与既有四容器对齐。三个新容器加起来内存上限不超过 1.5G（宿主机 16G，server 已占 6G、PG 6G）。
- **Grafana 管理员密码走 compose 变量替换 `${GRAFANA_ADMIN_PASSWORD:-admin}`（读根目录 `.env`），
  不要用 `env_file: deploy/.env`。** `deploy/.env` 里有 JWT 密钥与加密主密钥，
  整份注进第三方镜像是没必要的暴露面扩大。这与 `POSTGRES_PASSWORD` 现有的做法一致。
- **看板与告警里凡是"接口延迟"，必须带 spec §4.3 的三端点排除式**，一处都不能漏。
  漏了 P95 就是个 60 秒级的废数——那正是这轮要解决的问题本身。
- 后端 TDD：先写失败测试、**亲眼看红并贴输出**，再实现看绿。
- 跑测试不要 grep `BUILD SUCCESS`（`-q` 会静音），看 `Tests run:` 汇总行与 EXIT 码。
- 每 Task 一次 commit，中文 commit message。**不 push**（由用户决定）。
- 每个 Task 结束给一组自检（命令 + 正确输出 + 红灯信号），Task 5 汇总进 `docs/self-check.md`。

---

### Task 1: 后端导出 Prometheus 指标

**Files:**
- Modify: `server/pom.xml`
- Modify: `server/src/main/resources/application.yml`
- Test: `server/src/test/java/com/hify/infra/actuator/PrometheusEndpointTest.java`（新建）

**Interfaces:** 对外只产生一个 HTTP 端点 `GET /actuator/prometheus`（text/plain 指标）。
后续 Task 3 的 Prometheus scrape 依赖它，Task 4 的看板依赖它导出的指标名。

- [ ] **Step 1: 写失败测试**

新建 `server/src/test/java/com/hify/infra/actuator/PrometheusEndpointTest.java`。

这个测试的价值不在"证明 Micrometer 能工作"（那是框架的事），而在**守住三件容易被后人改坏的事**：
端点没被关掉、百分位配置真的生效、危险端点没被顺手开出去。

```java
package com.hify.infra.actuator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Prometheus 指标端点守卫（2026-08-12 监控地基 P0，spec §8.1）。
 *
 * <p>不是在测 Micrometer 能不能工作——那是框架的事。这里守的是三件会被后人无意改坏的事：
 * <ol>
 *   <li>端点还在（有人收窄 exposure 时立刻红）；</li>
 *   <li>百分位真的配上了（只断言指标名会漏掉「指标在但没有 quantile」这种半生效状态，
 *       表现为看板上 P95 画不出线，却没人知道为什么）；</li>
 *   <li>没把 env/configprops 顺手开出去（{@code /actuator/**} 是 permitAll，开了即无鉴权泄露）。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
class PrometheusEndpointTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("/actuator/prometheus 可达，且含饱和度与错误日志两个核心指标")
    void exposesCoreMetrics() throws Exception {
        String body = scrape();

        // 饱和度——笔记 §10.3 点名「唯一能提前预警的信号」，告警 #4 建在它上面
        assertThat(body).contains("hikaricp_connections_pending");
        // 错误日志直接变指标
        assertThat(body).contains("logback_events_total");
        // JVM 健康
        assertThat(body).contains("jvm_gc_pause_seconds");
        assertThat(body).contains("jvm_memory_used_bytes");
    }

    @Test
    @DisplayName("HTTP 请求指标带 quantile 标签（证明 percentiles 配置生效，而非只有 count/sum）")
    void exposesRequestPercentiles() throws Exception {
        // 先打一个请求，让 http.server.requests 这个 meter 真的产生数据
        mockMvc.perform(get("/actuator/health"));

        String body = scrape();
        assertThat(body).contains("http_server_requests_seconds");
        assertThat(body).contains("quantile=\"0.95\"");
    }

    @Test
    @DisplayName("危险端点没有被顺手开出去")
    void doesNotExposeDangerousEndpoints() throws Exception {
        mockMvc.perform(get("/actuator/env")).andExpect(status().isNotFound());
        mockMvc.perform(get("/actuator/configprops")).andExpect(status().isNotFound());
        mockMvc.perform(get("/actuator/heapdump")).andExpect(status().isNotFound());
    }

    private String scrape() throws Exception {
        MvcResult result = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn();
        return result.getResponse().getContentAsString();
    }
}
```

跑它，**亲眼确认是红的**并把输出贴出来：

```bash
cd server && ./mvnw test -Dtest=PrometheusEndpointTest
```

预期红灯：`/actuator/prometheus` 返回 **404**（依赖与 exposure 都还没配）。
`doesNotExposeDangerousEndpoints` 这一个应该是**绿的**——它现在就该绿，是反向守卫。

> ⚠️ 若 `@SpringBootTest` 起不来（缺 DB 等），先看既有测试怎么处理的，照抄同样的
> 测试切片/配置，**不要**为了让它跑起来去改主配置。

- [ ] **Step 2: 加依赖**

`server/pom.xml`，加在 actuator 依赖（第 71-74 行那块）紧邻位置：

```xml
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Prometheus 指标导出（2026-08-12 监控地基 P0）。版本由 Boot 3.5.6 父 pom 管，不写死。 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-registry-prometheus</artifactId>
        </dependency>
```

- [ ] **Step 3: 改配置**

`server/src/main/resources/application.yml` 的 `management` 段（现第 72-76 行）整体替换为：

```yaml
# Actuator：健康检查 + Prometheus 指标导出（2026-08-12 监控地基 P0）
# ⚠️ /actuator/** 在 SecurityConfig 里是 permitAll——这里开出去的端点都是无鉴权的。
# 因此只开 health/info/prometheus/metrics；env、configprops、heapdump、loggers 一律不开
# （分别会泄露配置与密钥名、拖内存快照、被人改运行时日志级别）。
# 对外可达性：nginx 不代理 /actuator/ 且显式 deny，Prometheus 走容器内网抓取。
management:
  endpoints:
    web:
      exposure:
        include: health,info,prometheus,metrics
  metrics:
    distribution:
      percentiles:
        # 应用侧预计算百分位（spec 决策 7）。单实例部署不需要跨实例聚合，
        # 而跨实例聚合正是 percentiles-histogram 唯一的好处；预计算每个 uri 只多 3 条序列，
        # histogram 是每个 uri 几十条 bucket。
        # ⚠️ 上多副本时必须改成 percentiles-histogram，否则各实例的 P95 无法合并成全局 P95。
        http.server.requests: 0.5, 0.95, 0.99
```

- [ ] **Step 4: 看绿 + 全量回归**

```bash
cd server && ./mvnw test -Dtest=PrometheusEndpointTest
cd server && ./mvnw verify
```

看 `Tests run:` 汇总行与 EXIT 码，**不要 grep BUILD SUCCESS**。
`verify` 必须全绿：新增依赖会进 classpath，ModularityTests / ArchUnit 都要确认没被影响。

- [ ] **Step 5: 手工自检并 commit**

```bash
# 起后端（宿主机形态）后：
curl -s localhost:8080/actuator/prometheus | grep -c .                      # 应是几百上千行
curl -s localhost:8080/actuator/prometheus | grep hikaricp_connections_pending
curl -s localhost:8080/actuator/prometheus | grep 'http_server_requests_seconds{' | head -3
curl -s -o /dev/null -w '%{http_code}\n' localhost:8080/actuator/env         # 应是 404
```

红灯信号：第 2 条无输出 = HikariCP 指标没绑上（检查依赖是否真的进了 classpath）；
第 3 条有行但**没有 `quantile=`** = 百分位配置键写错了（Step 3 的缩进/键名）。

commit：`feat(infra): 导出 Prometheus 指标端点，HTTP 请求带 P50/P95/P99`

---

### Task 2: nginx 纵深防御

**Files:**
- Modify: `deploy/nginx/nginx.conf`

**Interfaces:** 无代码接口。产出一条"`/actuator/` 永不对外"的保证，Task 5 的文档会引用它。

- [ ] **Step 1: 加 deny 块**

`deploy/nginx/nginx.conf` 的 443 server 块内，**加在 `location /api/` 之前**
（nginx 前缀匹配取最长者，位置其实不敏感，但放前面读起来是"先拒后放"）：

```nginx
    # 纵深防御：Actuator 端点永不对外。
    # 注意——这不是在补一个已存在的洞：本文件只代理 /api/ 与 /v1/，/actuator/ 本来就会落到
    # 上面的 try_files 返回 index.html，从外部拿不到指标。这条 deny 防的是**将来**有人把
    # proxy_pass 的范围放宽（比如加一条 location / { proxy_pass ... }）时静默把它带出去。
    # 指标由 Prometheus 走 monitoring 内网直抓 hify-server:8080，不经过 nginx。
    location /actuator/ {
        deny all;
        access_log off;
    }
```

- [ ] **Step 2: 语法校验 + 自检 + commit**

```bash
docker compose --profile app up -d --build nginx
docker compose exec nginx nginx -t                 # 应输出 syntax is ok / test is successful
curl -sk -o /dev/null -w '%{http_code}\n' https://localhost/actuator/health   # 应是 403
curl -sk -o /dev/null -w '%{http_code}\n' https://localhost/api/v1/health     # 应仍是 200
```

红灯信号：第 3 条返回 200 且是健康 JSON = deny 没生效；
**第 4 条挂掉 = deny 块位置写错、误伤了正常 API**（这是加这条规则唯一的真实风险，必须验）。

commit：`chore(deploy): nginx 显式拒绝 /actuator/，纵深防御指标端点`

---

### Task 3: 监控栈编排（三容器 + 网络 + 卷 + Makefile）

**Files:**
- Create: `deploy/prometheus/prometheus.yml`
- Modify: `docker-compose.yml`
- Modify: `deploy/.env.example`
- Modify: `Makefile`

**Interfaces:**
- 产出服务名 `prometheus` / `grafana` / `node-exporter`，Task 4 的 provisioning 依赖
  Grafana 的两个挂载点：`/etc/grafana/provisioning` 与 `/var/lib/grafana/dashboards`。
- 产出 Prometheus job 名 `hify-server` / `node-exporter`，**Task 4 的告警 #1
  （`up{job="hify-server"}`）直接依赖这个 job 名，改名会静默让告警永不触发。**

- [ ] **Step 1: Prometheus scrape 配置**

新建 `deploy/prometheus/prometheus.yml`：

```yaml
# Hify 监控栈 —— Prometheus 抓取配置（2026-08-12 监控地基 P0）
# 设计见 docs/superpowers/specs/2026-08-12-monitoring-p0-design.md
#
# ⚠️ job_name 是契约：告警规则里的 up{job="hify-server"} 直接引它，改名会让「server 不可达」
# 这条告警永远不触发（表达式匹配不到任何序列 = 不产生告警，而不是报错）。

global:
  scrape_interval: 15s
  evaluation_interval: 15s

scrape_configs:
  # 应用指标。只抓容器里的 server（spec 决策 5）：
  # 宿主机开发形态下 server 不在这张网上，此 target 会是 DOWN——那是预期行为，
  # 宿主机形态想看指标直接开 http://localhost:8080/actuator/prometheus 看原始文本。
  - job_name: hify-server
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ['hify-server:8080']

  # 宿主机指标（磁盘/内存/CPU）。磁盘是单机部署最经典的死法，也是本项目唯一
  # 靠容器视角看不见的风险（PG 数据 + 文档 bytea + HNSW 索引 + llm_call_log 只建不删，全在宿主机盘上）。
  - job_name: node-exporter
    static_configs:
      - targets: ['node-exporter:9100']
```

- [ ] **Step 2: compose 加三个服务**

`docker-compose.yml`，在 `nginx` 服务之后、`networks:` 之前插入。
**三个服务都带 `profiles: [monitoring]`。**

```yaml
  # ===== 监控栈（profile: monitoring）=====
  # 起法：docker compose --profile app --profile monitoring up -d
  # 只在全套形态下有意义——Prometheus 抓的是容器里的 hify-server（spec 决策 5）。
  prometheus:
    image: prom/prometheus:v3.5.0
    container_name: hify-prometheus
    profiles: [monitoring]
    command:
      - '--config.file=/etc/prometheus/prometheus.yml'
      - '--storage.tsdb.path=/prometheus'
      # 默认 15d 看不出月度趋势；指标存储与流量无关、体积极小，30d 几乎不占地方
      - '--storage.tsdb.retention.time=30d'
    volumes:
      - ./deploy/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro
      - hify-promdata:/prometheus
    ports:
      # 只绑本机：Prometheus 无鉴权，绝不能对内网/公网开放。远程 VM 上用 SSH 隧道看
      - "127.0.0.1:9090:9090"
    networks: [monitoring]
    restart: unless-stopped
    healthcheck:
      test: ["CMD", "wget", "--spider", "-q", "http://127.0.0.1:9090/-/healthy"]
      interval: 15s
      timeout: 3s
      retries: 5
    mem_limit: 1g
    logging: *log-rotate

  node-exporter:
    image: prom/node-exporter:v1.9.1
    container_name: hify-node-exporter
    profiles: [monitoring]
    command:
      # 容器里看到的根是自己的镜像层，必须指向挂进来的宿主机根，否则磁盘数字是假的
      - '--path.rootfs=/host'
    volumes:
      # rslave：宿主机后续新挂载的分区也能被看见
      - /:/host:ro,rslave
    networks: [monitoring]
    pid: host          # 让进程/负载类指标取自宿主机而非容器命名空间
    restart: unless-stopped
    mem_limit: 128m
    logging: *log-rotate

  grafana:
    image: grafana/grafana:11.6.1
    container_name: hify-grafana
    profiles: [monitoring]
    environment:
      # 密码走 compose 变量替换（根目录 .env），不用 env_file: deploy/.env——
      # 那份里有 JWT 密钥与加密主密钥，整份注进第三方镜像是没必要的暴露面扩大。
      # 与 POSTGRES_PASSWORD 现有做法一致。
      GF_SECURITY_ADMIN_PASSWORD: ${GRAFANA_ADMIN_PASSWORD:-admin}
      GF_USERS_ALLOW_SIGN_UP: "false"
      GF_AUTH_ANONYMOUS_ENABLED: "false"
      TZ: Asia/Shanghai
    volumes:
      - ./deploy/grafana/provisioning:/etc/grafana/provisioning:ro
      - ./deploy/grafana/dashboards:/var/lib/grafana/dashboards:ro
      - hify-grafanadata:/var/lib/grafana
    ports:
      # 同 Prometheus：只绑本机。默认口令是 admin，绝不对外开（spec 决策 11）
      - "127.0.0.1:3000:3000"
    networks: [monitoring]
    depends_on:
      prometheus:
        condition: service_healthy
    restart: unless-stopped
    healthcheck:
      test: ["CMD-SHELL", "wget --spider -q http://127.0.0.1:3000/api/health || exit 1"]
      interval: 15s
      timeout: 3s
      retries: 5
      start_period: 30s
    mem_limit: 512m
    logging: *log-rotate
```

> ⚠️ **healthcheck 里的 `wget` 未必存在**（三个镜像的基础层不同）。起完先 `docker compose ps`
> 看 STATUS；若某个容器卡在 `health: starting` 或 `unhealthy`，先手工验一下：
> `docker compose exec prometheus wget --spider -q http://127.0.0.1:9090/-/healthy && echo OK`。
> 命令不存在就换 `curl`，两个都没有就**删掉那个 healthcheck**（并在 compose 里注释说明原因）——
> 不要为了凑齐 healthcheck 去装工具或换镜像。

- [ ] **Step 3: 网络与卷**

`networks:` 段末尾追加：

```yaml
  # 监控栈专用（2026-08-12）。单独开一张网而不是把 Prometheus 塞进 backend，
  # 是为了让监控栈够不到 postgres 与 sandbox（deployment.md §5 的最小连通性原则）。
  monitoring:
    driver: bridge
```

`volumes:` 段追加：

```yaml
  hify-promdata:
  hify-grafanadata:
```

`hify-server` 服务的 networks 一行**追加** `monitoring`（不动既有三网）：

```yaml
    # monitoring 为 2026-08-12 追加：让 Prometheus 抓得到指标，同时不必把它放进 backend
    networks: [frontend, backend, sandbox-net, monitoring]
```

- [ ] **Step 4: `.env.example` 与 Makefile**

`deploy/.env.example` 末尾追加（**注明它读的是根目录 `.env` 不是本文件**，避免误导）：

```bash
# --- Grafana（监控栈，profile: monitoring）---
# ⚠️ 注意：这一项由 docker compose 的变量替换读取，位置是**仓库根目录的 .env**，不是本文件。
#    （本文件的内容是通过 env_file 注入 hify-server 容器的，Grafana 不用 env_file——
#      避免把 JWT/加密主密钥带进第三方镜像。）
# GRAFANA_ADMIN_PASSWORD=change-me-in-production
```

`Makefile` 加三个目标，并在 `help` 里加三行、在 `.PHONY` 里补上：

```makefile
# 监控栈（spec 2026-08-12）。依赖全套形态：Prometheus 抓的是容器里的 hify-server。
# Grafana http://127.0.0.1:3000（admin / $$GRAFANA_ADMIN_PASSWORD，默认 admin）
# Prometheus http://127.0.0.1:9090 —— 两者都只绑本机，远程机器用 SSH 隧道
mon-up:
	docker compose --profile app --profile monitoring up -d --build

mon-down:
	docker compose --profile monitoring down

mon-ps:
	docker compose --profile app --profile monitoring ps
```

- [ ] **Step 5: 自检 + commit**

```bash
docker compose --profile app --profile monitoring config >/dev/null && echo "compose 语法 OK"
make mon-up
docker compose --profile app --profile monitoring ps        # 七个容器，STATUS 全 healthy/running
curl -s 'http://127.0.0.1:9090/api/v1/targets' | grep -o '"health":"[a-z]*"'   # 应是两个 "up"
# 磁盘数字对不对得上宿主机（这是加 node_exporter 的全部理由，必须验）
df -h /
curl -s 'http://127.0.0.1:9090/api/v1/query?query=node_filesystem_avail_bytes{mountpoint="/host"}'
```

红灯信号：
- targets 里 `hify-server` 是 `down` → 多半是 Step 3 忘了给 hify-server 追加 `monitoring` 网络
  （错误信息里会是 `dial tcp: lookup hify-server`）。
- 最后一条查不到数据或数字与 `df -h /` 差很远 → `--path.rootfs` 或 `/:/host` 挂载没生效，
  **此时磁盘告警是假的**，必须修好再往下走。

commit：`feat(deploy): 监控栈三容器上 compose（Prometheus/Grafana/node_exporter，独立 profile）`

---

### Task 4: Grafana provisioning（数据源 + 看板 + 四条告警）

**Files:**
- Create: `deploy/grafana/provisioning/datasources/prometheus.yml`
- Create: `deploy/grafana/provisioning/dashboards/provider.yml`
- Create: `deploy/grafana/dashboards/hify-overview.json`
- Create: `deploy/grafana/provisioning/alerting/rules.yml`

**Interfaces:** 数据源 `uid: hify-prom` 是**契约**——看板 json 与告警规则都按这个 uid 引用它。
三个文件必须一致，不一致的表现是看板全空白但不报错。

- [ ] **Step 1: 数据源**

`deploy/grafana/provisioning/datasources/prometheus.yml`：

```yaml
# uid 固定为 hify-prom：看板 json 与告警规则都按它引用数据源。
# 三处不一致的表现是「看板全空白但不报任何错」——最难查的一类配置故障。
apiVersion: 1

datasources:
  - name: Prometheus
    type: prometheus
    uid: hify-prom
    access: proxy
    url: http://prometheus:9090
    isDefault: true
    editable: false
```

- [ ] **Step 2: 看板加载器**

`deploy/grafana/provisioning/dashboards/provider.yml`：

```yaml
apiVersion: 1

providers:
  - name: hify
    orgId: 1
    folder: Hify
    type: file
    disableDeletion: false
    # 改 json 后自动重载，不用重启容器
    updateIntervalSeconds: 30
    allowUiUpdates: false
    options:
      path: /var/lib/grafana/dashboards
      foldersFromFilesStructure: false
```

- [ ] **Step 3: 看板 json（9 个 panel）**

`deploy/grafana/dashboards/hify-overview.json`，`uid: hify-overview`、`title: "Hify 总览"`。
**全部 target 的 `datasource` 写 `{"type":"prometheus","uid":"hify-prom"}`。**

各 panel 的标题与 PromQL（这是本 Task 的实质内容，panel 的 gridPos/样式按常规排布即可）：

| # | 标题 | type | PromQL |
|---|---|---|---|
| 1 | 接口延迟 P50/P95/P99（不含长耗时端点） | timeseries | `http_server_requests_seconds{quantile="0.5",uri!~"$LONG"}` / `quantile="0.95"` / `quantile="0.99"`，legend `{{uri}} {{quantile}}`，单位 `s` |
| 2 | 请求速率（按 uri） | timeseries | `sum by (uri) (rate(http_server_requests_seconds_count[5m]))`，单位 `reqps` |
| 3 | 错误率 | timeseries | 5xx：`sum(rate(http_server_requests_seconds_count{status=~"5.."}[5m])) / sum(rate(http_server_requests_seconds_count[5m]))`；4xx 同理，单位 `percentunit` |
| 4 | 长耗时端点耗时（LLM / 工作流） | timeseries | `http_server_requests_seconds{quantile="0.95",uri=~"$LONG"}`，单位 `s` |
| 5 | JVM 堆 | timeseries | `jvm_memory_used_bytes{area="heap"}` by `id`；另加一条 `jvm_memory_used_bytes{id=~".*Old Gen"} / jvm_memory_max_bytes{id=~".*Old Gen"}`，**阈值线 0.8** |
| 6 | GC 暂停 | timeseries | 频率 `rate(jvm_gc_pause_seconds_count[5m])`；平均耗时 `rate(jvm_gc_pause_seconds_sum[5m]) / rate(jvm_gc_pause_seconds_count[5m])` |
| 7 | **HikariCP 连接池** ⭐ | timeseries | `hikaricp_connections_active` / `hikaricp_connections_pending` / `hikaricp_connections_idle` / `rate(hikaricp_connections_timeout_total[5m])`，**pending 阈值线 0** |
| 8 | 错误日志速率 | timeseries | `rate(logback_events_total{level="error"}[5m])` |
| 9 | **宿主机 磁盘 / 内存 / CPU** ⭐ | timeseries | 磁盘 `1 - node_filesystem_avail_bytes{mountpoint="/host",fstype!~"tmpfs\|overlay\|squashfs"} / node_filesystem_size_bytes{mountpoint="/host",fstype!~"tmpfs\|overlay\|squashfs"}`（**阈值线 0.85**）；内存 `1 - node_memory_MemAvailable_bytes / node_memory_MemTotal_bytes`；CPU `1 - avg(rate(node_cpu_seconds_total{mode="idle"}[5m]))`，单位 `percentunit` |

其中 `$LONG` 是**看板级 constant 变量**，值为：

```
/api/v1/conversation/messages.*|/api/v1/workflow/apps/.*/runs
```

> **为什么做成变量而不是在四处硬写**：spec §4.3 的三个端点将来会增（比如新增流式工作流），
> 硬写就必然漏改其中一处，而漏改的表现是 P95 悄悄变成 60 秒级的废数、没有任何报错。
> 变量让"长耗时端点清单"只有一处定义。

Panel 1 和 4 是同一份数据的一分为二——**这就是本轮不用现成看板（4701）的全部理由**
（spec 决策 9）：现成看板只会给你一条混在一起的 P95。

- [ ] **Step 4: 四条告警规则**

`deploy/grafana/provisioning/alerting/rules.yml`，一个 group `hify-p0`，`interval: 1m`，
四条规则按 spec §4.4 的表格。每条规则的 `data` 用一个 `A`（PromQL，`datasourceUid: hify-prom`）
+ 一个 `B`（`__expr__` 的 threshold/reduce），`noDataState: NoData`，`execErrState: Error`，
并在 `annotations.description` 里写清"该做什么"（笔记 §10.6 原则①：告警必须可执行）。

```yaml
# 四条告警（spec §4.4）。少而准 > 多而全——笔记 §10.6 原则③：
# 一天 50 条告警会被全部静音，那时你以为自己有监控，其实没有。
apiVersion: 1

groups:
  - orgId: 1
    name: hify-p0
    folder: Hify
    interval: 1m
    rules:
      # 1. server 不可达。注意口径：这条覆盖的是「抓不到指标」= 进程挂了/没起来/端口不通。
      #    笔记原文还写了「容器重启」——那需要 cAdvisor，本轮没加，别让告警名字承诺它做不到的事。
      - title: hify-server 不可达
        condition: B
        for: 2m
        # expr: up{job="hify-server"} == 0
        ...
      # 2. 5xx 错误率 > 1%。零流量时是 0/0 = NaN 不触发，这是想要的（半夜没人用不该报警）。
      - title: 5xx 错误率超过 1%
        for: 5m
        ...
      # 3. 磁盘 > 85%。单机部署最经典的死法，且是本项目唯一容器视角看不见的风险。
      - title: 宿主机磁盘超过 85%
        for: 10m
        ...
      # 4. 连接池排队。阈值故意是 > 0 而不是某个百分比——pending 从 0 变 1 的那一刻
      #    用户还没感觉，这个提前量正是饱和度指标的全部价值（笔记 §10.3）。
      - title: 数据库连接池出现排队
        for: 5m
        ...
```

> ⚠️ **逃生路（spec §8.3）**：Grafana 告警的 provisioning YAML 结构比较绕
> （`rules[].data[].model` 那一层 + `datasourceUid` 要写对）。若手写两次仍不生效，
> **不要死磕**：在 Grafana UI 里手工建这四条规则 → 用 UI 的 **Export → Provisioning YAML**
> 导出 → 存进本文件。结果同样是入库可 review 的文件，路径不同而已。

- [ ] **Step 5: 自检 + commit**

```bash
make mon-up
sleep 30
# 数据源
curl -s -u admin:${GRAFANA_ADMIN_PASSWORD:-admin} http://127.0.0.1:3000/api/datasources | grep hify-prom
# 看板
curl -s -u admin:${GRAFANA_ADMIN_PASSWORD:-admin} 'http://127.0.0.1:3000/api/search?query=Hify'
# 告警规则数（应是 4）
curl -s -u admin:${GRAFANA_ADMIN_PASSWORD:-admin} http://127.0.0.1:3000/api/v1/provisioning/alert-rules | grep -o '"title"' | wc -l
```

然后**用浏览器打开 `http://127.0.0.1:3000` 逐个 panel 看过**，重点两条：

- panel 1 的 P95 应该是**几十毫秒级**。若是几十秒级 → `$LONG` 排除式没生效，
  **这一轮的核心价值就没了**，必须修。
- panel 9 的磁盘百分比与 `df -h /` 对得上。

commit：`feat(deploy): Grafana 数据源/看板/四条告警走 provisioning 入库`

---

### Task 5: 文档、自检手册与端到端验收

**Files:**
- Modify: `docs/architecture/deployment.md`
- Modify: `docs/self-check.md`
- Modify: `README.md`

- [ ] **Step 1: `deployment.md`**

三处：

1. **§1 组件总览**：容器表加三行（prometheus / grafana / node-exporter，各自职责与资源限制），
   并把"4 个容器"改成"4 个容器 + 3 个可选监控容器（profile `monitoring`）"。
   ASCII 拓扑图按 spec §4.1 更新。
2. **§4 运维矩阵的「监控」行**：现在写的是"一期从简……预留 `/actuator/prometheus`，
   需要看板时加 Prometheus+Grafana 两个容器即可"——**改成已落地的描述**：
   指标导出位置、三容器与 profile、看板 9 个 panel、四条告警与各自口径、
   长耗时端点必须从 P95 排除这条坑，并指回本 spec。
   顺带补一句 P1 留账（七个业务指标 + resilience4j 指标当前不生效）。
3. **§5 网络与安全边界**：三个 network 改成四个，补 `monitoring` 的连通范围
   （**只连 hify-server，够不到 postgres/sandbox**）；补一句 Prometheus/Grafana
   只绑 `127.0.0.1`、`/actuator/` 在 nginx 显式 deny。

- [ ] **Step 2: `docs/self-check.md` 追加「监控地基」一节**

按既有「地基 1：数据库」一节的结构与口吻写，包含 spec §8.2 的 7 项，每项给
**命令 + 正确输出 + 红灯信号**。第 7 项（故意搞错）单独展开写：

```
把 application.yml 的 exposure 里 prometheus 删掉 → 重打包重启 server →
① Prometheus /targets 里 hify-server 变 DOWN（约 15 秒内）
② 两分钟后 Grafana Alerting 里「hify-server 不可达」变 Firing
③ 改回去、重启，两处恢复正常

这一步同时证明了两件事：指标真的来自这个进程（而不是某个残留的缓存/别的进程），
以及告警链路真的会触发。没有这一步，前六项全绿也可能是自欺。
```

> ⚠️ 重启 = **重新打包 + 换进程**，不是 `docker restart` 就完事
> （见 `retrieval-threshold-tuned` 那轮踩过的坑：改了配置但跑的还是旧 jar）。
> 自检文案里要把这句写出来。

- [ ] **Step 3: `README.md`**

"生产形态"小节补：`make mon-up` 起监控栈；Grafana/Prometheus 只绑本机、
远程机器用 `ssh -L 3000:127.0.0.1:3000 -L 9090:127.0.0.1:9090 <host>` 隧道访问；
`GRAFANA_ADMIN_PASSWORD` 放**根目录 `.env`**（不是 `deploy/.env`）；
以及"日常开发形态下 Prometheus 抓不到宿主机 server，是预期行为"这条。

- [ ] **Step 4: 端到端验收（按 self-check 新章节完整跑一遍）**

七项逐条走，**包括第 7 项故意搞错**。把每条的实际输出贴出来给用户。

- [ ] **Step 5: 全量回归 + commit**

```bash
cd server && ./mvnw verify        # 看 Tests run: 与 EXIT 码
```

commit：`docs: 监控地基入档——deployment 运维矩阵销账、self-check 补监控七项`

---

## 完成标准（DoD）

- [ ] `./mvnw verify` 全绿，含新增的 `PrometheusEndpointTest` 三个用例
- [ ] `make mon-up` 起得来，七容器 STATUS 全 healthy/running
- [ ] Prometheus 两个 target 都 UP
- [ ] Grafana 看板 9 个 panel 全部出数，**panel 1 的 P95 是毫秒级**（不是秒级）
- [ ] Grafana Alerting 里 4 条规则、状态 Normal
- [ ] panel 9 的磁盘百分比与宿主机 `df -h /` 对得上
- [ ] `https://localhost/actuator/health` 返回 403，`https://localhost/api/v1/health` 仍 200
- [ ] **故意搞错验证过**：删掉 exposure 里的 prometheus → target DOWN + 告警 Firing → 改回恢复
- [ ] `docs/self-check.md` 有可复跑的监控七项，`deployment.md` 的"监控"行已从"预留"改成已落地
- [ ] 未 push（等用户拍板）
