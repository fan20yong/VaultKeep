#!/usr/bin/env bash
# 宿主机隔离快照脚本：防止容器或同步凭据被攻破后恶意删除/覆盖 .kdbx 密码库
# 建议用宿主机 root 的 crontab 每小时执行一次：
#   0 * * * * /opt/vaultkeep-sync/backup_snapshots.sh
set -euo pipefail

SRC_DIR="${1:-/opt/vaultkeep-sync/data/vault}"
BACKUP_DIR="${2:-/var/backups/vaultkeep-snapshots}"
KEEP_COUNT=72   # 保留最近 72 份快照（每小时一次即保留 3 天，或按天留 2 个月）

mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

TIMESTAMP="$(date +%Y%m%d_%H%M%S)"
FOUND=0

for kdbx in "$SRC_DIR"/*.kdbx; do
    [ -e "$kdbx" ] || continue
    FOUND=1
    BASENAME="$(basename "$kdbx" .kdbx)"
    # 校验文件非空且开头符合 KDBX 魔数（03 d9 a2 9a）才允许备份，避免把勒索损坏文件覆盖掉好备份
    MAGIC="$(head -c 4 "$kdbx" | od -An -tx1 | tr -d ' \n')"
    if [ "$MAGIC" != "03d9a29a" ]; then
        echo "[WARN] Skip invalid KDBX magic ($MAGIC) for $kdbx" >&2
        continue
    fi

    HASH="$(sha256sum "$kdbx" | awk '{print $1}')"
    LAST_HASH_FILE="$BACKUP_DIR/.${BASENAME}.last_sha256"
    if [ -f "$LAST_HASH_FILE" ] && [ "$(cat "$LAST_HASH_FILE")" = "$HASH" ]; then
        # 内容未变化，无需重复落盘
        continue
    fi

    DEST="$BACKUP_DIR/${BASENAME}_${TIMESTAMP}.kdbx"
    cp -p "$kdbx" "$DEST"
    chmod 400 "$DEST"
    echo "$HASH" > "$LAST_HASH_FILE"
    echo "[OK] Snapshot saved: $DEST"

    # 清理超出保留数量的旧快照
    ls -1t "$BACKUP_DIR/${BASENAME}_"*.kdbx 2>/dev/null | tail -n +$((KEEP_COUNT + 1)) | xargs -r rm -f
done

if [ "$FOUND" -eq 0 ]; then
    echo "[INFO] No .kdbx files found in $SRC_DIR yet."
fi
