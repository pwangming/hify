# 监控地基 P0（指标导出 + Prometheus/Grafana + 四条告警）设计

> 2026-08-12 · 状态：已拍板，待实现
> 起点 commit：`8392e41`
> 上游依据：`docs/monolith-engineering-notes.md` 第 10、11 章（同日写的答疑笔记，非规范）

## 1. 背景与本轮目标

笔记第 11 章盘完了现状：**健康检查、日志（traceId）、业务观测（`llm_call_log` + 用量看板）
都在，但指标、告警、磁盘监控三项完全空白**。空白的后果不是"少了几张图"，而是笔记 §10.1
那个场景无解——用户说"今天有点卡"，`grep ERROR` 什么都没有，因为**"慢"不是一个事件、是一个分布，
它不在任何一行日志里**。

`deployment.md` §4 的运维矩阵里其实早写了这句：

> 监控 | 一期从简：Actuator + healthcheck + 日志。**预留 `/actuator/prometheus`**，
> 需要看板时加 Prometheus+Grafana 两个容器即可

**本轮就是把这句话兑现**，并且只兑现到 P0。

### 本轮做（P0）

零业务代码改动，只动依赖、配置与编排：

1. 后端导出 Prometheus 指标（`/actuator/prometheus`）
2. compose 加三个监控容器（Prometheus / Grafana / node_exporter），独立 profile
3. 一张自写的精简看板（provisioning 挂载，不靠手工点）
4. 四条告警规则（provisioning 入库，可 review）
5. nginx 纵深防御 + 文档与自检手册更新

### 本轮不做（留 P1 及以后）

| 不做 | 去处 |
|---|---|
| 七个业务指标埋点（LLM Timer / 首 token / 429 / bulkhead Gauge / 文档积压 / running 工作流 / 配额拒绝） | P1，笔记 §11.4 |
| resilience4j 指标"有依赖但不生效"的修法 b | P1（属业务代码改动，且要动 provider 模块） |
| ELK/Loki、Jaeger/Zipkin、PagerDuty、cAdvisor 容器指标 | 笔记 §11.7 明确不做 |
| `llm_call_log` 分区保留期清理 | 笔记 §11.5：先有磁盘告警，等真接近了再决定加盘还是加清理 |

**为什么把 P1 切掉**（用户 2026-08-12 拍板）：P0 装完先跑一周攒出**基线数据**，
再定 P1 那些指标的告警阈值才有依据。现在定阈值只能拍脑袋——而笔记 §10.6 原则③
说得很清楚，**拍脑袋的阈值最终会演变成告警疲劳，比没有告警更危险**。

## 2. 现状核查（2026-08-12 逐项读过代码/配置）

笔记 §11.1 的盘点之外，写 spec 时又核实到四条，都影响方案：

| # | 核查项 | 结论 | 对方案的影响 |
|---|---|---|---|
| 1 | `server/pom.xml` | `spring-boot-starter-actuator` 已在，**无 `micrometer-registry-prometheus`** | 只需加一个依赖，版本由 Boot 3.5.6 父 pom 管，不写 `<version>` |
| 2 | `application.yml:72-76` | `management.endpoints.web.exposure.include: health,info` | 追加 `prometheus`，**不追加 `env`/`configprops`/`heapdump`** |
| 3 | `SecurityConfig.java:49` | `/actuator/**` 是 `permitAll()` | Prometheus 抓取**不需要**改 Security；但也意味着端点在 8080 上无鉴权，见决策 6 |
| 4 | `deploy/nginx/nginx.conf` | 只代理 `/api/` 与 `/v1/`，`/actuator/` 落到 `location /` 的 `try_files` → 回 index.html | **`/actuator/` 当前根本不对外可达**，笔记里那条 `deny all` 是纵深防御而非补洞 |

第 4 条值得强调：不是"现在有洞、赶紧堵上"，而是"现在没洞、加把锁防将来有人把 `proxy_pass`
范围放宽"。**如实记下来，免得日后误以为修过一个安全漏洞。**

## 3. 决策记录

