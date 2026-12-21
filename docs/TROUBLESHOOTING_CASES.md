# PrismGate 性能与稳定性调优复盘案例集

本文沉淀 PrismGate 在高并发 SSE 长连接代理架构演进中的 2 个典型工程排障与调优复盘，文中涉及的所有类名、配置项、Micrometer/Actuator 指标与基准数据均 100% 来源于当前仓库源码与 `loadtest/results.md` 实测记录。

---

## 案例 1：高并发 SSE 长连接下 Reactor Netty `ConnectionProvider` 连接池打满引发 TTFT P99 飙升与等待超时

### 1.1 现象与监控指标
在 LLM 流式推理场景中，单次 HTTP SSE 连接的存活时间通常在 `200 ms ~ 30 s`（远高于传统微服务短请求 `5~20 ms`）。当并发虚拟用户数爬升至 `50 ~ 100 VU` 且 `WebClient` 底层 Reactor Netty `ConnectionProvider` 容量偏小（例如使用过小的最大连接数或过小的等待队列）时，会出现以下典型监控异常：
- **首字延迟（TTFT）长尾恶化**：`prismgate_proxy_ttft_seconds` 与前端观测大盘中的 `TTFT P95 / P99` 从常态 `35~40 ms` 迅速飙升至数百甚至数千毫秒，且上游 `mock-llm-primary` 自身的响应延迟并未升高。
- **连接池指标告警**：访问 `GET /actuator/prometheus` 可见：
  - `reactor_netty_connection_provider_active_connections{name="prismgate-upstream-pool"}` 长时间贴近 `maxConnections` 上限；
  - `reactor_netty_connection_provider_pending_connections{name="prismgate-upstream-pool"}` 持续大于 0 并快速攀升；
  - `reactor_netty_connection_provider_idle_connections` 归零。
- **级联触发误熔断**：当请求在连接池排队等待的时间叠加网络与上游处理耗时超过路由 `ttft_timeout_ms`（默认 `2000 ms`）或 `pendingAcquireTimeoutMs` 时，会抛出 `PoolAcquireTimeoutException` / `PoolAcquirePendingLimitException`，进而被 `ChatProxyService` 捕获为 Pre-TTFT 失败并触发 `ChannelCircuitBreaker` 误熔断或请求降级回退。

### 1.2 复现步骤
本案例可直接在当前 6 容器环境中通过收缩连接池环境变量并运行 k6 高并发脚本精准复现：

1. **临时收紧连接池配置**（在 `docker-compose.yml` 中为 `prism-gate-backend` 覆盖环境变量并重启容器）：
   ```yaml
   environment:
     PRISMGATE_UPSTREAM_MAX_CONNECTIONS: 20
     PRISMGATE_UPSTREAM_PENDING_ACQUIRE_MAX_COUNT: 20
     PRISMGATE_UPSTREAM_PENDING_ACQUIRE_TIMEOUT_MS: 1000
   ```
2. **拉起 100 VU 梯度 SSE 压测**：
   ```bash
   ./loadtest/run_benchmarks.sh 01
   ```
3. **压测期间实时采样连接池与监控流**：
   ```bash
   # 1. 采样 Reactor Netty 连接池指标
   curl -s http://localhost:8080/actuator/prometheus | grep "reactor_netty_connection_provider"

   # 2. 观察网关日志中的 Acquire 超时或 Pending 上限错误
   docker logs --tail 100 prism-gate-backend | grep -E "PoolAcquire|Pre-TTFT|CIRCUIT_BREAKER"
   ```
4. **预期复现结果**：当并发数超过 20 VU 后，`active_connections` 被钉死在 20，`pending_connections` 触及 20 上限，开始出现 `PoolAcquirePendingLimitException` / `PoolAcquireTimeoutException`，TTFT P99 急剧抬升。

