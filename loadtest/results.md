> 历史版本基准，未在整改后复测。旧版 k6 waiting 只测量首字节，不能作为有效内容 TTFT 或网关净开销。

# PrismGate 全栈容器化性能基准测试报告

> **测试日期**：2026-12-17  
> **数据声明**：本报告所有数据均来自本地 6 容器 Docker Compose 全栈环境下的真实 Grafana `k6 v0.55.0` 压测输出与网关遥测快照，零估算、零捏造。

---

## 一、测试环境与 6 容器部署拓扑

### 1.1 宿主机与 Docker 资源配置
| 维度 | 实测配置 |
| --- | --- |
| 操作系统 | Microsoft Windows 11 专业版 |
| CPU | 13th Gen Intel(R) Core(TM) i7-13650HX（14 物理核 / 20 逻辑线程） |
| 宿主机内存 | 15.63 GB（测试前可用约 1.94 GB） |
| Docker Engine | 29.6.2（Docker Desktop 分配 20 vCPU / 7.57 GiB RAM） |
| 压测客户端 | Grafana `k6 v0.55.0` (`go1.23.3, windows/amd64`) |
| 压测入口链路 | `k6` → `http://localhost:3000` (Nginx 1.27 零缓冲反代) → `prism-gate-backend:8080` (WebFlux/Netty, `-Xms256m -Xmx512m`) → `mock-llm-primary:9001` / `mock-llm-backup:9002` |

### 1.2 6 容器编排状态（`docker compose ps`）
```text
NAME                          IMAGE                        SERVICE               STATUS                    PORTS
prism-gate-mysql              mysql:8.4                    mysql                 Up (healthy)              0.0.0.0:13306->3306/tcp
prism-gate-redis              redis:7-alpine               redis                 Up (healthy)              0.0.0.0:6379->6379/tcp
prism-gate-mock-llm-primary   prism-gate-mock-llm:latest   mock-llm-primary      Up (healthy)              0.0.0.0:9001->9001/tcp
prism-gate-mock-llm-backup    prism-gate-mock-llm:latest   mock-llm-backup       Up (healthy)              0.0.0.0:9002->9002/tcp
prism-gate-backend            prism-gate-backend:latest    prism-gate-backend    Up (healthy)              0.0.0.0:8080->8080/tcp
prism-gate-frontend           prism-gate-frontend:latest   prism-gate-frontend   Up (healthy)              0.0.0.0:3000->80/tcp
```

### 1.3 Mock 上游基准参数
- `mock-llm-primary`（端口 9001）：`MOCK_LLM_DEFAULT_TTFT_MS=30`，`MOCK_LLM_DEFAULT_CHUNK_DELAY_MS=10`
- `mock-llm-backup`（端口 9002）：`MOCK_LLM_DEFAULT_TTFT_MS=50`，`MOCK_LLM_DEFAULT_CHUNK_DELAY_MS=15`

---

## 二、执行命令

一键执行脚本：[loadtest/run_benchmarks.sh](./run_benchmarks.sh)（支持原生 `k6` 或自动回退 `docker run --rm --network=prism-gate-net grafana/k6`）。

本次实测命令：
```powershell
$env:GATEWAY_URL = "http://localhost:3000"
$env:ADMIN_URL = "http://localhost:8080"
$env:MOCK_PRIMARY_URL = "http://localhost:9001"

k6 run --quiet loadtest/01-sse-concurrency.js
k6 run --quiet loadtest/02-pre-ttft-failover.js
k6 run --quiet loadtest/03-ratelimit-and-cache.js
```

---

## 三、三项基准测试真实结果

### 3.1 基准一：高并发 SSE 长连接吞吐与延迟（`01-sse-concurrency.js`）
- **场景设计**：10 次预热后，先以 10 VU 持续 10s 直连 `mock-llm-primary:9001` 采集基线；随后经由 Nginx 统一入口 `http://localhost:3000/v1/chat/completions` 以 `20 → 50 → 100` 梯度并发持续 65 秒压测流式 SSE 透传（`stream: true, temperature: 0.8` 避开缓存）。

| 指标 | 直连 Mock 上游基线 | 经由 Nginx + PrismGate 网关 | 网关引入附加开销 |
| --- | ---: | ---: | ---: |
| 网关总请求数（65s） | - | **12,574**（失败 0） | - |
| 平均 QPS（65s 梯度均值） | - | **193.45 req/s**（100 VU 峰值 >350 req/s） | - |
| 客户端成功率 | 100.00% | **100.00%** | 0 误差 |
| TTFT P50 | 32.76 ms | **33.42 ms** | **+0.66 ms** |
| TTFT P95 | 34.28 ms | **35.29 ms** | **+1.01 ms** |
| TTFT P99 | 34.99 ms | **39.86 ms** | **+4.87 ms** |
| 流式端到端总耗时（P50 / P95 / P99） | - | **226.23 / 228.64 / 239.14 ms** | - |