| # | 决策点 | 结论 | 理由 |
|---|---|---|---|
| 1 | 本轮范围 | **只做 P0** | 见 §1；用户 2026-08-12 拍板 |
| 2 | 告警引擎 | **Grafana 内置告警**，不加 Alertmanager | 一人维护的内部系统，少一个组件就是少一份运维负担；四条规则的规模用不上 Alertmanager 的去重/静默/路由。规则仍走 provisioning 文件入库，保住"可 review"这个 Alertmanager 的主要优势。用户拍板 |
| 3 | 磁盘监控手段 | **node_exporter** | 笔记 §11.5 的风险（PG 数据 + 文档 bytea + HNSW 索引 + `llm_call_log` 只建不删）全在**宿主机那块盘**上。cAdvisor 只给容器视角，看不见整块盘剩多少——恰好漏掉要防的那件事。用户拍板 |
| 4 | 监控栈启停形态 | **独立 compose profile `monitoring`** | 日常开发 `docker compose up -d` 只起 postgres+sandbox，不该被监控栈拖累；生产用 `--profile app --profile monitoring`。与既有 `app` profile 的设计一脉相承 |
| 5 | Prometheus 抓谁 | **只抓容器里的 `hify-server:8080`**，不兼容宿主机开发形态 | 若同时配 `host.docker.internal:8080`，两个 target 里永远有一个是 down，Prometheus 首页长期红着——噪音会训练人无视告警状态。宿主机开发形态想看指标，直接开 `http://localhost:8080/actuator/prometheus` 看原始文本即可，不需要 Prometheus |
| 6 | 端点怎么防护 | **nginx `deny all` 纵深防御**；**不**分离 management 端口 | 分离端口（`management.server.port`）确实更彻底，但要改动已验证过的 healthcheck 链路（含 `start_period: 60s` 的 Flyway 宽限期），而它防的是一个**当前不存在**的攻击面（核查 4）。P0 追求零风险，记入延后项 §7 |
| 7 | 百分位怎么算 | **`percentiles`（应用侧预计算）**，不用 `percentiles-histogram` | 单实例部署**不需要跨实例聚合**，而这正是 histogram 唯一的好处。代价差很大：预计算每个 uri 只多 3 条序列，histogram 是每个 uri 几十条 bucket。**多实例时必须换成 histogram**，已写进配置注释 |
| 8 | 要不要配 `application` 公共标签 | **不配** | 单实例下 Prometheus 侧的 `job`/`instance` 标签已经够用；且 Boot 3 里 `management.metrics.tags` 与 `management.observations.key-values` 两个键的适用范围有歧义，配了还得实测验证。省掉一处不确定性 |
| 9 | 看板用现成的还是自写 | **自写一张精简看板**（约 9 个 panel），provisioning 挂载 | 决定性理由：现成看板（如 grafana.com 的 4701 "JVM Micrometer"）**不会帮你把 SSE 端点从 P95 里摘出去**——而这是本项目 P95 有没有意义的前提（§4.3）。附带好处：看板 json 入库、容器重建不丢、体积小。想要详尽 JVM 图谱，运行时手工导入 4701 即可，二者不冲突 |
| 10 | 告警通知渠道 | 规则 provisioning 入库；**钉钉/企业微信 webhook 在 Grafana UI 手工配一次**并写进 runbook | webhook URL 是密钥性质的东西，为它做 provisioning 要牵出 `.env` 变量 + 模板，收益不抵复杂度。且用户当前未必有机器人 URL——**不让它阻塞本轮验收**：没配通知时告警规则照样在 Grafana UI 里变 Firing，可验证 |
| 11 | Grafana 怎么访问 | **只绑 `127.0.0.1:3000`**，不经 nginx 暴露 | Grafana 默认 admin/admin；经 nginx 暴露就得先解决认证加固。远程 VM 上用 SSH 隧道访问是一人维护场景的标准做法 |
| 11b | Grafana 管理员密码从哪来 | compose 变量替换 `${GRAFANA_ADMIN_PASSWORD:-admin}`（读**根目录 `.env`**），**不用 `env_file: deploy/.env`** | `deploy/.env` 里有 JWT 密钥与加密主密钥，整份注进第三方镜像是没必要的暴露面扩大。走变量替换与 `POSTGRES_PASSWORD` 现有做法一致，仍满足 CLAUDE.md「密码不写 yml 明文」 |
| 12 | 监控栈的网络位置 | **新增 `monitoring` network**；prometheus/grafana/node_exporter 挂它，`hify-server` **追加**挂它 | 若把 prometheus 塞进 `backend`，它就同时能连 postgres。新开一张网后，监控栈完全够不到 postgres 与 sandbox，符合 `deployment.md` §5 的最小连通性风格。代价：hify-server 从三网变四网（纯追加，不动既有三网） |
| 13 | 数据保留期 | Prometheus `--storage.tsdb.retention.time=30d` | 默认 15d 看不出月度趋势；指标存储与流量无关、体积极小（笔记 §10.2），30d 几乎不占地方 |

