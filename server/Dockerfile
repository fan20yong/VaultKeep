# 使用 xcaddy 构建仅包含标准 webdav 模块的最小化 Caddy 镜像
FROM caddy:2-builder AS builder
RUN xcaddy build --with github.com/mholt/caddy-webdav

FROM caddy:2-alpine
COPY --from=builder /usr/bin/caddy /usr/bin/caddy
RUN mkdir -p /srv/vault && chown -R 1000:1000 /srv/vault
USER 1000:1000
