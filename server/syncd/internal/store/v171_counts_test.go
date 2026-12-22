package store

import (
	"path/filepath"
	"testing"
	"time"
)

func v171OpenStore(t *testing.T) *Store {
	t.Helper()
	s, err := Open(filepath.Join(t.TempDir(), "counts.db"))
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return s
}

// v171Enroll 通过真实邀请码流程登记一台设备，返回设备记录与其访问令牌。
func v171Enroll(t *testing.T, s *Store, createdBy, name, vaultHint string) (Device, string) {
	t.Helper()
	inv, err := s.CreateInvite(DefaultWorkspaceID, createdBy, name, vaultHint, 300)
	if err != nil {
		t.Fatalf("create invite %s: %v", name, err)
	}
	dev, token, _, err := s.RedeemInvite(inv.InviteCode, name, "test")
	if err != nil {
		t.Fatalf("redeem %s: %v", name, err)
	}
	return dev, token
}

func v171Revoke(t *testing.T, s *Store, deviceID string) {
	t.Helper()
	ok, err := s.RevokeDevice(DefaultWorkspaceID, deviceID)
	if err != nil || !ok {
		t.Fatalf("revoke %s: ok=%v err=%v", deviceID, ok, err)
	}
}

func v171DeviceMap(t *testing.T, s *Store) map[string]Device {
	t.Helper()
	list, err := s.ListDevices(DefaultWorkspaceID, "")
	if err != nil {
		t.Fatalf("list devices: %v", err)
	}
	out := make(map[string]Device, len(list))
	for _, d := range list {
		out[d.ID] = d
	}
	return out
}

func v171CountRevoked(list []Device) int {
	n := 0
	for _, d := range list {
		if d.RevokedAt != nil {
			n++
		}
	}
	return n
}

func v171CountRevokedStatus(list []DeviceSyncStatus) int {
	n := 0
	for _, d := range list {
		if d.RevokedAt != nil {
			n++
		}
	}
	return n
}

func v171CountRows(t *testing.T, s *Store, query string, args ...any) int {
	t.Helper()
	var n int
	if err := s.db.QueryRow(query, args...).Scan(&n); err != nil {
		t.Fatalf("count query %q: %v", query, err)
	}
	return n
}

// 工作空间级别的“预览计数”必须与批量清理的实际删除数完全一致。
func Test171WorkspaceRevokedCountMatchesPurge(t *testing.T) {
	s := v171OpenStore(t)
	owner, _ := v171Enroll(t, s, "cli", "owner", "")
	phone, _ := v171Enroll(t, s, owner.ID, "phone", "")
	tablet, _ := v171Enroll(t, s, owner.ID, "tablet", "")
	laptop, _ := v171Enroll(t, s, owner.ID, "laptop", "")

	v171Revoke(t, s, phone.ID)
	v171Revoke(t, s, tablet.ID)

	list, err := s.ListDevices(DefaultWorkspaceID, owner.ID)
	if err != nil {
		t.Fatalf("list devices: %v", err)
	}
	preview := v171CountRevoked(list)
	if preview != 2 {
		t.Fatalf("expected 2 revoked devices in preview, got %d (%+v)", preview, list)
	}

	purged, err := s.PurgeRevokedDevices(DefaultWorkspaceID)
	if err != nil {
		t.Fatalf("purge revoked: %v", err)
	}
	if purged != int64(preview) {
		t.Fatalf("purge count %d != preview count %d", purged, preview)
	}

	after := v171DeviceMap(t, s)
	if len(after) != 2 {
		t.Fatalf("expected 2 devices left, got %d", len(after))
	}
	for _, id := range []string{owner.ID, laptop.ID} {
		if _, ok := after[id]; !ok {
			t.Fatalf("active device %s must survive workspace purge", id)
		}
	}
	for _, id := range []string{phone.ID, tablet.ID} {
		if _, ok := after[id]; ok {
			t.Fatalf("revoked device %s must be purged", id)
		}
	}
	if left := v171CountRows(t, s, `SELECT COUNT(*) FROM grants WHERE workspace_id = ?`, DefaultWorkspaceID); left != 2 {
		t.Fatalf("expected grants only for 2 active devices, got %d", left)
	}
}