### 1.3 定位手段（Actuator / `jstack` / 日志）
1. **Prometheus + Actuator 指标定界（区分“上游慢”还是“网关排队慢”）**：
   - 对比 `01-sse-concurrency.js` 中的直连基线 `direct_ttft_ms` 与网关 `gateway_ttft_ms`：若直连上游 P99 仅 `~35 ms`，而网关 TTFT P99 达数百毫秒，说明瓶颈在网关出站建连/获取连接环节，而非上游推理服务。
   - 检查 `reactor_netty_connection_provider_total_connections`、`active_connections`、`pending_connections` 三项曲线：若 `active == maxConnections` 且 `pending > 0`，可直接锁定为连接池容量瓶颈。
   - 检查 `prismgate_proxy_sse_active`（定义于 `ChatProxyService`）：核对当前活跃 SSE 流数量是否已超过 `maxConnections`。
2. **`jstack` 排查线程状态（排除 EventLoop 阻塞）**：
   ```bash
   docker exec prism-gate-backend jstack 1 | grep -A 12 "reactor-http-epoll"
   ```
   观察到 `reactor-http-epoll-*` 线程全部处于 `RUNNABLE`（`epollWait`）而非 `BLOCKED/TIMED_WAITING`，确认并非线程阻塞导致的延迟，而是异步等待连接池租借队列（`SimpleConnectionPool`）触发背压。
3. **网关日志定位异常栈**：
   在 `ChatProxyService` 的异常日志中可直接定位 `reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException` 或 `PoolAcquirePendingLimitException`，以及 `gateway_alert_event` 表中的 `CIRCUIT_BREAKER_OPEN` 事件。

### 1.4 根因分析
1. **长连接占用模型（Little's Law）**：
   - 根据利特尔法则 $\text{并发连接数 } L = \lambda \times W$：在 SSE 场景下，即使平均 QPS 为 200 req/s，只要单次流式吐字持续 `230 ms`，常态占用的活跃连接就需要约 $200 \times 0.23 \approx 46$ 条；若接入真实公网大模型（单次生成 5~10 秒），哪怕仅 50 QPS 也需要 `250 ~ 500` 条长连接同时保持。
2. **连接池参数与空闲连接生命周期失配**：
   - 默认或过小的 `maxConnections` 会导致大量请求卡在 `pendingAcquire` 队列中，排队等待时间直接计入客户端首字延迟（TTFT）。
   - 如果缺少后台空闲连接淘汰（`evictInBackground`）与最大存活时间（`maxLifeTime`），上游服务或 NAT/LB 静默断开的半开空闲连接（Half-open TCP）在复用时会触发 `PrematureCloseException`（Connection reset by peer），额外增加建连重试与 TTFT 抖动。
3. **HTTP 自动压缩干扰流式逐片透传**：
   - 若上游客户端开启 `compress(true)` 或后端/Nginx 开启响应缓冲，会引发分块合并，破坏 SSE 零攒包实时吐字特性。

### 1.5 优化方案与实测对比
在 `prism-gate-backend/src/main/java/com/prismgate/gateway/config/WebClientConfig.java` 与 `application.yml` 中实施以下系统性调优：

1. **按业务并发峰值合理扩容独立连接池**（`prismgate.upstream.*`）：
   ```yaml
   prismgate:
     upstream:
       pool-name: prismgate-upstream-pool
       max-connections: 500                # 支持高并发长连接 SSE 透传
       pending-acquire-max-count: 1000     # 突发流量缓冲队列，防瞬间雪崩拒绝
       pending-acquire-timeout-ms: 5000    # 避免无限排队拖垮内存
       max-idle-time-seconds: 30           # 主动淘汰超时空闲连接，规避上游静默断连
       max-life-time-seconds: 120          # 强制轮换长连接，均衡上游多实例负载
       default-connect-timeout-ms: 3000
       default-response-timeout-ms: 60000
       max-in-memory-size-bytes: 4194304
   ```
