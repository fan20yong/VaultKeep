package store

import (
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	_ "embed"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

//go:embed migrations/001_private.sql
var initialMigrationSQL string

const (
	DefaultWorkspaceID = "ws_personal"
	DefaultPrincipalID = "pr_owner"
)

var (
	ErrUnauthorized         = errors.New("unauthorized or revoked device")
	ErrInviteInvalid        = errors.New("invite invalid, expired, or already consumed")
	ErrNotFound             = errors.New("vault or version not found")
	ErrPreconditionRequired = errors.New("precondition header (If-Match or If-None-Match) required")
	ErrPreconditionFailed   = errors.New("precondition failed: remote version changed")
	ErrIdempotencyConflict  = errors.New("idempotency key reused with different content")
	ErrLastAdmin            = errors.New("cannot demote the last active admin device")
	ErrDeviceRevoked        = errors.New("cannot modify role of a revoked device")
)

type Store struct {
	db *sql.DB
}

type Device struct {
	ID             string `json:"deviceId"`
	WorkspaceID    string `json:"workspaceId"`
	PrincipalID    string `json:"principalId"`
	Name           string `json:"name"`
	Platform       string `json:"platform"`
	Scope          string `json:"scope,omitempty"`
	AllowedVaultID string `json:"allowedVaultId,omitempty"`
	IsAdmin        bool   `json:"isAdmin"`
	CreatedAt      int64  `json:"createdAt"`
	LastSeenAt     int64  `json:"lastSeenAt"`
	RevokedAt      *int64 `json:"revokedAt,omitempty"`
	IsCurrent      bool   `json:"isCurrent,omitempty"`
}

func (d Device) CanManage() bool {
	for _, tok := range strings.Split(d.Scope, ",") {
		if strings.TrimSpace(tok) == "manage" {
			return true
		}
	}
	return false
}

func (d Device) CanAccessVault(vaultID string) bool {
	if strings.TrimSpace(d.AllowedVaultID) == "" {
		return true
	}
	return sanitizeVaultID(vaultID) == sanitizeVaultID(d.AllowedVaultID)
}

func parseAllowedVaultFromScope(scope string) string {
	for _, tok := range strings.Split(scope, ",") {
		t := strings.TrimSpace(tok)
		if strings.HasPrefix(t, "vault:") {
			return sanitizeVaultID(strings.TrimPrefix(t, "vault:"))
		}
	}
	return ""
}

type VaultRecord struct {
	WorkspaceID    string `json:"workspaceId"`
	VaultID        string `json:"vaultId"`
	CurrentVersion int64  `json:"currentVersion"`
	CurrentETag    string `json:"etag"`
	CurrentSHA256  string `json:"cipherSha256"`
	CurrentSize    int64  `json:"sizeBytes"`
	UpdatedAt      int64  `json:"updatedAt"`
}

type VersionRecord struct {
	WorkspaceID string `json:"workspaceId"`
	VaultID     string `json:"vaultId"`
	Version     int64  `json:"version"`
	ETag        string `json:"etag"`
	BlobSHA256  string `json:"cipherSha256"`
	SizeBytes   int64  `json:"sizeBytes"`
	DeviceID    string `json:"deviceId"`
	CreatedAt   int64  `json:"createdAt"`
}

type CommitRequest struct {
	Device         Device
	VaultID        string
	BlobSHA256     string
	SizeBytes      int64
	IfMatch        string
	IfNoneMatch    string
	IdempotencyKey string
}

type CommitResult struct {
	StatusCode  int
	Version     int64
	ETag        string
	BlobSHA256  string
	SizeBytes   int64
	UpdatedAt   int64
	Replayed    bool
	CachedReply []byte
}

type InviteResult struct {
	InviteCode  string `json:"inviteCode"`
	ExpiresAt   int64  `json:"expiresAt"`
	VaultID     string `json:"vaultId,omitempty"`
	GrantManage bool   `json:"grantManage"`
}

type DeviceSyncStatus struct {
	DeviceID     string `json:"deviceId"`
	Name         string `json:"name"`
	Platform     string `json:"platform"`
	IsCurrent    bool   `json:"isCurrent"`
	RevokedAt    *int64 `json:"revokedAt,omitempty"`
	LastSeenAt   int64  `json:"lastSeenAt"`
	AckedVersion int64  `json:"ackedVersion"`
	AckedETag    string `json:"ackedEtag"`
	AckedAt      int64  `json:"ackedAt"`
}

type VersionHistoryItem struct {
	Version    int64  `json:"version"`
	ETag       string `json:"etag"`
	SizeBytes  int64  `json:"sizeBytes"`
	DeviceID   string `json:"deviceId"`
	DeviceName string `json:"deviceName"`
	CreatedAt  int64  `json:"createdAt"`
}

type VaultSyncStatus struct {
	VaultID           string               `json:"vaultId"`
	CurrentVersion    int64                `json:"currentVersion"`
	CurrentETag       string               `json:"etag"`
	UpdatedAt         int64                `json:"updatedAt"`
	ActiveConnections int                  `json:"activeConnections"`
	Devices           []DeviceSyncStatus   `json:"devices"`
	RecentVersions    []VersionHistoryItem `json:"recentVersions"`
}

func Open(dbPath string) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(dbPath), 0o700); err != nil {
		return nil, fmt.Errorf("create db dir: %w", err)
	}
	// WAL 模式 + 严格控制 SQLite 页缓存为 ~4MB，极度省内存
	dsn := fmt.Sprintf("file:%s?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=foreign_keys(ON)&_pragma=synchronous(NORMAL)&_pragma=cache_size(-4000)", dbPath)
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1) // SQLite 单写连接避免 SQLITE_BUSY 锁抖动
	db.SetMaxIdleConns(1)

	if _, err := db.Exec(initialMigrationSQL); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("run migrations: %w", err)
	}

	s := &Store{db: db}
	if err := s.ensureColumnMigrations(); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("run column migrations: %w", err)
	}
	if err := s.ensureDefaults(); err != nil {
		_ = db.Close()
		return nil, err
	}
	return s, nil
}