// 单库预览计数必须与按库清理的实际删除数一致，且绝不波及其他库或活跃设备。
func Test171VaultScopedRevokedCountMatchesPurge(t *testing.T) {
	s := v171OpenStore(t)
	owner, _ := v171Enroll(t, s, "cli", "owner", "")
	alphaPhone, _ := v171Enroll(t, s, owner.ID, "alpha-phone", "alpha")
	betaPhone, _ := v171Enroll(t, s, owner.ID, "beta-phone", "beta")
	alphaActive, _ := v171Enroll(t, s, owner.ID, "alpha-active", "alpha")
	if _, err := s.EnsureVault(DefaultWorkspaceID, "alpha"); err != nil {
		t.Fatalf("ensure vault alpha: %v", err)
	}
	if _, err := s.EnsureVault(DefaultWorkspaceID, "beta"); err != nil {
		t.Fatalf("ensure vault beta: %v", err)
	}

	v171Revoke(t, s, alphaPhone.ID)
	v171Revoke(t, s, betaPhone.ID)

	statusAlpha, err := s.GetVaultSyncStatus(DefaultWorkspaceID, "alpha", owner.ID, 0)
	if err != nil {
		t.Fatalf("status alpha: %v", err)
	}
	previewAlpha := v171CountRevokedStatus(statusAlpha.Devices)
	if previewAlpha != 1 {
		t.Fatalf("alpha preview should count exactly 1 revoked device, got %d (%+v)", previewAlpha, statusAlpha.Devices)
	}
	for _, d := range statusAlpha.Devices {
		if d.DeviceID == betaPhone.ID {
			t.Fatalf("beta-scoped device must not appear in alpha status")
		}
	}

	purged, err := s.PurgeRevokedDevicesForVault(DefaultWorkspaceID, "alpha")
	if err != nil {
		t.Fatalf("purge alpha: %v", err)
	}
	if purged != int64(previewAlpha) {
		t.Fatalf("alpha purged %d != preview %d", purged, previewAlpha)
	}

	after := v171DeviceMap(t, s)
	if _, ok := after[alphaPhone.ID]; ok {
		t.Fatalf("revoked alpha device must be purged")
	}
	if _, ok := after[betaPhone.ID]; !ok {
		t.Fatalf("revoked beta device must survive alpha-scoped purge")
	}
	if _, ok := after[alphaActive.ID]; !ok {
		t.Fatalf("active alpha device must survive alpha-scoped purge")
	}

	statusAlpha, err = s.GetVaultSyncStatus(DefaultWorkspaceID, "alpha", owner.ID, 0)
	if err != nil {
		t.Fatalf("status alpha after purge: %v", err)
	}
	if n := v171CountRevokedStatus(statusAlpha.Devices); n != 0 {
		t.Fatalf("alpha status should have no revoked devices after purge, got %d", n)
	}
	statusBeta, err := s.GetVaultSyncStatus(DefaultWorkspaceID, "beta", owner.ID, 0)
	if err != nil {
		t.Fatalf("status beta: %v", err)
	}
	if n := v171CountRevokedStatus(statusBeta.Devices); n != 1 {
		t.Fatalf("beta status should still show 1 revoked device, got %d", n)
	}

	// 再按 beta 清理，计数同样必须与预览一致。
	purgedBeta, err := s.PurgeRevokedDevicesForVault(DefaultWorkspaceID, "beta")
	if err != nil {
		t.Fatalf("purge beta: %v", err)
	}
	if purgedBeta != 1 {
		t.Fatalf("expected 1 purged beta device, got %d", purgedBeta)
	}
	if n := len(v171DeviceMap(t, s)); n != 2 {
		t.Fatalf("expected only owner + alpha-active to remain after purging both vaults, got %d", n)
	}
}

