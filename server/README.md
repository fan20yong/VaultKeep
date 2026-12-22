# VaultKeep 零知识同步服务端（阿里云 Ubuntu 22.04 / 2C2G）

服务端有两种**互斥**的部署形态，同一台机器、同一个端口只应运行其中一种。默认且推荐方案 B；传统 WebDAV 模式仅为兼容旧客户端而保留。

| | 方案 B（推荐，默认） | 传统 WebDAV 兼容模式 |
| --- | --- | --- |
| 实现 | `server/syncd`：Go 单二进制 + SQLite + WebSocket + TLS 1.3 | Caddy 内置 WebDAV 插件 + 静态 `.kdbx` 文件 |
| 客户端能力 | 实时推送、版本历史、每设备回执、设备吊销/清理、幂等提交 | 仅整文件上传/下载（WebDAV） |
| 数据位置 | `data/syncd.db` + `data/blobs/<sha256>.kdbx` | 单一 `vault.kdbx` 文件 |
| 运维入口 | `vaultkeep-syncd` + `vkadmin` CLI | Caddyfile / docker-compose.yml |
| 适用场景 | 新部署、需要多设备实时同步 | 已有旧客户端或只想要一个 WebDAV 网盘目录 |

---

## 方案 B（推荐）：`server/syncd` 私人实时同步服务

Go 编写，常驻内存约 10 MB，非 root 运行，systemd `MemoryMax` 限制在 160 MB，适合 2C2G 小机器。

### 组件

- `server/syncd/cmd/syncd`：HTTPS + WSS（`/v1/events`）服务主程序，默认监听 `0.0.0.0:18443`
- `server/syncd/cmd/vkadmin`：服务器本地管理 CLI（配对码、设备列表/吊销/删除、一致性备份）
- `server/syncd/internal/store`：SQLite（WAL）存储层，`migrations/001_private.sql` 建表
- `server/syncd/deploy/vaultkeep-syncd.service`：systemd 单元样例
- `server/syncd/Dockerfile.build`：构建镜像用（产物仍是上面的二进制）
- 详细运维速查见 `server/syncd/README.md`

### 部署步骤

```bash
# 1. 编译（在开发机或服务器上，需 Go 1.23+）
cd server/syncd
CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o vaultkeep-syncd ./cmd/syncd
CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o vkadmin ./cmd/vkadmin
sudo install -m 0755 vaultkeep-syncd vkadmin /usr/local/bin/

# 2. 初始化数据目录与 10 年期自签名 TLS 1.3 证书（打印证书 SHA-256 指纹）
sudo mkdir -p /opt/vaultkeep-syncd/data
sudo /usr/local/bin/vkadmin init \
  -data-dir /opt/vaultkeep-syncd/data \
  -cert-hosts your-server.example.com

# 3. 用 deploy/vaultkeep-syncd.service 启动常驻服务
sudo cp deploy/vaultkeep-syncd.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now vaultkeep-syncd
```

### 日常运维

```bash
# 首台设备配对（也可在丢失全部设备时使用；默认 15 分钟有效）
sudo vkadmin invite -data-dir /opt/vaultkeep-syncd/data \
  -public-url https://your-server.example.com:18443 -device-hint "新设备" -ttl 900

sudo vkadmin list-devices   -data-dir /opt/vaultkeep-syncd/data
sudo vkadmin revoke-device  -data-dir /opt/vaultkeep-syncd/data <deviceId>
sudo vkadmin delete-device  -data-dir /opt/vaultkeep-syncd/data <deviceId>
sudo vkadmin purge-revoked  -data-dir /opt/vaultkeep-syncd/data
sudo vkadmin backup -data-dir /opt/vaultkeep-syncd/data -dest /var/backups/vaultkeep-syncd -keep 48
```

备份使用 SQLite `VACUUM INTO` 在线一致性快照，并逐个校验内容寻址密文的 SHA-256，因此不会拷到写了一半的库文件。

### 批量清理已吊销设备（HTTP）

`DELETE /v1/devices?revoked=true` 需要具备 `manage` 权限的设备令牌，响应 `{"purged": N}`：

| 请求 | 清理范围 |
| --- | --- |
| `?revoked=true&ids=dev_a,dev_b` | 仅列出的、且已吊销的设备（自动 trim/去重，空列表返回 400） |
| `?revoked=true&vaultId=alpha` | 仅该库可见的已吊销设备，计数与 `/v1/vaults/alpha/status` 完全一致 |
| `?revoked=true` | 整个工作空间的已吊销设备 |

三种范围都不会删除 `revoked_at` 为空的活跃设备，也不会跨工作空间删除。

### 网络安全建议

- 自签名证书模式：阿里云安全组只放行 `TCP 18443`，客户端填入 `vkadmin init` 输出的 64 位证书 SHA-256 指纹锁定，防中间人。
- Tailscale 模式：服务只监听 Tailscale 内网 IP（`-listen 100.x.y.z:18443`，必要时加 `-no-tls` 走 WireGuard 加密），公网 0 端口暴露。

---

## 传统 WebDAV 兼容模式（Legacy，不推荐新部署）

仅当客户端只支持 WebDAV，或已有一套旧部署需要维护时使用。该模式**没有**实时推送、版本历史与设备级吊销。

### 方式一：`install_ubuntu22.sh`（单机二进制，免 Docker）

下载官方预编译的含 WebDAV 模块的 Caddy 单二进制，不会在 2G 机器上触发 Go 编译 OOM，并自动配置 systemd 内存上限（128 MB）、非 root 隔离用户与每小时快照。

将 `install_ubuntu22.sh` 上传到服务器后执行：

```bash
# 模式 A：Tailscale 私网（公网 0 端口暴露，免备案）
sudo SYNC_MODE=tailscale SYNC_PORT=18443 ./install_ubuntu22.sh

# 模式 B：自签名 HTTPS + 客户端证书指纹锁定（免域名）
sudo SYNC_MODE=selfsigned SERVER_IP=your-server.example.com SYNC_PORT=18443 ./install_ubuntu22.sh
```

脚本会打印访问地址、WebDAV 用户名/密码，以及（自签名模式下）证书指纹，填入客户端即可。

### 方式二：Docker Compose（有已备案域名时）

已在服务器上安装 Docker 且已有域名解析到本机时，使用同目录的 `docker-compose.yml` + `Caddyfile`：

```bash
export VAULT_DOMAIN=vault.example.com
export VAULT_SECRET_PATH="/v_$(openssl rand -hex 16)"
export VAULT_BASIC_USER="vk_$(openssl rand -hex 4)"
export VAULT_BASIC_PASS_HASH="$(docker run --rm caddy:2 caddy hash-password --plaintext '你的强密码')"
docker compose up -d --build
```

2G 机器剩余内存约 800 MB，若本机 `docker compose build` 建议先开启 2G Swap。

> 注意：WebDAV 模式与方案 B 默认都占用 `18443`。从旧模式切换到方案 B 前，先 `systemctl disable --now vaultkeep-sync`（或 `docker compose down`），避免端口冲突；两者的数据目录互不兼容，**不要**让两个服务指向同一目录。

---

## 两种模式共有的安全习惯

1. **密钥文件（`.keyx`）物理分离**：创建密码库时一键生成密钥文件，只通过数据线或局域网拷贝到手机和电脑，**绝不上传服务器**。即使整机沦陷，攻击者也无法解密。
2. **定期校验隔离快照**：两种模式都会先校验 KDBX 文件头魔数（`03d9a29a`）再落盘备份，损坏文件不会覆盖历史快照。