## 4. 目标形态

### 4.1 容器拓扑

```
                          团队用户 / 第三方系统
                                │ HTTPS :443
                         ┌──────▼──────┐
                         │    nginx    │  /actuator/ → deny all（纵深防御）
                         └──────┬──────┘
                     frontend   │
                         ┌──────▼──────────┐
        ┌────────────────│   hify-server   │────────────────┐
        │ sandbox-net     └──┬───────────┬──┘ backend       │ monitoring ← 本轮新增
   ┌────▼────┐               │      ┌────▼─────┐            │
   │ sandbox │               │      │ postgres │      ┌─────▼──────┐   scrape
   └─────────┘               │      └──────────┘      │ prometheus │──────┐
                             │                        └─────┬──────┘      │
                     （出网：LLM 供应商）                     │        ┌────▼──────────┐
                                                    ┌───────▼──────┐ │ node_exporter │
                                              127.0.0.1:3000       │ └───────────────┘
                                                    │   grafana    │   （宿主机磁盘/CPU/内存）
                                                    └──────────────┘
```

7 个容器，但**分两个 profile**：

| profile | 容器 | 何时用 |
|---|---|---|
| （无） | postgres, sandbox | 日常开发：`docker compose up -d`，server/前端跑宿主机 |
| `app` | + nginx, hify-server | 全套形态：`docker compose --profile app up -d` |
| `monitoring` | + prometheus, grafana, node_exporter | 生产 / 验收：`docker compose --profile app --profile monitoring up -d` |

**监控栈依赖全套形态**（决策 5）：单开 `--profile monitoring` 会起来，但抓不到
`hify-server:8080`，Prometheus 上是一个 down 的 target。这是预期行为，写进 README。

### 4.2 P0 白拿的指标（零业务代码）

| 指标 | 覆盖 |
|---|---|
| `http_server_requests_seconds{uri,status,method}`（含 `quantile="0.95"` 等） | **延迟 + 流量 + 错误**三个黄金信号 |
| `jvm_memory_used_bytes{area="heap",id="G1 Old Gen"}` | 老年代趋势（`scaling-path` 阶段 1 触发条件之一） |
| `jvm_gc_pause_seconds` | Full GC 频率与耗时——"不报错但用户觉得卡"的头号元凶 |
| `hikaricp_connections_pending` ⭐ / `_active` / `_timeout_total` | **饱和度**，唯一能提前预警的信号 |
| `jvm_threads_live_threads` | 线程泄漏 / pinning 迹象 |
| `logback_events_total{level="error"}` | 错误日志直接变成可告警的指标 |
| `node_filesystem_avail_bytes` / `node_memory_*` / `node_cpu_seconds_total` | 宿主机磁盘 ⭐ / 内存 / CPU |
| `up{job="hify-server"}` | 进程活着没（告警 #1 的实现，见 §4.4） |

### 4.3 ⚠️ 长耗时端点必须从 P95 里摘出去

本项目有**三个**端点的正常耗时就是 10~120 秒，混进整体 P95 会让这个数字彻底失去意义：

| uri 模板 | 为什么慢 |
|---|---|
| `/api/v1/conversation/messages` | 同步 LLM 调用 |
| `/api/v1/conversation/messages/stream` | SSE 流式，连接开到流结束 |
| `/api/v1/workflow/apps/{appId}/runs` | 工作流同步跑在请求线程 |

看板与告警里的"接口延迟"一律用这个排除式：

```promql
uri!~"/api/v1/conversation/messages.*|/api/v1/workflow/apps/.*/runs"
```

笔记 §11.3 只点了 SSE 一个；核查代码后发现同步聊天与工作流运行同样长耗时，**本 spec 扩到三个**。
这三条链路自身的延迟由 P1 的 `hify.llm.call` / `hify.llm.first_token` 专门度量。

### 4.4 告警清单（四条，最小集）

| # | 名称 | 表达式（PromQL） | for | 严重度 |
|---|---|---|---|---|
| 1 | server 不可达 | `up{job="hify-server"} == 0` | 2m | 立即 |
| 2 | 5xx 错误率过高 | `sum(rate(http_server_requests_seconds_count{status=~"5.."}[5m])) / sum(rate(http_server_requests_seconds_count[5m])) > 0.01` | 5m | 立即 |
| 3 | 磁盘将满 | `1 - node_filesystem_avail_bytes{mountpoint="/host"} / node_filesystem_size_bytes{mountpoint="/host"} > 0.85` | 10m | 工作时间 |
| 4 | 连接池排队 | `hikaricp_connections_pending{pool="hify-pool"} > 0` | 5m | 工作时间 |

