# PrismGate 升级与回滚

## 本地演示

全新环境运行 `docker compose up -d --build`，访问 http://127.0.0.1:3000 。Compose 只把演示端口绑定到本机。默认管理令牌为 `local-demo-admin`，可通过 `PRISM_ADMIN_TOKEN` 覆盖。租户请使用自己的 API Key 访问 `/usage`。管理令牌和租户凭证分开使用。

已有 MySQL 卷不会重新运行初始化 SQL。已有环境先按下节升级再重建。直接运行后端时，显式指定 `SPRING_PROFILES_ACTIVE=demo` 和管理令牌才能使用本地 Mock。演示环境允许明文测试密钥，仅填写虚构凭证。

## 现有实例升级

1. 在隔离的数据库副本上演练。记录原镜像、配置和账期余额，停止入口流量，等待在途请求结束及审计队列刷完，再备份数据库。避免新旧版本同时写入。
2. 确认连接指向实际业务库。早期版本先核对 stage2、stage3 的表字段，特别是 `budget_reset_at`。在目标库执行 [usage_ledger.sql](../deploy/mysql/usage_ledger.sql)。该脚本只新建账本，不修改已有表。
3. 若需要延续旧消费，首次启动前在同一数据库执行 [import_prior_usage.sql](../deploy/mysql/import_prior_usage.sql)，核对各租户当月消费和最近重置时间。旧审计有丢失的可能，须与上游账单对账。跳过导入会从空账本开始。导入只用于升级窗口。
4. 为每个备用渠道配置相同逻辑模型的独立路由、映射及单价。无有效映射的备用渠道会跳过。校核每个租户的并发上限和月预算，零预算会拒绝需要预占正金额的请求。
5. 生产切换前停用演示租户、Mock 渠道及相关路由。将上游密钥转移到密钥管理环境，将数据库的 `api_key` 改成引用，例如 `env:PRISM_KEY_PRIMARY`。轮换以前存储过的明文密钥。切勿对已有业务库运行演示初始化脚本。
6. 启动新实例，确认配置预热成功。检查匿名管理请求返回 401、只读用户写请求返回 403、管理会话退出失效，再用测试租户核对流式和非流式的成功、取消、限流、回退、缓存及预算消耗。最后逐步恢复流量。

回滚时先停止入口并保留新账本及审计记录。恢复同一版本的应用、数据库快照和密钥配置，核对升级后发生的消费后再放量。旧版无法解析密钥引用，也没有新版的管理权限控制。回滚期间将管理入口保持在隔离网络。

## 独立生产部署

- 新库先检查 [schema.sql](../deploy/mysql/schema.sql) 中的库名 `prism_gate`，执行基础表脚本后在同一库执行账本脚本。生产初始化不填充演示数据。先通过管理台创建渠道、模型路由、租户与策略，再开放流量。
- 基于 [production.env.example](../production.env.example) 在受保护环境生成 `.env.prod`，使用独立 MySQL 和 Redis，配置证书信任、网络隔离与持久化。Redis 限流和缓存共享实例时监控内存，避免策略键被淘汰。
- 配置唯一、随机且不少于 32 个字符的 `PRISM_ADMIN_TOKEN`。其余角色令牌可选，必须彼此不同。生产上游地址使用 HTTPS，并在 `PRISM_UPSTREAM_ORIGINS` 填入逗号分隔的精确来源，不带路径或尾斜杠。每个 `PRISM_KEY_*` 同时提供对应的 `_ORIGIN`。修改环境变量后重建后端容器。数据库中只存引用。
- 使用独立命令 `docker compose -f compose.prod.yml up -d --build`。该编排不包含数据库、Redis 或 Mock。主机的 TLS 入口转发到 `127.0.0.1:3000`，关闭 SSE 响应缓冲，配置长连接超时。Secure 会话 Cookie 需要 HTTPS。多实例使用会话粘滞，当前会话和熔断状态保存在节点内。
- 正式接口的调用方式保留 `Authorization: Bearer <tenant-key>`。脚本访问管理接口使用 `X-Prism-Admin`，不要将令牌写入 URL。浏览器的 `POST /api/session` 用令牌换取会话，空闲 30 分钟过期，写操作同时需要 `X-Prism-UI: 1`。管理操作会记录角色、方法和路径。所有角色均能读取管理数据，角色令牌仅分配给受信任的内部人员。

