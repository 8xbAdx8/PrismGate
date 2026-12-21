# PrismGate Frontend — AI 网关全栈观测与流量治理控制台

基于 **Vue 3.5 + Vite 6 + TypeScript + Pinia + Vue Router + Element Plus + ECharts 5** 构建，包含实时观测大盘、渠道池与健康治理、访问凭证与配额、路由与回退链、请求日志与告警中心、在线流式调试台 6 大完整页面。

## 本地开发
```bash
npm install
npm run dev       # 默认监听 http://localhost:5173，代理 /v1 与 /api 至 http://localhost:8080
```

## 生产构建与容器化
```bash
npm run build     # 执行 vue-tsc -b 类型检查与 Vite 打包
```
容器化部署见根目录 [docker-compose.yml](../docker-compose.yml)，使用 [nginx.conf](./nginx.conf) 托管静态资源并对 `/v1/chat/completions` 与 `/api/admin/metrics/stream` 开启零缓冲 SSE 透传。