三点说明：

- **#1 覆盖的是"抓不到指标"**，等价于"进程挂了/没起来/端口不通"。笔记原文写的是
  "健康检查失败 / **容器重启**"——**容器重启次数覆盖不到**，那需要 cAdvisor（决策 3 已排除）。
  如实缩小口径，别让告警名字承诺它做不到的事。
- **#2 零流量时是 `0/0 = NaN`**，Grafana 不会触发——这是想要的行为（半夜没人用不该报警）。
- **#4 就是笔记 §10.3 说的"唯一能提前预警的信号"**：pending 从 0 变 1 的时候用户还没感觉，
  这半小时就是它给的提前量。阈值故意定在 `> 0` 而不是某个百分比。

第 5 条候选（非 SSE 接口 P95 > 500ms）**本轮不加**：没有基线数据，阈值只能靠猜。
跑一周之后再定，届时 `scaling-path.md` 阶段 1 那个触发条件也就有尺子量了。

## 5. 文件清单

新建：

| 文件 | 内容 |
|---|---|
| `deploy/prometheus/prometheus.yml` | scrape 配置（两个 job：hify-server、node-exporter） |
| `deploy/grafana/provisioning/datasources/prometheus.yml` | 数据源（uid 固定为 `hify-prom`，看板与告警都引它） |
| `deploy/grafana/provisioning/dashboards/provider.yml` | 看板加载器，指向 `/var/lib/grafana/dashboards` |
| `deploy/grafana/dashboards/hify-overview.json` | 自写看板（§6.2 的 9 个 panel） |
| `deploy/grafana/provisioning/alerting/rules.yml` | 四条告警规则 |
| `server/src/test/java/com/hify/infra/actuator/PrometheusEndpointTest.java` | 守卫测试：端点可达且含关键指标 |

修改：

| 文件 | 改什么 |
|---|---|
| `server/pom.xml` | 加 `micrometer-registry-prometheus`（无 version） |
| `server/src/main/resources/application.yml` | `management` 段：暴露 `prometheus`、配 `percentiles` |
| `deploy/nginx/nginx.conf` | 加 `location /actuator/ { deny all; }` |
| `docker-compose.yml` | 3 个新服务 + `monitoring` 网络 + 2 个卷 + hify-server 追加网络 |
| `deploy/.env.example` | `GF_SECURITY_ADMIN_PASSWORD` |
| `Makefile` | `mon-up` / `mon-down` / `mon-ps` 三个目标 + help |
| `docs/architecture/deployment.md` | §1 组件总览、§4 运维矩阵"监控"行、§5 网络边界 |
| `docs/self-check.md` | 追加「监控地基」一节 |
| `README.md` | 全套形态小节补监控栈启动方式与 SSH 隧道说明 |

## 6. 契约与关键细节

### 6.1 后端配置

```yaml
management:
  endpoints:
    web:
      exposure:
        # 只加 prometheus/metrics；env/configprops/heapdump 会泄露配置与内存快照，绝不开
        include: health,info,prometheus,metrics
  metrics:
    distribution:
      percentiles:
        # 应用侧预计算百分位（spec 决策 7）。单实例不需要跨实例聚合，
        # 序列数比 percentiles-histogram 少一个量级。
        # ⚠️ 将来上多副本时必须改成 percentiles-histogram，否则各实例的 P95 无法合并。
        http.server.requests: 0.5, 0.95, 0.99
```

### 6.2 看板 panel 清单

| # | 标题 | 关键点 |
|---|---|---|
| 1 | 非长耗时接口 P50/P95/P99 | 带 §4.3 的排除式 |
| 2 | 请求速率（按 uri） | 知道正常水位，异常才有参照 |
| 3 | 错误率（5xx / 4xx） | 按 uri 分组 |
| 4 | 长耗时端点耗时（单列） | 三个 LLM/工作流端点，与 panel 1 分开看 |
| 5 | JVM 堆（含 G1 Old Gen 单独一条线） | 阈值线画在 80% |
| 6 | GC 暂停 | 频率 + 单次耗时 |
| 7 | **HikariCP active / pending / timeout** ⭐ | pending 阈值线画在 0 |
| 8 | 错误日志速率 | `logback_events_total{level="error"}` |
| 9 | **宿主机磁盘 / 内存 / CPU** ⭐ | 磁盘阈值线画在 85% |