2. **底层 Reactor Netty `HttpClient` 面向 SSE 精细调优**（见 `WebClientConfig.java`）：
   - 开启 `.evictInBackground(Duration.ofSeconds(30))` 周期清理过期连接，开启 `.metrics(true)` 将连接池实时状态暴露给 Prometheus；
   - 设置 `ChannelOption.TCP_NODELAY = true`（禁用 Nagle 算法，消除小帧 SSE 40ms 延迟）与 `ChannelOption.SO_KEEPALIVE = true`；
   - 显式设置 `.compress(false)`，杜绝上游响应解压重缓冲对逐帧透传的干扰。
3. **配合 Nginx 零缓冲配置**（`prism-gate-frontend/nginx.conf`）：
   - 对 `/v1/chat/completions` 与 `/api/admin/metrics/stream` 显式配置 `proxy_buffering off; proxy_cache off; chunked_transfer_encoding on; proxy_read_timeout 300s;`。

**调优前后对比（基于 `01-sse-concurrency.js` 20→50→100 VU 压测模型）**：

| 对比维度 | 受限配置复现态（`max-connections=20`） | 生产调优态（`max-connections=500`, 实测数据见 `loadtest/results.md`） |
| --- | --- | --- |
| 连接池状态 (`active / pending`) | `active` 持续打满上限 20，`pending` 队列溢出报 `PoolAcquire*Exception` | `active` 随并发平滑伸缩，远低于 500 上限，`pending=0` |
| 100 VU 梯度压测成功率（65s） | 出现连接等待超时失败并引发误熔断 | **100.00%**（12,574 请求，**0 失败**） |
| 网关端到端 TTFT（P50 / P95 / P99） | 排队叠加导致 P99 飙升至数百~数千 ms | **`33.42 / 35.29 / 39.86 ms`**（相对直连基线附加延迟仅 **`+0.66 / +1.01 / +4.87 ms`**） |
| 平均 QPS（65s 梯度均值） | 被连接池并发度锁死，吞吐严重受限 | **193.45 req/s**（100 VU 峰值 >350 req/s） |

---

## 案例 2：高并发数据面同步写 MySQL 阻塞 Reactor EventLoop 的架构演进与异步背压设计

### 2.1 现象与监控指标
在 Spring WebFlux（Reactor Netty）网关中，Netty EventLoop 工作线程数默认仅等于 CPU 逻辑核数（如 8~20 个线程），且承担了全站所有 HTTP 连接的编解码、TLS/Socket I/O 与 SSE 帧调度。若在数据面请求完成回调（`doFinally` / `doOnComplete`）中**直接调用同步 JDBC（`JdbcTemplate` / `JdbcClient`）写入 `pg_request_audit_log`**，在高并发下会迅速引发灾难性雪崩：
- **吞吐断崖式下跌**：原本可轻松支撑 1,500+ QPS（缓存命中）与 300+ QPS（SSE 流式）的网关，在 MySQL 单行 `INSERT` 耗时波动（5~50 ms，含网络 RTT + InnoDB 刷盘/索引维护 + HikariCP 连接争抢）时，全部 EventLoop 线程被同步等待占满。
- **健康检查与 SSE 心跳假死**：连不查库的纯内存接口（如 `/actuator/health`、`/api/admin/metrics/stream` 每 2 秒 SSE 推送）都会出现明显卡顿或超时，因为它们的 I/O 事件与阻塞的 JDBC 调用共享同一组 EventLoop 线程。
- **HikariCP 连接池耗尽**：当并发数高于 `spring.datasource.hikari.maximum-pool-size`（默认 `20`）时，大量 EventLoop 线程在 `HikariPool.getConnection()` 上最长阻塞 `connection-timeout: 5000 ms`，直接拖垮全站 TTFT。

### 2.2 复现步骤
PrismGate 在仓储层内置了运行时线程隔离守卫，可以通过以下两种方式验证并复现该问题：