func (s *Store) ensureColumnMigrations() error {
	rows, err := s.db.Query(`PRAGMA table_info(pairings)`)
	if err != nil {
		return err
	}
	hasGrantManage := false
	for rows.Next() {
		var cid int
		var name, colType string
		var notNull int
		var dflt sql.NullString
		var pk int
		if err := rows.Scan(&cid, &name, &colType, &notNull, &dflt, &pk); err != nil {
			_ = rows.Close()
			return err
		}
		if name == "grant_manage" {
			hasGrantManage = true
		}
	}
	if err := rows.Close(); err != nil {
		return err
	}
	if !hasGrantManage {
		if _, err := s.db.Exec(`ALTER TABLE pairings ADD COLUMN grant_manage INTEGER NOT NULL DEFAULT 0`); err != nil {
			return err
		}
	}
	return nil
}

func (s *Store) Close() error {
	return s.db.Close()
}

func (s *Store) ensureDefaults() error {
	now := time.Now().UnixMilli()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	var serverID string
	err = tx.QueryRow(`SELECT value FROM server_meta WHERE key = 'server_id'`).Scan(&serverID)
	if errors.Is(err, sql.ErrNoRows) {
		serverID = "vk_srv_" + randomHex(8)
		if _, err := tx.Exec(`INSERT INTO server_meta(key, value) VALUES ('server_id', ?)`, serverID); err != nil {
			return err
		}
	} else if err != nil {
		return err
	}

	if _, err := tx.Exec(`INSERT OR IGNORE INTO server_meta(key, value) VALUES ('display_name', 'VaultKeep 私人实时同步服')`); err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT OR IGNORE INTO workspaces(id, name, created_at) VALUES (?, '个人空间', ?)`, DefaultWorkspaceID, now); err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT OR IGNORE INTO principals(id, workspace_id, role, created_at) VALUES (?, ?, 'owner', ?)`, DefaultPrincipalID, DefaultWorkspaceID, now); err != nil {
		return err
	}

	return tx.Commit()
}

func (s *Store) GetServerMeta() (serverID, displayName string, err error) {
	if err = s.db.QueryRow(`SELECT value FROM server_meta WHERE key = 'server_id'`).Scan(&serverID); err != nil {
		return "", "", err
	}
	if err = s.db.QueryRow(`SELECT value FROM server_meta WHERE key = 'display_name'`).Scan(&displayName); err != nil {
		displayName = "VaultKeep 私人实时同步服"
		err = nil
	}
	return serverID, displayName, nil
}

func (s *Store) CreateInvite(workspaceID, createdByDevice, deviceHint, vaultIDHint string, ttlSeconds int64) (InviteResult, error) {
	return s.CreateInviteWithRole(workspaceID, createdByDevice, deviceHint, vaultIDHint, ttlSeconds, false)
}

func (s *Store) CreateInviteWithRole(workspaceID, createdByDevice, deviceHint, vaultIDHint string, ttlSeconds int64, grantManage bool) (InviteResult, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	if ttlSeconds < 60 {
		ttlSeconds = 60
	}
	if ttlSeconds > 3600 {
		ttlSeconds = 3600
	}
	rawCode := "VKI-" + strings.ToUpper(randomHex(10))
	inviteHash := sha256Hex([]byte(rawCode))
	expiresAt := time.Now().Add(time.Duration(ttlSeconds) * time.Second).UnixMilli()
	grantInt := 0
	if grantManage {
		grantInt = 1
	}

	_, err := s.db.Exec(
		`INSERT INTO pairings(invite_hash, workspace_id, created_by_device, device_hint, vault_id_hint, grant_manage, expires_at)
		 VALUES (?, ?, ?, ?, ?, ?, ?)`,
		inviteHash, workspaceID, createdByDevice, strings.TrimSpace(deviceHint), strings.TrimSpace(vaultIDHint), grantInt, expiresAt,
	)
	if err != nil {
		return InviteResult{}, err
	}
	return InviteResult{
		InviteCode:  rawCode,
		ExpiresAt:   expiresAt,
		VaultID:     strings.TrimSpace(vaultIDHint),
		GrantManage: grantManage,
	}, nil
}