### 6.3 node_exporter 挂载

```yaml
volumes:
  - /:/host:ro,rslave
command:
  - '--path.rootfs=/host'
```

`mountpoint="/host"` 就是宿主机根分区，告警 #3 的筛选依据。
（WSL2 下同样成立，本地验收可直接用。）

## 7. 延后项（记账，别忘）

| # | 事项 | 触发条件 |
|---|---|---|
| 1 | P1 七个业务指标 + resilience4j 修法 b | P0 跑满一周、有基线数据后 |
| 2 | 第 5 条告警：非 SSE 接口 P95 > 500ms | 同上，阈值由基线定 |
| 3 | 分离 `management.server.port`（决策 6） | 哪天 nginx 需要代理 `/actuator/`，或要把 Grafana 经 nginx 暴露时 |
| 4 | Grafana 经 nginx 暴露 + 认证加固 | 需要多人看板时；届时先改默认密码 |
| 5 | cAdvisor（容器重启次数、单容器资源） | 出现"某个容器反复重启"这类问题时 |
| 6 | `llm_call_log` 分区保留期清理 | 磁盘告警 #3 真的响了 |
| 7 | 钉钉/企业微信 webhook contact point | 用户拿到机器人 URL 后，按 runbook 在 UI 配 |

## 8. 测试与验收计划

**这一轮零业务代码**，所以测试只有一个后端守卫测试 + 一套人工验收。

### 8.1 自动化测试

`PrometheusEndpointTest`（`@SpringBootTest` + MockMvc）：

- `/actuator/prometheus` 返回 200
- 响应体含 `hikaricp_connections_pending`（饱和度核心指标，笔记点名）
- 响应体含 `http_server_requests_seconds` 且带 `quantile=` 标签（**验证决策 7 真的生效**，
  只断言指标名会漏掉"百分位没配上"这种半生效状态）
- 响应体含 `logback_events_total`
- 响应体**不含** `system.properties` / 环境变量（反向验证：没把 `env` 端点顺手开出去）

TDD：先写、**亲眼看红**（现在端点 404），再加依赖与配置看绿。

### 8.2 人工验收（写进 `docs/self-check.md`）

| # | 验收项 | 正确输出 | 红灯 |
|---|---|---|---|
| 1 | 端点导出 | `curl -s localhost:8080/actuator/prometheus \| grep hikaricp_connections_pending` 有值 | 404 = 依赖或 exposure 没配上 |
| 2 | Prometheus target | `http://127.0.0.1:9090/targets` 两个 job 全 UP | server down = 网络没通（决策 12） |
| 3 | Grafana 看板 | 9 个 panel 全部出数，非长耗时 P95 是个**几十毫秒级**的数 | P95 是几十秒 = §4.3 排除式没生效 |
| 4 | 告警规则 | Grafana → Alerting → 4 条规则，状态 Normal | 规则数不对 = provisioning 格式错，见 §8.3 |
| 5 | **磁盘指标** | panel 9 的磁盘用量与宿主机 `df -h /` 对得上 | 对不上 = `--path.rootfs` 或挂载错 |
| 6 | nginx 拦截 | `curl -k https://localhost/actuator/health` 不返回健康 JSON | 返回 JSON = deny 规则位置不对 |
| 7 | **故意搞错（反向验证）** | 把 `application.yml` 的 `prometheus` 从 exposure 里删掉重启 → Prometheus target 变 DOWN、告警 #1 在 2 分钟后 Firing | target 仍 UP = 抓的不是这个进程，整套监控是假的 |

第 7 条是这轮最重要的验收：**它同时证明了"指标真的来自这个进程"和"告警链路真的会触发"**。
没有这一步，前六条全绿也可能是自欺。

### 8.3 已知风险与逃生路

**Grafana 告警规则的 provisioning YAML 格式比较绕**（`groups[].rules[].data[].model` 那一层，
且要写对 `datasourceUid`）。若手写反复不生效，走这条逃生路：在 Grafana UI 里手工建规则 →
用 UI 的 **Export → Provisioning YAML** 导出 → 存进 `deploy/grafana/provisioning/alerting/rules.yml`。
结果一样是入库可 review 的文件，别在格式上死磕。
