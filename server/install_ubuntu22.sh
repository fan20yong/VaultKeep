#!/usr/bin/env bash
# ==============================================================================
# VaultKeep 零知识同步服务端 —— 阿里云 Ubuntu 22.04 (2C2G 低内存专版) 一键部署脚本
# 特点：
#   1. 直接下载官方预编译 Caddy(含 WebDAV 插件) 单二进制，零编译、不爆 2G 内存；
#   2. 常驻内存仅约 20~30 MB，systemd 非 root 用户隔离运行；
#   3. 支持两种模式：
#      - 模式 A（推荐）：Tailscale 私有内网模式（免域名、免备案、公网 0 端口暴露）；
#      - 模式 B：直连公网 IP 自签名 HTTPS 模式（免域名、免备案，生成证书 SHA-256 指纹供客户端锁定防中间人）。
# ==============================================================================
set -euo pipefail

if [ "$(id -u)" -ne 0 ]; then
    echo "请使用 root 或 sudo 运行此脚本"
    exit 1
fi

INSTALL_DIR="/opt/vaultkeep-sync"
VAULT_DIR="$INSTALL_DIR/vault"
CERT_DIR="$INSTALL_DIR/certs"
BACKUP_DIR="/var/backups/vaultkeep-snapshots"
PORT="${SYNC_PORT:-18443}"
SERVER_IP="${SERVER_IP:-198.51.100.10}"
MODE="${SYNC_MODE:-selfsigned}"  # 可选: tailscale 或 selfsigned

echo "=== [1/6] 创建隔离运行用户与目录 ==="
id -u vaultsync >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin vaultsync
mkdir -p "$VAULT_DIR" "$CERT_DIR" "$BACKUP_DIR"

echo "=== [2/6] 下载预编译含 WebDAV 模块的 Caddy（无需本机编译，不占 2G 内存） ==="
if [ ! -x /usr/local/bin/caddy-vaultkeep ]; then
    curl -fsSL "https://caddyserver.com/api/download?os=linux&arch=amd64&p=github.com/mholt/caddy-webdav" \
        -o /usr/local/bin/caddy-vaultkeep
    chmod 755 /usr/local/bin/caddy-vaultkeep
fi

echo "=== [3/6] 生成随机安全路径与 32 位独立 WebDAV 凭据 ==="
SECRET_PATH="/v_$(openssl rand -hex 16)"
BASIC_USER="vk_$(openssl rand -hex 4)"
BASIC_PASS="$(openssl rand -base64 24 | tr -d '/+=' | head -c 28)"
PASS_HASH="$(/usr/local/bin/caddy-vaultkeep hash-password --plaintext "$BASIC_PASS")"

CERT_PIN=""
if [ "$MODE" = "selfsigned" ]; then
    echo "=== [4/6] 生成自签名 ECDSA TLS 证书（有效期 10 年，含公网 IP SAN） ==="
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
        -nodes -days 3650 \
        -keyout "$CERT_DIR/server.key" \
        -out "$CERT_DIR/server.crt" \
        -subj "/CN=$SERVER_IP" \
        -addext "subjectAltName=IP:$SERVER_IP,IP:127.0.0.1"
    chmod 600 "$CERT_DIR/server.key"
    CERT_PIN="$(openssl x509 -in "$CERT_DIR/server.crt" -outform der | openssl dgst -sha256 | awk '{print toupper($2)}')"
    BIND_HOST="0.0.0.0"
    TLS_BLOCK="tls $CERT_DIR/server.crt $CERT_DIR/server.key"
    ACCESS_URL="https://${SERVER_IP}:${PORT}${SECRET_PATH}"
else
    echo "=== [4/6] 配置 Tailscale 私网模式 ==="
    TS_IP="$(tailscale ip -4 2>/dev/null | head -n 1 || true)"
    if [ -z "$TS_IP" ]; then
        echo "未检测到 Tailscale IP，请先运行: curl -fsSL https://tailscale.com/install.sh | sh && tailscale up"
        exit 1
    fi
    BIND_HOST="$TS_IP"
    TLS_BLOCK=""
    ACCESS_URL="http://${TS_IP}:${PORT}${SECRET_PATH}"
fi

cat > "$INSTALL_DIR/Caddyfile" <<EOF
{
    admin off
    order webdav before file_server
}