func (s *Store) RedeemInvite(inviteCode, deviceName, platform string) (Device, string, string, error) {
	cleanCode := strings.TrimSpace(inviteCode)
	if cleanCode == "" {
		return Device{}, "", "", ErrInviteInvalid
	}
	inviteHash := sha256Hex([]byte(cleanCode))
	now := time.Now().UnixMilli()

	tx, err := s.db.Begin()
	if err != nil {
		return Device{}, "", "", err
	}
	defer tx.Rollback()

	var workspaceID, createdBy, deviceHint, vaultHint string
	var grantManageInt int
	var expiresAt int64
	var consumedAt sql.NullInt64
	err = tx.QueryRow(
		`SELECT workspace_id, created_by_device, device_hint, vault_id_hint, grant_manage, expires_at, consumed_at
		 FROM pairings WHERE invite_hash = ?`,
		inviteHash,
	).Scan(&workspaceID, &createdBy, &deviceHint, &vaultHint, &grantManageInt, &expiresAt, &consumedAt)
	if errors.Is(err, sql.ErrNoRows) || consumedAt.Valid || now > expiresAt {
		return Device{}, "", "", ErrInviteInvalid
	}
	if err != nil {
		return Device{}, "", "", err
	}

	var activeCount int
	_ = tx.QueryRow(
		`SELECT COUNT(*) FROM devices WHERE workspace_id = ? AND revoked_at IS NULL`,
		workspaceID,
	).Scan(&activeCount)

	name := strings.TrimSpace(deviceName)
	if name == "" {
		name = deviceHint
	}
	if name == "" {
		name = "VaultKeep 设备"
	}
	plat := strings.TrimSpace(platform)
	if plat == "" {
		plat = "unknown"
	}

	deviceID := "dev_" + randomHex(8)
	rawToken := "vkt_" + randomHex(32)
	tokenHash := sha256Hex([]byte(rawToken))

	if _, err := tx.Exec(
		`INSERT INTO devices(id, workspace_id, principal_id, name, platform, token_hash, created_at, last_seen_at)
		 VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
		deviceID, workspaceID, DefaultPrincipalID, name, plat, tokenHash, now, now,
	); err != nil {
		return Device{}, "", "", err
	}

	// 首台设备、显式勾选授予管理员权限的配对码、或由服务端 CLI（cli/bootstrap/vkadmin）引导配对的设备授予管理员权限；
	// 其余由管理员签发的普通同步设备默认仅获读写权并约束在目标库范围。
	isAdminBootstrap := activeCount == 0 || grantManageInt != 0 || createdBy == "cli" || createdBy == "bootstrap" || createdBy == "vkadmin"
	grantScope := "read,write"
	if isAdminBootstrap {
		grantScope = "read,write,manage"
	} else if strings.TrimSpace(vaultHint) != "" {
		grantScope = "read,write,vault:" + sanitizeVaultID(vaultHint)
	}

	if _, err := tx.Exec(
		`INSERT INTO grants(device_id, workspace_id, scope, created_at) VALUES (?, ?, ?, ?)`,
		deviceID, workspaceID, grantScope, now,
	); err != nil {
		return Device{}, "", "", err
	}

	res, err := tx.Exec(
		`UPDATE pairings SET consumed_at = ?, consumed_by_device = ?
		 WHERE invite_hash = ? AND consumed_at IS NULL`,
		now, deviceID, inviteHash,
	)
	if err != nil {
		return Device{}, "", "", err
	}
	affected, _ := res.RowsAffected()
	if affected != 1 {
		return Device{}, "", "", ErrInviteInvalid
	}

	if err := tx.Commit(); err != nil {
		return Device{}, "", "", err
	}

	dev := Device{
		ID:             deviceID,
		WorkspaceID:    workspaceID,
		PrincipalID:    DefaultPrincipalID,
		Name:           name,
		Platform:       plat,
		Scope:          grantScope,
		AllowedVaultID: parseAllowedVaultFromScope(grantScope),
		IsAdmin:        isAdminBootstrap,
		CreatedAt:      now,
		LastSeenAt:     now,
		IsCurrent:      true,
	}
	return dev, rawToken, vaultHint, nil
}

func (s *Store) AuthenticateDevice(rawToken string) (Device, error) {
	token := strings.TrimSpace(rawToken)
	if token == "" {
		return Device{}, ErrUnauthorized
	}
	tokenHash := sha256Hex([]byte(token))

	var dev Device
	var revokedAt sql.NullInt64
	var scope sql.NullString
	err := s.db.QueryRow(
		`SELECT d.id, d.workspace_id, d.principal_id, d.name, d.platform, d.created_at, d.last_seen_at, d.revoked_at,
		        COALESCE(g.scope, 'read,write')
		 FROM devices d
		 LEFT JOIN grants g ON g.device_id = d.id AND g.workspace_id = d.workspace_id
		 WHERE d.token_hash = ?`,
		tokenHash,
	).Scan(&dev.ID, &dev.WorkspaceID, &dev.PrincipalID, &dev.Name, &dev.Platform, &dev.CreatedAt, &dev.LastSeenAt, &revokedAt, &scope)
	if errors.Is(err, sql.ErrNoRows) || revokedAt.Valid {
		return Device{}, ErrUnauthorized
	}
	if err != nil {
		return Device{}, err
	}
	dev.Scope = scope.String
	dev.AllowedVaultID = parseAllowedVaultFromScope(dev.Scope)
	dev.IsAdmin = dev.CanManage()

	now := time.Now().UnixMilli()
	if now-dev.LastSeenAt > 30_000 {
		_, _ = s.db.Exec(`UPDATE devices SET last_seen_at = ? WHERE id = ?`, now, dev.ID)
		dev.LastSeenAt = now
	}
	return dev, nil
}

func (s *Store) ListDevices(workspaceID, currentDeviceID string) ([]Device, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	rows, err := s.db.Query(
		`SELECT d.id, d.workspace_id, d.principal_id, d.name, d.platform, d.created_at, d.last_seen_at, d.revoked_at,
		        COALESCE(g.scope, 'read,write')
		 FROM devices d
		 LEFT JOIN grants g ON g.device_id = d.id AND g.workspace_id = d.workspace_id
		 WHERE d.workspace_id = ? ORDER BY d.created_at DESC`,
		workspaceID,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	list := make([]Device, 0)
	for rows.Next() {
		var d Device
		var rev sql.NullInt64
		var scope sql.NullString
		if err := rows.Scan(&d.ID, &d.WorkspaceID, &d.PrincipalID, &d.Name, &d.Platform, &d.CreatedAt, &d.LastSeenAt, &rev, &scope); err != nil {
			return nil, err
		}
		if rev.Valid {
			v := rev.Int64
			d.RevokedAt = &v
		}
		d.Scope = scope.String
		d.AllowedVaultID = parseAllowedVaultFromScope(d.Scope)
		d.IsAdmin = d.CanManage()
		d.IsCurrent = d.ID == currentDeviceID
		list = append(list, d)
	}
	return list, rows.Err()
}

// SetDeviceManageRole 在单事务内调整指定活跃设备的管理员权限（保护规则：不允许降级最后一台活跃管理员，且不可修改已吊销设备）。
func (s *Store) SetDeviceManageRole(workspaceID, targetDeviceID string, canManage bool) (Device, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	tx, err := s.db.Begin()
	if err != nil {
		return Device{}, err
	}
	defer tx.Rollback()

	var d Device
	var rev sql.NullInt64
	var currentScope sql.NullString
	err = tx.QueryRow(
		`SELECT d.id, d.workspace_id, d.principal_id, d.name, d.platform, d.created_at, d.last_seen_at, d.revoked_at,
		        COALESCE(g.scope, 'read,write')
		 FROM devices d
		 LEFT JOIN grants g ON g.device_id = d.id AND g.workspace_id = d.workspace_id
		 WHERE d.workspace_id = ? AND d.id = ?`,
		workspaceID, targetDeviceID,
	).Scan(&d.ID, &d.WorkspaceID, &d.PrincipalID, &d.Name, &d.Platform, &d.CreatedAt, &d.LastSeenAt, &rev, &currentScope)
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, ErrNotFound
	}
	if err != nil {
		return Device{}, err
	}
	if rev.Valid {
		return Device{}, ErrDeviceRevoked
	}

	if !canManage {
		rows, err := tx.Query(
			`SELECT d.id, COALESCE(g.scope, 'read,write')
			 FROM devices d
			 LEFT JOIN grants g ON g.device_id = d.id AND g.workspace_id = d.workspace_id
			 WHERE d.workspace_id = ? AND d.revoked_at IS NULL AND d.id != ?`,
			workspaceID, targetDeviceID,
		)
		if err != nil {
			return Device{}, err
		}
		otherAdmins := 0
		for rows.Next() {
			var otherID, otherScope string
			if err := rows.Scan(&otherID, &otherScope); err != nil {
				_ = rows.Close()
				return Device{}, err
			}
			if (Device{Scope: otherScope}).CanManage() {
				otherAdmins++
			}
		}
		if err := rows.Close(); err != nil {
			return Device{}, err
		}
		if otherAdmins == 0 {
			return Device{}, ErrLastAdmin
		}
	}

	nextScope := "read,write"
	if canManage {
		nextScope = "read,write,manage"
	} else if allowed := parseAllowedVaultFromScope(currentScope.String); allowed != "" {
		nextScope = "read,write,vault:" + allowed
	}

	now := time.Now().UnixMilli()
	if _, err := tx.Exec(
		`INSERT INTO grants(device_id, workspace_id, scope, created_at) VALUES (?, ?, ?, ?)
		 ON CONFLICT(device_id, workspace_id) DO UPDATE SET scope = excluded.scope`,
		targetDeviceID, workspaceID, nextScope, now,
	); err != nil {
		return Device{}, err
	}

	if err := tx.Commit(); err != nil {
		return Device{}, err
	}

	d.Scope = nextScope
	d.AllowedVaultID = parseAllowedVaultFromScope(nextScope)
	d.IsAdmin = d.CanManage()
	return d, nil
}

func (s *Store) RevokeDevice(workspaceID, targetDeviceID string) (bool, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	now := time.Now().UnixMilli()
	res, err := s.db.Exec(
		`UPDATE devices SET revoked_at = ? WHERE workspace_id = ? AND id = ? AND revoked_at IS NULL`,
		now, workspaceID, targetDeviceID,
	)
	if err != nil {
		return false, err
	}
	n, _ := res.RowsAffected()
	return n > 0, nil
}

// RenameDevice 更新设备显示名称（用于多设备列表中区分家用/办公/手机等终端）。
func (s *Store) RenameDevice(workspaceID, targetDeviceID, newName string) (bool, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	clean := strings.TrimSpace(newName)
	if clean == "" {
		return false, fmt.Errorf("device name cannot be empty")
	}
	runes := []rune(clean)
	if len(runes) > 64 {
		clean = string(runes[:64])
	}
	res, err := s.db.Exec(
		`UPDATE devices SET name = ? WHERE workspace_id = ? AND id = ?`,
		clean, workspaceID, targetDeviceID,
	)
	if err != nil {
		return false, err
	}
	n, _ := res.RowsAffected()
	return n > 0, nil
}

// PurgeDevice 在单事务内彻底删除指定设备及其关联授权、版本回执与幂等记录（保留 versions 历史版本轨迹）。
func (s *Store) PurgeDevice(workspaceID, targetDeviceID string) (bool, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	tx, err := s.db.Begin()
	if err != nil {
		return false, err
	}
	defer tx.Rollback()

	var exists int
	if err := tx.QueryRow(
		`SELECT COUNT(*) FROM devices WHERE workspace_id = ? AND id = ?`,
		workspaceID, targetDeviceID,
	).Scan(&exists); err != nil {
		return false, err
	}
	if exists == 0 {
		return false, nil
	}

	if _, err := tx.Exec(`DELETE FROM grants WHERE workspace_id = ? AND device_id = ?`, workspaceID, targetDeviceID); err != nil {
		return false, err
	}
	if _, err := tx.Exec(`DELETE FROM device_vault_acks WHERE workspace_id = ? AND device_id = ?`, workspaceID, targetDeviceID); err != nil {
		return false, err
	}
	if _, err := tx.Exec(`DELETE FROM receipts WHERE device_id = ?`, targetDeviceID); err != nil {
		return false, err
	}
	res, err := tx.Exec(`DELETE FROM devices WHERE workspace_id = ? AND id = ?`, workspaceID, targetDeviceID)
	if err != nil {
		return false, err
	}
	n, _ := res.RowsAffected()
	if err := tx.Commit(); err != nil {
		return false, err
	}
	return n > 0, nil
}

// PurgeRevokedDevices 一次性清理指定工作空间内所有已吊销设备的记录（不影响任何活跃设备与版本历史）。
func (s *Store) PurgeRevokedDevices(workspaceID string) (int64, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	if _, err := tx.Exec(
		`DELETE FROM grants WHERE workspace_id = ? AND device_id IN (SELECT id FROM devices WHERE workspace_id = ? AND revoked_at IS NOT NULL)`,
		workspaceID, workspaceID,
	); err != nil {
		return 0, err
	}
	if _, err := tx.Exec(
		`DELETE FROM device_vault_acks WHERE workspace_id = ? AND device_id IN (SELECT id FROM devices WHERE workspace_id = ? AND revoked_at IS NOT NULL)`,
		workspaceID, workspaceID,
	); err != nil {
		return 0, err
	}
	if _, err := tx.Exec(
		`DELETE FROM receipts WHERE device_id IN (SELECT id FROM devices WHERE workspace_id = ? AND revoked_at IS NOT NULL)`,
		workspaceID,
	); err != nil {
		return 0, err
	}
	res, err := tx.Exec(
		`DELETE FROM devices WHERE workspace_id = ? AND revoked_at IS NOT NULL`,
		workspaceID,
	)
	if err != nil {
		return 0, err
	}
	n, _ := res.RowsAffected()
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return n, nil
}

// PurgeRevokedDevicesByIDs 只清理 workspaceID 内、且 ID 明确出现在 deviceIDs 中的已吊销设备。
// 活跃设备（revoked_at 为空或 0）、其他工作空间的设备、以及未被列出的已吊销设备都保持原样。
func (s *Store) PurgeRevokedDevicesByIDs(workspaceID string, deviceIDs []string) (int64, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	ids := sanitizeDeviceIDs(deviceIDs)
	if len(ids) == 0 {
		return 0, nil
	}

	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	n, err := purgeRevokedDeviceIDsTx(tx, workspaceID, ids)
	if err != nil {
		return 0, err
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return n, nil
}

// PurgeRevokedDevicesForVault 只清理 workspaceID 内、归属于 vaultID 的已吊销设备。
// 设备归属判定复用 GetVaultSyncStatus 的可见性规则（allowedVault 为空表示不限库），
// 因此 /v1/vaults/{id}/status 里统计到的已吊销设备数与本函数的清理数严格一致。
func (s *Store) PurgeRevokedDevicesForVault(workspaceID, vaultID string) (int64, error) {
	if workspaceID == "" {
		workspaceID = DefaultWorkspaceID
	}
	cleanVaultID := sanitizeVaultID(vaultID)

	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	// 必须在删除 grants 之前读取 scope，否则将失去设备与库的归属信息。
	rows, err := tx.Query(
		`SELECT d.id, COALESCE(g.scope, 'read,write')
		 FROM devices d
		 LEFT JOIN grants g ON g.device_id = d.id AND g.workspace_id = d.workspace_id
		 WHERE d.workspace_id = ? AND d.revoked_at IS NOT NULL
		 ORDER BY d.created_at DESC`,
		workspaceID,
	)
	if err != nil {
		return 0, err
	}
	ids := make([]string, 0)
	for rows.Next() {
		var deviceID, scope string
		if err := rows.Scan(&deviceID, &scope); err != nil {
			_ = rows.Close()
			return 0, err
		}
		if allowed := parseAllowedVaultFromScope(scope); allowed != "" && allowed != cleanVaultID {
			continue
		}
		ids = append(ids, deviceID)
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return 0, err
	}
	if err := rows.Close(); err != nil {
		return 0, err
	}
	ids = sanitizeDeviceIDs(ids)
	if len(ids) == 0 {
		if err := tx.Commit(); err != nil {
			return 0, err
		}
		return 0, nil
	}

	n, err := purgeRevokedDeviceIDsTx(tx, workspaceID, ids)
	if err != nil {
		return 0, err
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return n, nil
}

// purgeRevokedDeviceIDsTx 在已有事务内删除给定设备 ID 的关联授权、库回执、幂等记录与设备行，
// 且再次以 workspace_id + revoked_at > 0 收紧范围，绝不误删活跃设备或跨库设备。
func purgeRevokedDeviceIDsTx(tx *sql.Tx, workspaceID string, ids []string) (int64, error) {
	in := sqlPlaceholders(len(ids))
	target := fmt.Sprintf(
		`SELECT d.id FROM devices d WHERE d.workspace_id = ? AND d.revoked_at IS NOT NULL AND d.id IN (%s)`,
		in,
	)
	idsArgs := make([]any, 0, len(ids)+1)
	idsArgs = append(idsArgs, workspaceID)
	for _, id := range ids {
		idsArgs = append(idsArgs, id)
	}
	scopedArgs := append([]any{workspaceID}, idsArgs...)

	if _, err := tx.Exec(
		`DELETE FROM grants WHERE workspace_id = ? AND device_id IN (`+target+`)`,
		scopedArgs...,
	); err != nil {
		return 0, err
	}
	if _, err := tx.Exec(
		`DELETE FROM device_vault_acks WHERE workspace_id = ? AND device_id IN (`+target+`)`,
		scopedArgs...,
	); err != nil {
		return 0, err
	}
	if _, err := tx.Exec(
		`DELETE FROM receipts WHERE device_id IN (`+target+`)`,
		idsArgs...,
	); err != nil {
		return 0, err
	}
	res, err := tx.Exec(
		`DELETE FROM devices WHERE workspace_id = ? AND revoked_at IS NOT NULL AND id IN (`+in+`)`,
		idsArgs...,
	)
	if err != nil {
		return 0, err
	}
	n, _ := res.RowsAffected()
	return n, nil
}

// sanitizeDeviceIDs 去除每项首尾空白、丢弃空串并按首次出现顺序去重。
func sanitizeDeviceIDs(deviceIDs []string) []string {
	seen := make(map[string]struct{}, len(deviceIDs))
	out := make([]string, 0, len(deviceIDs))
	for _, raw := range deviceIDs {
		id := strings.TrimSpace(raw)
		if id == "" {
			continue
		}
		if _, dup := seen[id]; dup {
			continue
		}
		seen[id] = struct{}{}
		out = append(out, id)
	}
	return out
}

func sqlPlaceholders(n int) string {
	if n <= 0 {
		return ""
	}
	return strings.TrimSuffix(strings.Repeat("?,", n), ",")
}

func (s *Store) ListVaults(workspaceID string) ([]VaultRecord, error) {
	rows, err := s.db.Query(
		`SELECT workspace_id, vault_id, current_version, current_etag, current_sha256, current_size, updated_at
		 FROM vaults WHERE workspace_id = ? AND deleted_at IS NULL ORDER BY updated_at DESC`,
		workspaceID,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	list := make([]VaultRecord, 0)
	for rows.Next() {
		var v VaultRecord
		if err := rows.Scan(&v.WorkspaceID, &v.VaultID, &v.CurrentVersion, &v.CurrentETag, &v.CurrentSHA256, &v.CurrentSize, &v.UpdatedAt); err != nil {
			return nil, err
		}
		list = append(list, v)
	}
	return list, rows.Err()
}

func (s *Store) EnsureVault(workspaceID, vaultID string) (VaultRecord, error) {
	cleanID := sanitizeVaultID(vaultID)
	now := time.Now().UnixMilli()
	_, err := s.db.Exec(
		`INSERT OR IGNORE INTO vaults(workspace_id, vault_id, current_version, current_etag, current_sha256, current_size, updated_at)
		 VALUES (?, ?, 0, '', '', 0, ?)`,
		workspaceID, cleanID, now,
	)
	if err != nil {
		return VaultRecord{}, err
	}
	return s.GetVault(workspaceID, cleanID)
}

func (s *Store) GetVault(workspaceID, vaultID string) (VaultRecord, error) {
	var v VaultRecord
	err := s.db.QueryRow(
		`SELECT workspace_id, vault_id, current_version, current_etag, current_sha256, current_size, updated_at
		 FROM vaults WHERE workspace_id = ? AND vault_id = ? AND deleted_at IS NULL`,
		workspaceID, vaultID,
	).Scan(&v.WorkspaceID, &v.VaultID, &v.CurrentVersion, &v.CurrentETag, &v.CurrentSHA256, &v.CurrentSize, &v.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return VaultRecord{}, ErrNotFound
	}
	return v, err
}

func (s *Store) GetVersion(workspaceID, vaultID string, version int64) (VersionRecord, error) {
	var rec VersionRecord
	err := s.db.QueryRow(
		`SELECT workspace_id, vault_id, version, etag, blob_sha256, size_bytes, device_id, created_at
		 FROM versions WHERE workspace_id = ? AND vault_id = ? AND version = ?`,
		workspaceID, vaultID, version,
	).Scan(&rec.WorkspaceID, &rec.VaultID, &rec.Version, &rec.ETag, &rec.BlobSHA256, &rec.SizeBytes, &rec.DeviceID, &rec.CreatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return VersionRecord{}, ErrNotFound
	}
	return rec, err
}

func (s *Store) CommitVaultVersion(req CommitRequest, buildReply func(status int, version int64, etag string, updatedAt int64) []byte) (CommitResult, error) {
	cleanVaultID := sanitizeVaultID(req.VaultID)
	now := time.Now().UnixMilli()

	tx, err := s.db.Begin()
	if err != nil {
		return CommitResult{}, err
	}
	defer tx.Rollback()

	// 1. 事务内复核设备未被吊销
	var revoked sql.NullInt64
	if err := tx.QueryRow(`SELECT revoked_at FROM devices WHERE id = ?`, req.Device.ID).Scan(&revoked); err != nil || revoked.Valid {
		return CommitResult{}, ErrUnauthorized
	}

	// 2. 幂等键检查：同一 Key+相同内容直接返回缓存回执；同一 Key+不同内容返 409
	idemKey := strings.TrimSpace(req.IdempotencyKey)
	if idemKey != "" {
		var prevHash, prevResp string
		var prevStatus int
		err := tx.QueryRow(
			`SELECT request_sha256, status_code, response_json FROM receipts
			 WHERE device_id = ? AND vault_id = ? AND idempotency_key = ?`,
			req.Device.ID, cleanVaultID, idemKey,
		).Scan(&prevHash, &prevStatus, &prevResp)
		if err == nil {
			if prevHash != req.BlobSHA256 {
				return CommitResult{}, ErrIdempotencyConflict
			}
			return CommitResult{
				StatusCode:  prevStatus,
				Replayed:    true,
				CachedReply: []byte(prevResp),
			}, nil
		} else if !errors.Is(err, sql.ErrNoRows) {
			return CommitResult{}, err
		}
	}

	// 3. 确保库记录存在并读取当前版本
	if _, err := tx.Exec(
		`INSERT OR IGNORE INTO vaults(workspace_id, vault_id, current_version, current_etag, current_sha256, current_size, updated_at)
		 VALUES (?, ?, 0, '', '', 0, ?)`,
		req.Device.WorkspaceID, cleanVaultID, now,
	); err != nil {
		return CommitResult{}, err
	}

	var curVer int64
	var curETag string
	if err := tx.QueryRow(
		`SELECT current_version, current_etag FROM vaults WHERE workspace_id = ? AND vault_id = ?`,
		req.Device.WorkspaceID, cleanVaultID,
	).Scan(&curVer, &curETag); err != nil {
		return CommitResult{}, err
	}

	// 4. 严格 RFC 9110 条件请求校验（绝不允许无条件覆盖）
	ifMatch := normalizeETag(req.IfMatch)
	ifNoneMatch := strings.TrimSpace(req.IfNoneMatch)
	if ifMatch == "" && ifNoneMatch == "" {
		return CommitResult{}, ErrPreconditionRequired
	}

	if curVer == 0 {
		if ifNoneMatch != "*" {
			return CommitResult{}, ErrPreconditionFailed
		}
	} else {
		if ifNoneMatch == "*" {
			return CommitResult{}, ErrPreconditionFailed
		}
		if ifMatch == "" || ifMatch != normalizeETag(curETag) {
			return CommitResult{}, ErrPreconditionFailed
		}
	}

	newVer := curVer + 1
	shortHash := req.BlobSHA256
	if len(shortHash) > 12 {
		shortHash = shortHash[:12]
	}
	newETag := fmt.Sprintf(`"v%d-%s"`, newVer, shortHash)
	statusCode := 200
	if newVer == 1 {
		statusCode = 201
	}

	if _, err := tx.Exec(
		`INSERT INTO versions(workspace_id, vault_id, version, etag, blob_sha256, size_bytes, device_id, created_at)
		 VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
		req.Device.WorkspaceID, cleanVaultID, newVer, newETag, req.BlobSHA256, req.SizeBytes, req.Device.ID, now,
	); err != nil {
		return CommitResult{}, err
	}

	if _, err := tx.Exec(
		`UPDATE vaults SET current_version = ?, current_etag = ?, current_sha256 = ?, current_size = ?, updated_at = ?
		 WHERE workspace_id = ? AND vault_id = ?`,
		newVer, newETag, req.BlobSHA256, req.SizeBytes, now, req.Device.WorkspaceID, cleanVaultID,
	); err != nil {
		return CommitResult{}, err
	}

	// 上传设备自动登记已确认此最新版本
	if _, err := tx.Exec(
		`INSERT INTO device_vault_acks(workspace_id, vault_id, device_id, acked_version, acked_etag, acked_at)
		 VALUES (?, ?, ?, ?, ?, ?)
		 ON CONFLICT(workspace_id, vault_id, device_id) DO UPDATE SET
		   acked_version = CASE WHEN excluded.acked_version >= device_vault_acks.acked_version THEN excluded.acked_version ELSE device_vault_acks.acked_version END,
		   acked_etag = CASE WHEN excluded.acked_version >= device_vault_acks.acked_version THEN excluded.acked_etag ELSE device_vault_acks.acked_etag END,
		   acked_at = excluded.acked_at`,
		req.Device.WorkspaceID, cleanVaultID, req.Device.ID, newVer, newETag, now,
	); err != nil {
		return CommitResult{}, err
	}

	replyBytes := buildReply(statusCode, newVer, newETag, now)
	if idemKey != "" {
		if _, err := tx.Exec(
			`INSERT INTO receipts(device_id, vault_id, idempotency_key, request_sha256, status_code, response_json, created_at)
			 VALUES (?, ?, ?, ?, ?, ?, ?)`,
			req.Device.ID, cleanVaultID, idemKey, req.BlobSHA256, statusCode, string(replyBytes), now,
		); err != nil {
			return CommitResult{}, err
		}
	}

	if err := tx.Commit(); err != nil {
		return CommitResult{}, err
	}

	return CommitResult{
		StatusCode:  statusCode,
		Version:     newVer,
		ETag:        newETag,
		BlobSHA256:  req.BlobSHA256,
		SizeBytes:   req.SizeBytes,
		UpdatedAt:   now,
		CachedReply: replyBytes,
	}, nil
}

