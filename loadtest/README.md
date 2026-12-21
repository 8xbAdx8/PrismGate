# PrismGate k6 性能基准测试套件

本目录包含面向 PrismGate 6 容器全栈环境的 Grafana k6 性能基准脚本与实测报告：

- `01-sse-concurrency.js`：高并发 SSE 长连接吞吐与延迟基准（直连基线对比 + 20→50→100 VU 梯度压测）
- `02-pre-ttft-failover.js`：主渠道 60% 混合故障注入下的 Pre-TTFT 自动回退与熔断器 `HALF_OPEN -> CLOSED` 自愈验证
- `03-ratelimit-and-cache.js`：精确响应缓存（`temperature=0`）加速对比与低配额 RPM/TPM 限流准确度验证
- `run_benchmarks.sh`：一键执行脚本（优先使用本机 `k6`，未安装时自动调用 `grafana/k6` 容器接入 `prism-gate-net` 运行）
- [results.md](./results.md)：实测硬件环境、测试命令、原始输出与容器资源水位报告