https://${BIND_HOST}:${PORT} {
    ${TLS_BLOCK}

    header {
        X-Robots-Tag "noindex, nofollow"
        X-Content-Type-Options "nosniff"
        X-Frame-Options "DENY"
        Referrer-Policy "no-referrer"
        -Server
    }

    handle_path ${SECRET_PATH}* {
        basic_auth {
            ${BASIC_USER} ${PASS_HASH}
        }
        request_body {
            max_size 50MB
        }
        webdav {
            root ${VAULT_DIR}
        }
    }

    handle {
        respond 404
    }
}
EOF

# 若使用 Tailscale 纯内网 WireGuard 加密隧道，则用 http 监听在 Tailscale 网卡上即可（底层已有 WireGuard 端到端加密）
if [ "$MODE" = "tailscale" ]; then
    sed -i "s|^https://${BIND_HOST}:${PORT}|http://${BIND_HOST}:${PORT}|" "$INSTALL_DIR/Caddyfile"
fi

chown -R vaultsync:vaultsync "$INSTALL_DIR"
chmod 700 "$VAULT_DIR" "$CERT_DIR"

echo "=== [5/6] 写入 systemd 服务（内存上限 128MB，非 root 运行） ==="
cat > /etc/systemd/system/vaultkeep-sync.service <<EOF
[Unit]
Description=VaultKeep Zero-Knowledge WebDAV Sync
After=network-online.target
Wants=network-online.target

[Service]
User=vaultsync
Group=vaultsync
ExecStart=/usr/local/bin/caddy-vaultkeep run --config ${INSTALL_DIR}/Caddyfile
Restart=on-failure
RestartSec=5
MemoryMax=128M
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=${VAULT_DIR}
PrivateTmp=true

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable --now vaultkeep-sync.service

echo "=== [6/6] 配置防删库/防勒索每小时隔离只读快照 ==="
cat > "$INSTALL_DIR/backup_snapshots.sh" <<'BKP'
#!/usr/bin/env bash
set -euo pipefail
SRC_DIR="/opt/vaultkeep-sync/vault"
BACKUP_DIR="/var/backups/vaultkeep-snapshots"
KEEP_COUNT=72
mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"
TIMESTAMP="$(date +%Y%m%d_%H%M%S)"
for kdbx in "$SRC_DIR"/*.kdbx; do
    [ -e "$kdbx" ] || continue
    MAGIC="$(head -c 4 "$kdbx" | od -An -tx1 | tr -d ' \n')"
    [ "$MAGIC" = "03d9a29a" ] || continue
    BASE="$(basename "$kdbx" .kdbx)"
    HASH="$(sha256sum "$kdbx" | awk '{print $1}')"
    LAST="$BACKUP_DIR/.${BASE}.sha256"
    if [ -f "$LAST" ] && [ "$(cat "$LAST")" = "$HASH" ]; then continue; fi
    cp -p "$kdbx" "$BACKUP_DIR/${BASE}_${TIMESTAMP}.kdbx"
    chmod 400 "$BACKUP_DIR/${BASE}_${TIMESTAMP}.kdbx"
    echo "$HASH" > "$LAST"
    ls -1t "$BACKUP_DIR/${BASE}_"*.kdbx 2>/dev/null | tail -n +$((KEEP_COUNT + 1)) | xargs -r rm -f
done
BKP
chmod 700 "$INSTALL_DIR/backup_snapshots.sh"
(crontab -l 2>/dev/null | grep -v "vaultkeep-sync/backup_snapshots.sh" || true; echo "0 * * * * /opt/vaultkeep-sync/backup_snapshots.sh") | crontab -

echo ""
echo "=================================================================="
echo "  VaultKeep 零知识同步服务已部署完成！（请妥善记录以下连接参数）"
echo "=================================================================="
echo "同步模式   : $MODE"
echo "服务器地址 : $ACCESS_URL"
echo "文件名     : vault.kdbx"
echo "用户名     : $BASIC_USER"
echo "传输密码   : $BASIC_PASS"
if [ -n "$CERT_PIN" ]; then
echo "证书指纹   : $CERT_PIN"
echo ""
echo "提示：请在阿里云安全组仅放行 TCP ${PORT} 端口，并将上面的「证书指纹」填入 VaultKeep 客户端！"
else
echo ""
echo "提示：Tailscale 模式下无需在阿里云安全组放行任何公网端口，公网完全不可见！"
fi
echo "=================================================================="