// AckVaultVersion 记录指定设备已拉取并验证落盘的版本回执（强制校验版本与 ETag 确已存在于服务端提交轨迹）。
func (s *Store) AckVaultVersion(workspaceID, vaultID, deviceID string, version int64, etag string) error {
	cleanVaultID := sanitizeVaultID(vaultID)
	if version <= 0 {
		return ErrNotFound
	}
	var committedETag string
	err := s.db.QueryRow(
		`SELECT etag FROM versions WHERE workspace_id = ? AND vault_id = ? AND version = ?`,
		workspaceID, cleanVaultID, version,
	).Scan(&committedETag)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	cleanEtag := strings.TrimSpace(etag)
	if cleanEtag != "" && cleanEtag != committedETag {
		return ErrPreconditionFailed
	}

	now := time.Now().UnixMilli()
	_, err = s.db.Exec(
		`INSERT INTO device_vault_acks(workspace_id, vault_id, device_id, acked_version, acked_etag, acked_at)
		 VALUES (?, ?, ?, ?, ?, ?)
		 ON CONFLICT(workspace_id, vault_id, device_id) DO UPDATE SET
		   acked_version = CASE WHEN excluded.acked_version >= device_vault_acks.acked_version THEN excluded.acked_version ELSE device_vault_acks.acked_version END,
		   acked_etag = CASE WHEN excluded.acked_version >= device_vault_acks.acked_version THEN excluded.acked_etag ELSE device_vault_acks.acked_etag END,
		   acked_at = excluded.acked_at`,
		workspaceID, cleanVaultID, deviceID, version, committedETag, now,
	)
	return err
}