1. **单元测试直接复现 EventLoop 误调 JDBC 拦截**（已固化为 [ThreadIsolationGuardTest.java](file:///D:/vibe-project/PrismGate/prism-gate-backend/src/test/java/com/prismgate/gateway/ThreadIsolationGuardTest.java)）：
   ```bash
   mvn -f prism-gate-backend/pom.xml test -Dtest=ThreadIsolationGuardTest,AuditLogAsyncServiceTest
   ```
   - `ThreadIsolationGuardTest.shouldRejectBlockingJdbcCallOnNonBlockingThread` 在 `Schedulers.parallel()` 非阻塞线程触发 `SchedulerConfig.assertOffNonBlockingThread(...)`，立刻抛出 `IllegalStateException("线程隔离违规：禁止在非阻塞 EventLoop 线程上执行阻塞 JDBC 操作")`；
   - `AuditLogAsyncServiceTest` 将 `queueCapacity` 设为 `5` 并连续快速投递 `6` 条日志，验证第 6 条触发保护性丢弃（`droppedCount == 1`）且永不阻塞调用方线程。
2. **高并发压测验证异步批量写入抗压能力**：
   执行完整 3 项 k6 压测（累计近 **5 万次请求**，峰值 Cache HIT 达 **1,543.92 req/s**），同步观察 `GET /api/v1/admin/overview` 与 MySQL 行数。

### 2.3 定位手段（Actuator / `jstack` / 日志）
1. **`jstack` 线程快照定位 EventLoop 阻塞（生产黄金手段）**：
   若存在同步 JDBC 泄漏到 EventLoop，执行 `docker exec prism-gate-backend jstack 1` 会在 `reactor-http-epoll-*` 线程栈中直接看到：
   ```text
   "reactor-http-epoll-3" ... TIMED_WAITING (parking)
       at com.zaxxer.hikari.pool.HikariPool.getConnection(...)
       at org.springframework.jdbc.core.JdbcTemplate.update(...)
   ```
   一旦在 `reactor-http-epoll-*` 或 `parallel-*` 线程名下看到 `HikariPool`、`SocketInputStream.socketRead0` 或 `mysql.cj`，即可 100% 确诊为 EventLoop 污染事故。
2. **Actuator / Micrometer 指标定位审计队列与连接池背压**：
   - `prismgate_audit_queue_size`（Gauge）：实时监控 `ArrayBlockingQueue` 内存积压条数；
   - `prismgate_audit_enqueued_total` / `prismgate_audit_flushed_total` / `prismgate_audit_dropped_total`（Counter）：实时核对入队、落库与保护性丢弃比例；
   - `prismgate_audit_batch_flush_duration_seconds`（Timer）：观测单批 100 条 JDBC 批量写入 MySQL 的 P99 耗时；
   - `hikaricp_connections_pending` & `hikaricp_connections_active`：监控数据库连接争抢情况。
3. **运行时守卫与告警日志**：
   - 任何开发人员误在非阻塞线程调用 `Repository` 方法，`SchedulerConfig.assertOffNonBlockingThread` 立即在日志中打印违规线程名与方法名，将隐患扼杀在测试期；
   - 当队列写满触发保护性降级时，`AuditLogAsyncService` 会按第 1 条及每 100 条限频输出 `WARN` 日志：`审计日志有界队列已满(capacity=10000)，触发保护性丢弃`。

### 2.4 根因分析
1. **IO 模型冲突**：Reactor Netty 依赖“少量 EventLoop 线程 + 全非阻塞事件回调”支撑高并发；JDBC 是同步阻塞 BIO，每一次单条 `INSERT` 都要占用线程等待数据库网络往返与磁盘事务提交，哪怕仅 5 ms，20 个 EventLoop 线程的理论极限也被锁死在 `4,000` 次/秒以内，且极易因 MySQL 慢查询或主从抖动引发全网雪崩。
2. **无界队列的风险**：如果简单改用 `LinkedBlockingQueue`（无界）或 `Executors.newCachedThreadPool()` 做异步，一旦 MySQL 短暂宕机或写盘变慢，高并发请求日志会无限堆积在 JVM 堆内（`-Xmx512m`），几分钟内直接引发 `OutOfMemoryError` 拖死整个网关。
3. **主次业务优先级倒置**：请求审计日志属于**旁路可观测数据**，绝不允许因为日志落库变慢而阻塞或拖垮**核心推理转发链路**。

### 2.5 优化方案与实测对比
PrismGate 采用 **“四层防御体系”** 彻底根治该问题：

1. **架构演进：有界内存队列 + 独立守护线程定时/定量批量刷盘**（见 `AuditLogAsyncService.java`）：
   - **零阻塞入队**：数据面（EventLoop）调用 `auditLogAsyncService.enqueue(log)`，底层执行 `ArrayBlockingQueue.offer(log)`（纳秒级无阻塞操作，容量 `prismgate.audit.queue-capacity: 10000`）。
   - **定时 + 定量双触发批量消费**：独立后台守护线程 `prismgate-audit-flusher` 通过 `poll(remainingWaitMs)` + `drainTo(batch, batchSize - batch.size())` 凑批，满足 **满 100 条**（`batch-size: 100`）或 **间隔 1,000 ms**（`flush-interval-ms: 1000`）即刻触发一次 `RequestAuditLogRepository.batchInsert(batch)`。
   - **MySQL 批写协议级加速**：JDBC URL 显式开启 `rewriteBatchedStatements=true`，将 100 条 `INSERT` 重写为单条 Multi-Value `INSERT INTO pg_request_audit_log VALUES (...), (...), ...`，把 100 次网络 RTT + 事务开销压缩为 **1 次**，吞吐提升一个数量级以上。
2. **满载背压与保护性丢弃策略**：
   - 当 MySQL 彻底不可用导致队列填满 10,000 条时，`offer()` 立即返回 `false`，不阻塞 EventLoop、不撑爆 512MB 堆内存，记录 `prismgate.audit.dropped.total` 指标并限频告警，保证核心 AI 转发 100% 存活。
3. **优雅停机排空（Graceful Drain）**：
   - `@PreDestroy shutdown()` 停止接收后中断等待并调用 `t.join(5000)` + `flushNow()`，确保容器重启或滚动发布时内存队列残留日志全部安全落库。
4. **编译/运行双防线线程隔离**：
   - 控制面及缓存刷新全部显式 `.subscribeOn(jdbcScheduler)`（`Schedulers.boundedElastic()`）；
   - 全部 6 个 Repository 的每一个方法入口均强制执行 `SchedulerConfig.assertOffNonBlockingThread(...)`。

**架构演进实测效果（来自 `loadtest/results.md` 真实数据）**：

| 对比维度 | 传统同步单条写库（EventLoop 直调 JDBC） | 有界队列 + 批量写库 + 线程隔离（当前实测结果） |
| --- | --- | --- |
| 数据面入队开销 | 每次请求阻塞等待 MySQL 网络 RTT + 事务提交（ms~s 级） | `ArrayBlockingQueue.offer()` 纳秒级返回，零阻塞 EventLoop |
| 缓存命中场景极限吞吐 | 受 MySQL 单条写盘及 HikariCP 20 连接上限严重制约 | **`1,543.92 req/s`**（P50 仅 **7.88 ms**） |
| 高并发累计 49,927 请求落库表现 | 极易触发连接池超时与 EventLoop 假死 | **`auditEnqueuedTotal=49,927 / auditFlushedTotal=49,927 / auditDroppedTotal=0`**，压测结束瞬间队列排空至 `0` |
| MySQL 异常/抖动时主链路影响 | EventLoop 全部挂死，全站 AI 接口不可用 | 队列承接 10,000 条突发缓冲，满载自动保护性丢弃，核心转发链路零受影响 |
| 网关 JVM 内存水位 (`-Xmx512m`) | 高并发请求积压易 OOM | 累计承压近 5 万请求后稳态内存 **`524.4 MiB`**（含堆外），无 OOM 风险 |
