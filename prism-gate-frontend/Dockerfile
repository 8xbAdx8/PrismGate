# ============================================================================
# PrismGate Frontend 多阶段生产级 Dockerfile (Node 22 + Nginx 1.27 Alpine)
# ============================================================================
FROM node:22-alpine AS builder
WORKDIR /app

COPY package.json ./
RUN --mount=type=cache,id=npm-prismgate-frontend,target=/root/.npm \
    env -u HTTP_PROXY -u HTTPS_PROXY -u http_proxy -u https_proxy -u ALL_PROXY -u all_proxy \
    npm install --registry=https://mirrors.huaweicloud.com/repository/npm/ --no-audit --no-fund --loglevel=http

COPY . .
RUN npm run build

FROM nginx:1.27-alpine
WORKDIR /usr/share/nginx/html

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=builder /app/dist ./

EXPOSE 80

HEALTHCHECK --interval=10s --timeout=3s --start-period=5s --retries=3 \
    CMD wget -qO- http://127.0.0.1:80/ > /dev/null || exit 1

CMD ["nginx", "-g", "daemon off;"]