// GetVaultSyncStatus 汇总当前密码库的最新版本、每台授权设备的确认版本回执及近期版本提交记录。
func (s *Store) GetVaultSyncStatus(workspaceID, vaultID, currentDeviceID string, activeConnections int) (VaultSyncStatus, error) {
	cleanVaultID := sanitizeVaultID(vaultID)
	status := VaultSyncStatus{
		VaultID:           cleanVaultID,
		ActiveConnections: activeConnections,
		Devices:           make([]DeviceSyncStatus, 0),
		RecentVersions:    make([]VersionHistoryItem, 0),
	}

	if v, err := s.GetVault(workspaceID, cleanVaultID); err == nil {
		status.CurrentVersion = v.CurrentVersion
		status.CurrentETag = v.CurrentETag
		status.UpdatedAt = v.UpdatedAt
	} else if !errors.Is(err, ErrNotFound) {
		return status, err
	}

	rows, err := s.db.Query(
		`SELECT d.id, d.name, d.platform, d.revoked_at, d.last_seen_at,
		        COALESCE(a.acked_version, 0), COALESCE(a.acked_etag, ''), COALESCE(a.acked_at, 0),
		        COALESCE(g.scope, 'read,write')
		 FROM devices d
		 LEFT JOIN device_vault_acks a
		   ON a.workspace_id = d.workspace_id AND a.vault_id = ? AND a.device_id = d.id
		 LEFT JOIN grants g
		   ON g.device_id = d.id AND g.workspace_id = d.workspace_id
		 WHERE d.workspace_id = ?
		 ORDER BY d.revoked_at IS NOT NULL, d.last_seen_at DESC`,
		cleanVaultID, workspaceID,
	)
	if err != nil {
		return status, err
	}
	defer rows.Close()
	for rows.Next() {
		var item DeviceSyncStatus
		var rev sql.NullInt64
		var scopeStr string
		if err := rows.Scan(&item.DeviceID, &item.Name, &item.Platform, &rev, &item.LastSeenAt,
			&item.AckedVersion, &item.AckedETag, &item.AckedAt, &scopeStr); err != nil {
			return status, err
		}
		// 仅返回被授权访问当前目标库的设备，绝不把仅授权给其他库的设备混入本库回执列表（B14）
		allowedVault := parseAllowedVaultFromScope(scopeStr)
		if allowedVault != "" && allowedVault != cleanVaultID {
			continue
		}
		if rev.Valid {
			v := rev.Int64
			item.RevokedAt = &v
		}
		item.IsCurrent = item.DeviceID == currentDeviceID
		status.Devices = append(status.Devices, item)
	}
	if err := rows.Err(); err != nil {
		return status, err
	}

	vRows, err := s.db.Query(
		`SELECT v.version, v.etag, v.size_bytes, v.device_id, COALESCE(d.name, v.device_id), v.created_at
		 FROM versions v
		 LEFT JOIN devices d ON d.id = v.device_id
		 WHERE v.workspace_id = ? AND v.vault_id = ?
		 ORDER BY v.version DESC LIMIT 20`,
		workspaceID, cleanVaultID,
	)
	if err != nil {
		return status, err
	}
	defer vRows.Close()
	for vRows.Next() {
		var item VersionHistoryItem
		if err := vRows.Scan(&item.Version, &item.ETag, &item.SizeBytes, &item.DeviceID, &item.DeviceName, &item.CreatedAt); err != nil {
			return status, err
		}
		status.RecentVersions = append(status.RecentVersions, item)
	}
	return status, vRows.Err()
}