> **实测结论**：在 Nginx 显式配置 `proxy_buffering off; proxy_cache off; chunked_transfer_encoding on;` 与 Spring WebFlux 全链路非阻塞透传下，100 并发 SSE 长连接持续压测 0 失败，网关 + Nginx 反向代理引入的 TTFT 附加延迟 P50 仅 **0.66 ms**、P95 仅 **1.01 ms**、P99 仅 **4.87 ms**。

原始输出：
```text
================ [01-sse-concurrency 基准汇总] ================
目标入口: http://localhost:3000
直连基线: http://localhost:9001
---------------------------------------------------------------
网关总请求数       : 12574 (失败: 0)
网关平均 QPS (65s) : 193.45 req/s
网关成功率         : 100.00%
---------------------------------------------------------------
直连基线 TTFT      : P50=32.76ms | P95=34.28ms | P99=34.99ms
网关端到端 TTFT    : P50=33.42ms | P95=35.29ms | P99=39.86ms
网关附加 TTFT 延迟 : P50=0.66ms | P95=1.01ms | P99=4.87ms
网关流式总耗时     : P50=226.23ms | P95=228.64ms | P99=239.14ms
===============================================================
```

---

### 3.2 基准二：Pre-TTFT 自动回退与熔断器自愈（`02-pre-ttft-failover.js`）
- **场景设计**：10 VU 持续 65 秒发送流式请求。第 15 秒调用 `POST /api/admin/mock/profile` 对 `mock-llm-primary` 注入约 60% 混合故障（`errorRate=0.4` 返回 HTTP 503 + `hangRate=0.33` 挂起 3500ms 触发 2000ms Pre-TTFT 超时）；第 40 秒恢复主节点为 `NORMAL`（不手动重置熔断器），观测熔断器自动经由 `HALF_OPEN` 恢复 `CLOSED`。

| 指标 | 实测结果 |
| --- | ---: |
| 客户端总请求数 | **1,557** |
| 客户端整体成功率 | **100.00%**（目标 ≥ 99%） |
| 触发 Pre-TTFT 自动回退次数 | **694 次** |
| 主节点 (`mock-llm-primary`) 服务请求数 | **863 次** |
| 备节点 (`mock-llm-backup`) 接管请求数 | **694 次** |
| 故障恢复期主节点重新接管请求数（45s~65s） | **433 次** |
| 故障注入至熔断器进入 `OPEN` 耗时 | **2,534 ms** |
| 主节点恢复至熔断器自动回归 `CLOSED` 耗时 | **9,587 ms** |
| 全程端到端 TTFT（P50 / P95 / P99） | **36.14 / 58.73 / 61.48 ms** |

**熔断状态机完整自愈轨迹（来自 `GET /api/admin/alerts` 真实落库记录）**：
1. `01:59:22.042`：`CLOSED -> OPEN`（连续 3 次 Pre-TTFT 超时，触发熔断冷却 15s）
2. `01:59:37.196`：`OPEN -> HALF_OPEN`（15s 冷却到期，放行单次探测请求）
3. `01:59:39.197`：`HALF_OPEN -> OPEN`（主节点此时仍在故障期，探测失败立即重回 `OPEN`）
4. `01:59:54.437`：`OPEN -> HALF_OPEN`（主节点已于 40s 恢复，第二次冷却到期触发探测）
5. `01:59:54.471`：`HALF_OPEN -> CLOSED`（34 ms 内探测成功，自动恢复 `CLOSED` 并将流量切回主节点）

原始输出：
```text
================ [02-pre-ttft-failover 基准汇总] ================
客户端总请求数          : 1557
客户端整体成功率        : 100.00%
触发自动回退次数        : 694
主节点服务请求数        : 863
备节点接管请求数        : 694
恢复期主节点重新接管数  : 433
熔断器进入 OPEN 耗时    : 2534 ms
故障恢复后自动 CLOSED   : 9587 ms
端到端 TTFT             : P50=36.14ms | P95=58.73ms | P99=61.48ms
=================================================================
```

---

### 3.3 基准三：精确响应缓存加速与限流准确度（`03-ratelimit-and-cache.js`）
- **场景设计**：
  1. 15 VU × 12s 对比 `temperature=0` 场景下唯一 Prompt（`Cache MISS`）与 5 个热点 Prompt（`Cache HIT`）的吞吐与延迟；
  2. 使用低配额演示凭证 `sk-prism-demo-std-002`（`std-tenant`，限额 `5 RPM / 5000 TPM`）5 VU 并发发送 25 次高频请求，校验 HTTP 429 与 `Retry-After` 响应头。

