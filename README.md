# PrismGate — 高性能 AI / LLM API 网关与流量治理平台

**PrismGate** 是一套面向大模型推理场景的轻量级全栈 AI API 网关与可观测治理平台。基于 **Java 21 + Spring Boot 3.5 + Spring WebFlux（Reactor Netty）+ Redis 7 + MySQL 8.4 + Vue 3.5** 构建，聚焦解决大模型接入中的 **高并发 SSE 长连接透传、Token 级精准限流、Pre-TTFT 无感主备切换、精确响应缓存加速、配置零停机热更新与全链路 FinOps 可观测性** 六大工程核心痛点。

---

> **升级前请阅读 [部署、权限、账本迁移与回滚](docs/UPGRADE.md)**。已有数据库需要新增账本表。默认 Compose 仅供本机演示，管理令牌默认是 `local-demo-admin`。租户可在 [用量页](http://127.0.0.1:3000/usage) 使用自己的 API Key 查询余额。生产使用独立的 [Compose 文件](compose.prod.yml)。

## 核心架构拓扑

```mermaid
flowchart LR
    Client["业务应用 / OpenAI SDK / 控制台"] --> Nginx["Nginx 统一入口 (:3000)<br/>SSE proxy_buffering off"]

    subgraph Gateway["PrismGate Backend (WebFlux / Reactor Netty :8080)"]
        direction TB
        subgraph DataPlane["非阻塞数据面 (/v1/**) · Netty EventLoop"]
            Auth["ApiKeyAuthWebFilter<br/>SHA-256 + 配置快照"]
            Guard["GuardrailService<br/>PII 脱敏 & 违禁词拦截"]
            RL["RateLimitService<br/>Redis+Lua RPM/TPM 两阶段预占"]
            Cache["ExactResponseCacheService<br/>temperature<=0.01 精确缓存"]
            Router["ModelRouterService + ChannelCircuitBreaker<br/>PreTtftStreamSplitter 首帧剥离"]
            Tap["SseUsageTap<br/>只读 ByteBuf 旁路采集 Usage/TTFT"]
            Auth --> Guard --> RL --> Cache --> Router --> Tap
        end

        subgraph ControlPlane["控制面 (/api/admin/**) · boundedElastic 隔离"]
            AdminAPI["AdminChannel / AdminApiKey<br/>AdminRoute / AdminObservability"]
            SSEPush["RealtimeMetricsService<br/>60s 内存滑窗 · 每 2s SSE 推送"]
            HotReload["GatewayConfigCacheService<br/>ConfigCacheService (原子快照)"]
            AuditQ["AuditLogAsyncService<br/>ArrayBlockingQueue(10000) + 后台批写"]
        end

        Tap -. "offer() 零阻塞" .-> AuditQ
        Tap -. "纳秒级内存聚合" .-> SSEPush
        Router -. "告警异步入队" .-> AdminAPI
    end

    Nginx -- "/v1/** (SSE 零缓冲)" --> Auth
    Nginx -- "/api/admin/**" --> AdminAPI
    Nginx -- "/api/admin/metrics/stream" --> SSEPush

    RL <--> Redis[("Redis 7 (:6379)<br/>Lua 限流 / 精确缓存 / PubSub")]
    Cache <--> Redis
    HotReload <-->|"prism:config:reload"| Redis

    AdminAPI -- "JdbcClient (boundedElastic)" --> MySQL[("MySQL 8.4 (:13306)<br/>6 张核心治理与审计表")]
    AuditQ -- "batchInsert (100条/1s)" --> MySQL
    HotReload -- "定时/事件重载" --> MySQL

    Router -- "WebClient 连接池 (500)" --> Mock1["mock-llm-primary (:9001)<br/>主上游节点"]
    Router -. "Pre-TTFT 失败无感回退" .-> Mock2["mock-llm-backup (:9002)<br/>备用上游节点"]
```

---

## 核心特性一览

| 模块 | 核心实现（真实代码组件） | 技术亮点 |
| --- | --- | --- |
| **非阻塞 SSE 流式代理** | `OpenAiProxyController`、`ChatProxyService`、`WebClientConfig`、`SseUsageTap` | 基于 `ServerHttpResponse.writeAndFlushWith` 逐片直写与原生背压传播；`SseUsageTap` 只读扫描 `DataBuffer.readableByteBuffers()`，零攒包、零 `ByteBuf` 泄漏 |
| **RPM/TPM 两阶段限流** | `RateLimitService`、`lua/rate_limit_reserve.lua`、`lua/tpm_settle.lua` | 第一阶段 Redis + Lua 原子校验 RPM 滑动窗口（ZSET）与 TPM 令牌桶（HASH）并预扣估算 Token；请求结束/取消/缓存命中后第二阶段原子结算（多退少补），超限返回 HTTP `429` 与 `Retry-After` |
| **Pre-TTFT 熔断与无感回退** | `PreTtftStreamSplitter`、`ChannelCircuitBreaker`、`ModelRouterService` | 首帧剥离器仅向上游 `request(1)`，首字到达前遇到建连失败、`429/5xx` 或超过 `ttft_timeout_ms` 立即无感切换备用渠道；30s 滑动窗口三态熔断器（`CLOSED`/`OPEN`/`HALF_OPEN`）自动探测自愈并异步落库告警 |
| **低随机性精确响应缓存** | `ExactResponseCacheService` | 路由 `cache_ttl_sec > 0` 且 `temperature <= 0.01` 时对规范化请求做 SHA-256 哈希存入 Redis（`prism:cache:resp:*`），命中直接返回非流式 JSON 或原生 SSE 回放，全额退还预占 TPM |
| **配置热更新** | ConfigCacheService、GatewayConfigCacheService | 变更由 Redis Pub/Sub 通知，各实例在读事务中加载完整配置并原子替换快照。 |
| **租户配额** | UsageLedger | 账本在上游请求前预占月度预算和并发，结束时记录实际或估算用量。 |
| **线程隔离与异步审计** | `SchedulerConfig`、`AuditLogAsyncService`、`AlertEventAsyncService` | 所有 `JdbcClient` 读写强制调度至 `Schedulers.boundedElastic()` 并内置 `assertOffNonBlockingThread` 运行时守卫；审计日志走 `ArrayBlockingQueue(10000)` + 守护线程 `prismgate-audit-flusher` 按 `100条/1000ms` 批量落库，队满安全丢弃保护主链路 |
| **安全合规护栏** | `GuardrailService` | 请求前置检测手机号/邮箱等 PII 自动掩码脱敏（`X-Prism-PII-Redacted: true`）与违禁词拦截落库 `GUARDRAIL_BLOCK` 告警 |
| **Vue 3.5 全栈观测控制台** | `prism-gate-frontend`（Vue 3.5 + Pinia + Element Plus + ECharts 5） | 覆盖实时观测大盘（每 2s SSE 推流双折线图）、渠道池探活与熔断重置、API Key 颁发与预算监控、主备路由拓扑、Trace 瀑布耗时拆解与在线流式调试台（含一键故障注入演练） |

---

## 30 秒 Docker Compose 一键启动

### 1. 环境准备
- Docker Engine 24+ 与 Docker Compose v2+
- 可选：复制 `.env.example` 为 `.env` 自定义端口与密码（默认无需修改即可直接运行）

### 2. 一键构建并拉起 6 容器全栈环境
```bash
docker compose up -d --build
```

等待约 30 秒后执行 `docker compose ps`，确认全部 6 个容器处于 `healthy` 状态：
- `prism-gate-mysql`（MySQL 8.4，端口 `13306`，自动执行 [deploy/mysql/init.sql](./deploy/mysql/init.sql) 建表与写入演示数据）
- `prism-gate-redis`（Redis 7，端口 `6379`）
- `prism-gate-mock-llm-primary`（主模拟上游，端口 `9001`，默认 TTFT `30ms`）
- `prism-gate-mock-llm-backup`（备模拟上游，端口 `9002`，默认 TTFT `50ms`）
- `prism-gate-backend`（PrismGate 网关服务，端口 `8080`，JVM `-Xms256m -Xmx512m`）
- `prism-gate-frontend`（Vue 3.5 + Nginx 统一入口，宿主机端口 `3000`）

### 3. 访问地址与内置演示凭证

| 入口 | 地址 | 说明 |
| --- | --- | --- |
| **前端控制台 & 统一代理入口** | http://localhost:3000 | Vue 3.5 管理台 + Nginx 零缓冲反向代理 `/v1/**` 与 `/api/**` |
| **后端直连地址** | http://localhost:8080 | OpenAI 数据面 `/v1/**`、控制面 `/api/admin/**`、健康检查 `/actuator/health` |
| **Prometheus 指标端点** | http://localhost:8080/actuator/prometheus | 暴露连接池、审计队列、熔断跃迁、TTFT、限流等 Micrometer 指标 |

预置测试 API Key（数据库仅持久化 SHA-256 哈希，定义于 [deploy/mysql/init.sql](./deploy/mysql/init.sql)）：

| 租户编码 | 明文 API Key | 默认限流与预算配额 | 典型用途 |
| --- | --- | --- | --- |
| `demo-tenant` | `pg-sk-demo-0001` | 120 RPM / 200,000 TPM / \$100 | 常规功能体验、在线流式调试台 |
| `vip-tenant` | `pg-sk-vip-0002` | 60,000 RPM / 50,000,000 TPM / \$2,000 | k6 高并发性能压测 |
| `std-tenant` | `sk-prism-demo-std-002` | 5 RPM / 5,000 TPM / \$50 | 429 限流准确度与 `Retry-After` 验证 |

### 4. 快速命令行体验
```bash
# 1. 体验经由 Nginx (:3000) 的非阻塞 SSE 流式代理
curl -N http://localhost:3000/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer pg-sk-demo-0001" \
  -d '{"model":"gpt-4o-mini","stream":true,"temperature":0,"messages":[{"role":"user","content":"介绍 PrismGate 网关特性"}]}'

# 2. 订阅每 2 秒推送的实时监控 SSE 流
curl -N -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" http://localhost:3000/api/admin/metrics/stream
```

---

## 旧版本性能基准测试汇总

> 下列数据仅供历史对照。旧脚本将 TTFB 标为 TTFT。升级后需重新测量，参见 [验证说明](docs/UPGRADE.md)。

以下数据 100% 来源于本地 6 容器全栈环境的真实 `k6 v0.55.0` 压测记录，完整测试脚本、命令与原始输出见 [loadtest/results.md](./loadtest/results.md)。

- **实测环境**：Intel Core i7-13650HX (14C/20T) / Windows 11 / Docker Desktop (20 vCPU, 7.57 GiB RAM) / 后端 JVM `-Xms256m -Xmx512m`
- **压测链路**：`k6` → `http://localhost:3000` (Nginx) → `prism-gate-backend:8080` → `mock-llm-primary:9001` / `mock-llm-backup:9002`

| 基准场景（脚本） | 并发与负载配置 | 实测核心指标 | 关键结论 |
| --- | --- | --- | --- |
| **高并发 SSE 吞吐与延迟**<br/>`01-sse-concurrency.js` | `20 → 50 → 100` VU 梯度并发持续 65s（`stream=true`） | 总请求 **12,574**，成功率 **100.00%**，平均 QPS **193.45 req/s**（100 VU 峰值 >350 req/s）；网关端到端 TTFT `P50=33.42ms / P95=35.29ms / P99=39.86ms`（对比直连上游基线 `P50=32.76ms / P95=34.28ms / P99=34.99ms`） | 网关 + Nginx 零缓冲代理引入的附加 TTFT 延迟仅 **`P50 +0.66 ms / P95 +1.01 ms / P99 +4.87 ms`** |
| **Pre-TTFT 自动回退与自愈**<br/>`02-pre-ttft-failover.js` | 10 VU × 65s；15s 注入主节点 ~60% 混合故障（503 + 超时），40s 恢复 | 总请求 **1,557**，客户端成功率 **100.00%**；自动回退至备节点 **694 次**；故障后 **2,534 ms** 进入 `OPEN`，恢复后 **9,587 ms** 自动经由 `HALF_OPEN` 回归 `CLOSED`，恢复期主节点重新接管 **433 次** | 上游大面积故障时客户端零感知，完整验证 `CLOSED → OPEN → HALF_OPEN → CLOSED` 闭环自愈 |
| **精确缓存加速与限流准确度**<br/>`03-ratelimit-and-cache.js` | 15 VU × 12s（`temperature=0`）+ 5 VU 对 `5 RPM` 低配额 Key 发 25 请求 | Cache MISS `395.50 req/s` (`P50=37.16ms / P99=45.00ms`) vs Cache HIT **`1,543.92 req/s`** (`P50=7.88ms / P99=24.58ms`)；25 次低配额并发精确放行 **5 次 (200)**、拦截 **20 次 (429)** | 缓存命中带来 **QPS 提升 3.90x**、**P50 降 78.80%**、**P99 降 45.37%**；限流零穿透且 **100%** 返回合法 `Retry-After` |
| **全链路异步落库与资源水位** | 累计承压 **49,927** 次请求后观测 | `auditEnqueuedTotal=49,927`、`auditFlushedTotal=49,927`、**`auditDroppedTotal=0`**；Caffeine 命中率 **100%**；后端内存 **524.4 MiB**、Nginx **27.01 MiB**、Redis **18.76 MiB** | 异步批量审计零丢弃无积压，长连接高并发下内存水位平稳无泄漏 |

一键复现基准测试：
```bash
./loadtest/run_benchmarks.sh
```

---

## 项目目录结构

```text
PrismGate/
├── docker-compose.yml              # 6 容器全栈一键编排（MySQL / Redis / 双 Mock / 后端 / 前端）
├── .env.example                    # 环境变量配置示例
├── deploy/mysql/
│   ├── init.sql                    # 6 张核心表 Schema 与初始化演示数据（含 UTF-8 声明）
│   ├── migrate_stage2.sql          # 阶段 1 -> 2 幂等增量迁移脚本
│   └── migrate_stage3.sql          # 阶段 2 -> 3 幂等增量迁移脚本
├── prism-gate-backend/             # 核心网关后端（Java 21 + Spring Boot 3.5 WebFlux + JdbcClient）
│   ├── Dockerfile                  # 多阶段生产级构建文件
│   └── src/main/
│       ├── java/com/prismgate/gateway/
│       │   ├── config/             # GatewayProperties, WebClientConfig, CacheConfig, SchedulerConfig, CorsConfig
│       │   ├── dataplane/          # OpenAiProxyController, ChatProxyService, PreTtftStreamSplitter, ApiKeyAuthWebFilter
│       │   ├── controlplane/       # AdminChannelController, AdminApiKeyController, AdminRouteController, AdminObservabilityController
│       │   ├── service/            # RateLimitService, ChannelCircuitBreaker, ExactResponseCacheService, AuditLogAsyncService, RealtimeMetricsService...
│       │   └── repository/         # 6 个 JdbcClient 仓储（均内置 EventLoop 隔离守卫）
│       └── resources/lua/          # rate_limit_reserve.lua, tpm_settle.lua
├── prism-gate-mock-llm/            # 独立 OpenAI 兼容模拟上游服务（支持动态故障与延迟注入）
├── prism-gate-frontend/            # Vue 3.5 + Vite + Element Plus + ECharts 5 观测与治理控制台
│   ├── Dockerfile                  # Node 22 构建 + Nginx 1.27 静态托管与反向代理
│   └── nginx.conf                  # 针对 SSE 显式关闭 proxy_buffering 的生产配置
├── loadtest/                       # k6 性能基准测试套件与真实测试报告
│   ├── 01-sse-concurrency.js
│   ├── 02-pre-ttft-failover.js
│   ├── 03-ratelimit-and-cache.js
│   ├── run_benchmarks.sh
│   └── results.md
└── docs/                           # 工程调优复盘文档
    └── TROUBLESHOOTING_CASES.md    # 性能与稳定性调优复盘案例集
```

---

## 延伸技术文档

- [性能基准测试完整报告（loadtest/results.md）](./loadtest/results.md)
- [性能与稳定性调优复盘案例（docs/TROUBLESHOOTING_CASES.md）](./docs/TROUBLESHOOTING_CASES.md)