// 显式 ID 清理只应删除“已吊销且被列出”的设备，其余一律不动。
func Test171PurgeRevokedDevicesByIDsIsScoped(t *testing.T) {
	s := v171OpenStore(t)
	owner, _ := v171Enroll(t, s, "cli", "owner", "")
	active, activeToken := v171Enroll(t, s, owner.ID, "active", "")
	keepRevoked, _ := v171Enroll(t, s, owner.ID, "keep-revoked", "")
	dropRevoked, _ := v171Enroll(t, s, owner.ID, "drop-revoked", "")

	v171Revoke(t, s, keepRevoked.ID)
	v171Revoke(t, s, dropRevoked.ID)

	purged, err := s.PurgeRevokedDevicesByIDs(DefaultWorkspaceID, []string{
		"  ",
		dropRevoked.ID,
		" " + dropRevoked.ID + " ",
		active.ID,
		"dev_does_not_exist",
	})
	if err != nil {
		t.Fatalf("purge by ids: %v", err)
	}
	if purged != 1 {
		t.Fatalf("expected exactly 1 purged device, got %d", purged)
	}

	after := v171DeviceMap(t, s)
	if _, ok := after[dropRevoked.ID]; ok {
		t.Fatalf("listed revoked device must be purged")
	}
	if _, ok := after[keepRevoked.ID]; !ok {
		t.Fatalf("unlisted revoked device must be untouched")
	}
	if _, ok := after[active.ID]; !ok {
		t.Fatalf("active device must never be purged")
	}
	if _, ok := after[owner.ID]; !ok {
		t.Fatalf("owner device must be untouched")
	}

	// 活跃设备的授权与令牌必须完好（清理不能误删其 grants/receipts）。
	if n := v171CountRows(t, s, `SELECT COUNT(*) FROM grants WHERE device_id = ?`, active.ID); n != 1 {
		t.Fatalf("active device grant must survive, got %d", n)
	}
	if _, err := s.AuthenticateDevice(activeToken); err != nil {
		t.Fatalf("active device token must still authenticate: %v", err)
	}

	// 空列表（含仅空白项）直接返回 0，且不删除任何设备。
	for _, ids := range [][]string{nil, {}, {"", "   "}} {
		n, err := s.PurgeRevokedDevicesByIDs(DefaultWorkspaceID, ids)
		if err != nil {
			t.Fatalf("empty purge: %v", err)
		}
		if n != 0 {
			t.Fatalf("empty purge must return 0, got %d", n)
		}
	}
	if _, ok := v171DeviceMap(t, s)[keepRevoked.ID]; !ok {
		t.Fatalf("empty purge must not touch revoked devices")
	}
}

// 跨工作空间的设备即使 ID 被显式列出也绝不能被清理。
func Test171PurgeRevokedDevicesNeverCrossWorkspace(t *testing.T) {
	s := v171OpenStore(t)
	owner, _ := v171Enroll(t, s, "cli", "owner", "")
	v171Revoke(t, s, owner.ID)

	now := time.Now().UnixMilli()
	if _, err := s.db.Exec(`INSERT INTO workspaces(id, name, created_at) VALUES ('ws_other', 'other', ?)`, now); err != nil {
		t.Fatalf("insert foreign workspace: %v", err)
	}
	if _, err := s.db.Exec(`INSERT INTO principals(id, workspace_id, role, created_at) VALUES ('pr_other', 'ws_other', 'owner', ?)`, now); err != nil {
		t.Fatalf("insert foreign principal: %v", err)
	}
	if _, err := s.db.Exec(
		`INSERT INTO devices(id, workspace_id, principal_id, name, platform, token_hash, created_at, last_seen_at, revoked_at)
		 VALUES ('dev_foreign', 'ws_other', 'pr_other', 'foreign', 'test', 'hash_foreign', ?, ?, ?)`,
		now, now, now,
	); err != nil {
		t.Fatalf("insert foreign device: %v", err)
	}

	if n, err := s.PurgeRevokedDevicesByIDs(DefaultWorkspaceID, []string{"dev_foreign"}); err != nil || n != 0 {
		t.Fatalf("cross-workspace purge must be a no-op: n=%d err=%v", n, err)
	}
	if n := v171CountRows(t, s, `SELECT COUNT(*) FROM devices WHERE id = 'dev_foreign'`); n != 1 {
		t.Fatalf("foreign workspace device must survive, got %d rows", n)
	}
	if n, err := s.PurgeRevokedDevicesForVault(DefaultWorkspaceID, "alpha"); err != nil || n != 1 {
		t.Fatalf("workspace purge should still remove the local revoked device: n=%d err=%v", n, err)
	}
	if n := v171CountRows(t, s, `SELECT COUNT(*) FROM devices WHERE id = 'dev_foreign'`); n != 1 {
		t.Fatalf("foreign workspace device must survive vault-scoped purge, got %d rows", n)
	}
}