| 维度 | Cache MISS（回源上游） | Cache HIT（Redis 精确缓存） | 优化幅度 |
| --- | ---: | ---: | ---: |
| 12 秒完成请求数 | 4,746 | **18,527** | **+290.4%** |
| 平均吞吐 QPS | 395.50 req/s | **1,543.92 req/s** | **3.90x 提升** |
| P50 延迟 | 37.16 ms | **7.88 ms** | **-78.80%** |
| P95 延迟 | 41.78 ms | **18.95 ms** | **-54.64%** |
| P99 延迟 | 45.00 ms | **24.58 ms** | **-45.37%** |
| 缓存命中准确度 | - | **100.00%** | 零误判 |

| 限流准确度校验项（`std-tenant`, 5 RPM） | 实测结果 |
| --- | ---: |
| 并发发送请求总数 | 25 |
| 精确放行（HTTP 200） | **5**（与 5 RPM 策略 100% 吻合，无并发穿透） |
| 精确拦截（HTTP 429） | **20** |
| 429 携带合法 `Retry-After` 响应头比例 | **100.00%** |

原始输出：
```text
================ [03-ratelimit-and-cache 基准汇总] ================
[缓存加速对比 (15 VUs × 12s)]
Cache MISS 请求数 / QPS : 4746 reqs | 395.50 req/s
Cache HIT  请求数 / QPS : 18527 reqs | 1543.92 req/s (QPS 提升 3.90x)
Cache MISS 延迟         : P50=37.16ms | P95=41.78ms | P99=45.00ms
Cache HIT  延迟         : P50=7.88ms | P95=18.95ms | P99=24.58ms (P99 降低 45.37%)
缓存命中准确度          : 100.00%
-------------------------------------------------------------------
[限流准确度验证 (std-tenant: 5 RPM)]
发送请求总数            : 25
放行 (HTTP 200)         : 5
限流拦截 (HTTP 429)     : 20
429 携带合法 Retry-After: 100.00%
===================================================================
```

---

## 四、测试过程排查与观测总结

### 4.1 测试前/中发现的优化项记录（优化前 vs 优化后）
1. **基准 01 冷启动 JIT 偏差与 P99 缺失修复**：
   - **优化前（首次试跑）**：k6 默认 `summaryTrendStats` 未开启 `p(99)` 导致 P99 显示 `N/A`，且 `direct_baseline` 在容器刚启动冷态运行（P50 = `35.50 ms`），反高于预热后的网关 P50（`34.78 ms`），导致附加延迟出现负值（`-0.72 ms`）。
   - **优化后（重跑实测）**：在 3 个 k6 脚本中显式启用 `summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max']` 并在 `01-sse-concurrency.js` 增加 `setup()` 预热阶段，重跑后直连与网关基线客观对齐，清晰测出网关附加 TTFT 延迟为 **`P50 +0.66 ms / P95 +1.01 ms / P99 +4.87 ms`**。
2. **MySQL 初始化字符集与容器内服务发现**：
   - 在 `deploy/mysql/init.sql` 显式增加 `SET NAMES utf8mb4;` 并将上游默认地址切换为 Docker 内部 DNS `http://mock-llm-primary:9001` 与 `http://mock-llm-backup:9002`，彻底消除中文初始化乱码并实现 6 容器开箱即通。

### 4.2 全量承压后的队列零丢弃与容器资源水位
累计承压 **49,927 次请求** 后网关内部与容器状态快照：
- **异步审计批量落库队列**：`auditEnqueuedTotal = 49,927`，`auditFlushedTotal = 49,927`，**`auditDroppedTotal = 0`**，队列水位迅速排空至 `0 / 10000`。
- **本地 Caffeine 热缓存命中率**：`tenant = 100%`、`provider = 100%`、`route = 100%`。
- **6 容器稳态资源占用（`docker stats --no-stream`）**：

| 容器名称 | CPU % | 内存占用 | 内存占比 |
| --- | ---: | ---: | ---: |
| `prism-gate-frontend` (Nginx) | 1.88% | 27.01 MiB | 0.35% |
| `prism-gate-backend` (WebFlux) | 0.79% | 524.4 MiB | 6.77% |
| `prism-gate-mock-llm-primary` | 0.10% | 283.7 MiB | 3.66% |
| `prism-gate-mock-llm-backup` | 0.19% | 267.2 MiB | 3.45% |
| `prism-gate-redis` | 0.39% | 18.76 MiB | 0.24% |
| `prism-gate-mysql` | 0.90% | 505.5 MiB | 6.52% |