| 角色变量 | 管理写入范围 |
| --- | --- |
| PRISM_ADMIN_TOKEN | 所有管理写操作，生产禁用故障注入 |
| PRISM_OPS_TOKEN | 渠道探活、熔断重置、告警确认 |
| PRISM_FINANCE_TOKEN | 预算重置 |
| PRISM_VIEWER_TOKEN | 只读 |

## 请求与计费口径

- 入站 JSON 和非流式响应聚合上限为 4 MiB。单次上游尝试链最长 10 分钟。模型名最长 128 字符，显式输出上限 1 到 65536，候选数 1 到 128。网关生成唯一请求 ID，合规的原始请求 ID 可作为缺省 Trace ID。
- 首字门限会等待有效内容、工具调用或终止事件，忽略心跳与空角色。缓存按租户、路由、渠道版本及完整请求隔离。复杂工具请求、回退结果和不完整 SSE 跳过写入。缓存使用独立版本键，无需清空旧 Redis。
- 按服务本地自然月与最近重置时间的较晚者计算账期。未命中缓存时按候选最高预估金额占用预算。预算不足返回 402，并发不足返回 429。并发只统计实际转发的流，预占超 11 分钟后释放并发槽。缓存命中免上游费用。普通审计可丢弃，账本单独持久化。财务核对以账本及供应商账单为准。
- 输入 Token 按内容估算，未给输出上限按每个候选 512 预占，不改写供应商默认输出长度。缺少 usage 时可能估算，实际金额可能高于预占。账本保存路由单价和每次尝试的状态耗时，按最终返回渠道结算。供应商对失败尝试、取消后的继续生成等收费需要另行核对。
- 结算失败自动重试 3 次。长时间 PENDING 的金额继续占用预算。通过下面的只读查询找到需要对账的记录，核实供应商消费后按财务流程处理。禁止直接批量清零。

```sql
SELECT request_id,tenant_id,created_at,amount_usd
FROM pg_usage_ledger
WHERE state='PENDING' AND created_at < NOW() - INTERVAL 11 MINUTE;
```

## 路由和验证

同优先级默认按路由权重随机分配。设置 `PRISMGATE_ROUTING_PREFER_COST=true` 选择输入、输出单位价格之和最低的候选，保留主备优先级。渠道权重和突发容量字段保留兼容，当前未用于流量分配。Azure 选择 AZURE_OPENAI，地址填写资源根地址，映射模型填部署名，使用 [Azure OpenAI v1](https://learn.microsoft.com/en-us/azure/foundry/openai/api-version-lifecycle)。其余通道使用 OpenAI 兼容的 Chat Completions 协议。

- 根目录执行 `mvn test`。设置 `PRISM_TEST_REDIS_PORT` 指向本机独立测试 Redis 后会运行 Lua 集成测试。不要指向业务实例。
- 前端使用 Node 24，在 `prism-gate-frontend` 执行 `npm ci`、`npm test`、`npm run build`。
- k6 01 脚本按相同并发阶梯记录 TTFB。演示服务启动后在环境中设置测试租户 `API_KEY`，运行 `node loadtest/measure-first-output.mjs` 可测出首个有效内容到达时间。旧版压测数据不能用于本次验收。
- 升级后应重新基准测试数据库行锁等待、账本月度汇总、连接池及长连接内存。实时指标为当前节点数据，每日聚合仍来自审计日志。