func (s *Store) ListReferencedBlobHashes() ([]string, error) {
	rows, err := s.db.Query(`SELECT DISTINCT blob_sha256 FROM versions WHERE blob_sha256 != ''`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var hashes []string
	for rows.Next() {
		var h string
		if err := rows.Scan(&h); err != nil {
			return nil, err
		}
		hashes = append(hashes, h)
	}
	return hashes, rows.Err()
}

// BackupDatabaseTo 使用 SQLite 原生 VACUUM INTO 生成在线一致性快照（不阻塞服务且保证事务一致性）。
func (s *Store) BackupDatabaseTo(destSQLitePath string) error {
	_ = os.Remove(destSQLitePath)
	if err := os.MkdirAll(filepath.Dir(destSQLitePath), 0o700); err != nil {
		return err
	}
	escaped := strings.ReplaceAll(destSQLitePath, "'", "''")
	_, err := s.db.Exec(fmt.Sprintf("VACUUM INTO '%s'", escaped))
	return err
}

func normalizeETag(raw string) string {
	s := strings.TrimSpace(raw)
	s = strings.TrimPrefix(s, "W/")
	s = strings.Trim(s, `"`)
	return s
}

func sanitizeVaultID(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "vault_default"
	}
	var b strings.Builder
	for _, r := range s {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			b.WriteRune(r)
		}
	}
	out := b.String()
	if out == "" {
		return "vault_default"
	}
	if len(out) > 64 {
		return out[:64]
	}
	return out
}

func randomHex(nBytes int) string {
	buf := make([]byte, nBytes)
	_, _ = rand.Read(buf)
	return hex.EncodeToString(buf)
}

func sha256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}
