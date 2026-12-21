#!/usr/bin/env bash
set -euo pipefail

# ============================================================================
# PrismGate k6 性能基准测试统一执行脚本
# 用法:
#   ./loadtest/run_benchmarks.sh              # 依次执行全部 3 个基准脚本
#   ./loadtest/run_benchmarks.sh 01           # 仅执行 01-sse-concurrency.js
#   ./loadtest/run_benchmarks.sh 02           # 仅执行 02-pre-ttft-failover.js
#   ./loadtest/run_benchmarks.sh 03           # 仅执行 03-ratelimit-and-cache.js
# ============================================================================

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="${1:-all}"
DOCKER_NETWORK="${DOCKER_NETWORK:-prism-gate-net}"

# 默认指向 Nginx 全栈统一入口 (容器网络内直连，避免宿主机端口转发损耗)
GATEWAY_URL="${GATEWAY_URL:-http://prism-gate-frontend:80}"
ADMIN_URL="${ADMIN_URL:-http://prism-gate-backend:8080}"
MOCK_PRIMARY_URL="${MOCK_PRIMARY_URL:-http://mock-llm-primary:9001}"

run_k6() {
  local script_name="$1"
  echo ""
  echo "========================================================================"
  echo "  Running k6 benchmark: ${script_name}"
  echo "  GATEWAY_URL=${GATEWAY_URL} | ADMIN_URL=${ADMIN_URL}"
  echo "========================================================================"

  if command -v k6 >/dev/null 2>&1; then
    GATEWAY_URL="${GATEWAY_URL}" \
    ADMIN_URL="${ADMIN_URL}" \
    MOCK_PRIMARY_URL="${MOCK_PRIMARY_URL}" \
      k6 run "${SCRIPT_DIR}/${script_name}"
  else
    echo "[Info] 本机未检测到 k6，自动通过 Docker 容器 (grafana/k6, network=${DOCKER_NETWORK}) 运行..."
    docker run --rm \
      --network="${DOCKER_NETWORK}" \
      -v "${SCRIPT_DIR}:/scripts:ro" \
      -e "GATEWAY_URL=${GATEWAY_URL}" \
      -e "ADMIN_URL=${ADMIN_URL}" \
      -e "MOCK_PRIMARY_URL=${MOCK_PRIMARY_URL}" \
      grafana/k6:latest run "/scripts/${script_name}"
  fi
}

case "${TARGET}" in
  01)
    run_k6 "01-sse-concurrency.js"
    ;;
  02)
    run_k6 "02-pre-ttft-failover.js"
    ;;
  03)
    run_k6 "03-ratelimit-and-cache.js"
    ;;
  all)
    run_k6 "01-sse-concurrency.js"
    run_k6 "02-pre-ttft-failover.js"
    run_k6 "03-ratelimit-and-cache.js"
    ;;
  *)
    echo "未知参数: ${TARGET}（可选: all | 01 | 02 | 03）" >&2
    exit 1
    ;;
esac

echo ""
echo "[Done] 基准测试执行完毕。"
