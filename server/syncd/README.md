# VaultKeep 方案 B 私人实时同步服务端（`vaultkeep-syncd`）运维速查

推荐部署在自有 Linux 服务器（2C2G 即可流畅运行）：

- **可执行程序**：`/usr/local/bin/vaultkeep-syncd`、`/usr/local/bin/vkadmin`
- **数据目录**：`/opt/vaultkeep-syncd/data`（SQLite WAL + 不可变内容寻址 `.kdbx` 密文 + 10 年期 ECDSA 自签名 TLS 1.3 证书）
- **隔离备份目录**：`/var/backups/vaultkeep-syncd`（每小时整点自动执行 `VACUUM INTO` 在线一致快照 + SHA-256 校验，保留 48 份）
- **运行权限与限额**：非 root 用户 `vaultsync`，systemd `MemoryHigh=192M / MemoryMax=256M`（实测常驻 RSS 仅约 `8.6 MiB`）
- **监听端口**：`0.0.0.0:18443`（HTTPS TLS 1.3 + WSS `/v1/events`）

## 常用管理命令（在服务器上执行）

```bash
# 查看运行状态与实时日志
systemctl status vaultkeep-syncd
journalctl -u vaultkeep-syncd -n 50 --no-pager

# 签发新的一次性配对码（默认 15 分钟有效；首台设备或丢失全部设备时使用）
/usr/local/bin/vkadmin invite \
  -data-dir /opt/vaultkeep-syncd/data \
  -public-url https://your-server.example.com:18443 \
  -device-hint "新设备" \
  -ttl 900
chown -R vaultsync:vaultsync /opt/vaultkeep-syncd

# 查看所有已授权设备（含 ADMIN / MEMBER 权限与 scope）
/usr/local/bin/vkadmin list-devices -data-dir /opt/vaultkeep-syncd/data

# 调整设备管理员权限（admin 或 member；不可降级最后一台活跃管理员）
su -s /bin/sh vaultsync -c '/usr/local/bin/vkadmin set-role -data-dir /opt/vaultkeep-syncd/data <deviceId> admin'

# 命令行紧急吊销设备（也可在任意已授权电脑/手机管理员客户端里一键吊销）
/usr/local/bin/vkadmin revoke-device -data-dir /opt/vaultkeep-syncd/data <deviceId>

# 手动立即执行一次一致性备份
/usr/local/bin/vkadmin backup -data-dir /opt/vaultkeep-syncd/data -dest /var/backups/vaultkeep-syncd -keep 48
```

## 可选：后续切到 Tailscale 零公网端口模式

如果后续在服务器、电脑、手机都装了 Tailscale，只需把 `/etc/systemd/system/vaultkeep-syncd.service` 里的 `-listen 0.0.0.0:18443` 和 `-public-url` 改为 Tailscale 内网 IP（如 `100.x.y.z:18443`），重启服务并在阿里云安全组关闭 `18443`，即可实现公网 0 端口暴露。
