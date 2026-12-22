package httpapi

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"vaultkeep/syncd/internal/blob"
	"vaultkeep/syncd/internal/events"
	"vaultkeep/syncd/internal/store"
)

type ServerConfig struct {
	PublicURL   string
	CertPinHex  string
	DisplayName string
}

type Server struct {
	store    *store.Store
	blobs    *blob.BlobStore
	hub      *events.Hub
	cfg      ServerConfig
	upgrader websocket.Upgrader

	rateMu     sync.Mutex
	redeemHits map[string][]time.Time
}

func NewServer(st *store.Store, bl *blob.BlobStore, hub *events.Hub, cfg ServerConfig) *Server {
	return &Server{
		store: st,
		blobs: bl,
		hub:   hub,
		cfg:   cfg,
		upgrader: websocket.Upgrader{
			ReadBufferSize:  1024,
			WriteBufferSize: 1024,
			CheckOrigin: func(r *http.Request) bool {
				return true // 仅通过 Authorization Bearer 头鉴权，不依赖 Cookie
			},
		},
		redeemHits: make(map[string][]time.Time),
	}
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", s.handleHealth)
	mux.HandleFunc("/v1/info", s.handleInfo)
	mux.HandleFunc("/v1/pairings/redeem", s.handleRedeemPairing)
	mux.HandleFunc("/v1/pairings/create", s.handleCreatePairing)
	mux.HandleFunc("/v1/devices", s.handleDevices)
	mux.HandleFunc("/v1/devices/", s.handleDeviceByID)
	mux.HandleFunc("/v1/vaults", s.handleVaults)
	mux.HandleFunc("/v1/vaults/", s.handleVaultSubpaths)
	mux.HandleFunc("/v1/events", s.handleEventsWS)

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Robots-Tag", "noindex, nofollow")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Cache-Control", "no-store")
		mux.ServeHTTP(w, r)
	})
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"status": "ok",
	})
}

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	serverID, displayName, err := s.store.GetServerMeta()
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "server metadata unavailable")
		return
	}
	if s.cfg.DisplayName != "" {
		displayName = s.cfg.DisplayName
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"status":      "ok",
		"serverId":    serverID,
		"displayName": displayName,
		"apiMajor":    1,
		"features":    []string{"versioning", "etag", "idempotency", "websocket", "devices", "workspaces", "device-receipts", "scoped-grants", "verified-receipts", "scoped-ws-events", "device-management", "multi-admin"},
	})
}

func (s *Server) handleRedeemPairing(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if !s.allowRedeemAttempt(clientIP(r)) {
		w.Header().Set("Retry-After", "60")
		writeErr(w, http.StatusTooManyRequests, "配对尝试过于频繁，请 1 分钟后重试")
		return
	}

	var req struct {
		InviteCode string `json:"inviteCode"`
		DeviceName string `json:"deviceName"`
		Platform   string `json:"platform"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON payload")
		return
	}

	dev, rawToken, vaultHint, err := s.store.RedeemInvite(req.InviteCode, req.DeviceName, req.Platform)
	if errors.Is(err, store.ErrInviteInvalid) {
		writeErr(w, http.StatusUnauthorized, "邀请码无效、已过期或已被使用")
		return
	}
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "pairing failed")
		return
	}

	serverID, displayName, _ := s.store.GetServerMeta()
	allVaults, _ := s.store.ListVaults(dev.WorkspaceID)
	vaults := make([]store.VaultRecord, 0, len(allVaults))
	for _, v := range allVaults {
		if dev.CanAccessVault(v.VaultID) {
			vaults = append(vaults, v)
		}
	}
	if vaultHint == "" && len(vaults) > 0 {
		vaultHint = vaults[0].VaultID
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"serverId":    serverID,
		"displayName": displayName,
		"deviceId":    dev.ID,
		"workspaceId": dev.WorkspaceID,
		"accessToken": rawToken,
		"vaultId":     vaultHint,
		"scope":       dev.Scope,
		"isAdmin":     dev.CanManage(),
		"vaults":      vaults,
	})
}

func (s *Server) handleCreatePairing(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	dev, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if !dev.CanManage() {
		writeErr(w, http.StatusForbidden, "仅管理员设备可签发新设备配对码")
		return
	}

	var req struct {
		DeviceHint  string `json:"deviceHint"`
		VaultID     string `json:"vaultId"`
		TTLSeconds  int64  `json:"ttlSeconds"`
		GrantManage bool   `json:"grantManage"`
	}
	_ = json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req)
	if req.TTLSeconds <= 0 {
		req.TTLSeconds = 600
	}

	inv, err := s.store.CreateInviteWithRole(dev.WorkspaceID, dev.ID, req.DeviceHint, req.VaultID, req.TTLSeconds, req.GrantManage)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "create invite failed")
		return
	}

	publicURL := s.cfg.PublicURL
	if publicURL == "" {
		scheme := "https"
		if r.TLS == nil {
			scheme = "http"
		}
		publicURL = fmt.Sprintf("%s://%s", scheme, r.Host)
	}
	pairingBundle, _ := EncodePairingBundle(PairingBundle{
		BaseURL:          strings.TrimRight(publicURL, "/"),
		TLSCertSHA256Pin: s.cfg.CertPinHex,
		InviteCode:       inv.InviteCode,
		VaultID:          inv.VaultID,
		ExpiresAt:        inv.ExpiresAt,
	})

	writeJSON(w, http.StatusCreated, map[string]any{
		"inviteCode":    inv.InviteCode,
		"expiresAt":     inv.ExpiresAt,
		"vaultId":       inv.VaultID,
		"grantManage":   inv.GrantManage,
		"pairingBundle": pairingBundle,
	})
}

func (s *Server) handleDevices(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	switch r.Method {
	case http.MethodGet:
		devices, err := s.store.ListDevices(dev.WorkspaceID, dev.ID)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, "list devices failed")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"devices":              devices,
			"activeConnections":    s.hub.ActiveConnections(),
			"currentDeviceIsAdmin": dev.CanManage(),
		})
	case http.MethodDelete:
		q := r.URL.Query()
		if q.Get("revoked") != "true" {
			writeErr(w, http.StatusBadRequest, "bulk delete requires ?revoked=true")
			return
		}
		if !dev.CanManage() {
			writeErr(w, http.StatusForbidden, "仅管理员设备可批量清理已吊销设备")
			return
		}

		// 三种清理范围优先级：显式 ids > 单库 vaultId > 全工作空间。
		var purged int64
		var err error
		if _, hasIDs := q["ids"]; hasIDs {
			ids := make([]string, 0)
			for _, raw := range q["ids"] {
				for _, part := range strings.Split(raw, ",") {
					if id := strings.TrimSpace(part); id != "" {
						ids = append(ids, id)
					}
				}
			}
			if len(ids) == 0 {
				writeErr(w, http.StatusBadRequest, "ids 参数存在但没有任何有效的设备 ID")
				return
			}
			purged, err = s.store.PurgeRevokedDevicesByIDs(dev.WorkspaceID, ids)
		} else if vaultID := strings.TrimSpace(q.Get("vaultId")); vaultID != "" {
			purged, err = s.store.PurgeRevokedDevicesForVault(dev.WorkspaceID, vaultID)
		} else {
			purged, err = s.store.PurgeRevokedDevices(dev.WorkspaceID)
		}
		if err != nil {
			writeErr(w, http.StatusInternalServerError, "purge revoked devices failed")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"purged": purged,
		})
	default:
		writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleDeviceByID(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	targetID := strings.TrimPrefix(r.URL.Path, "/v1/devices/")
	targetID = strings.Trim(targetID, "/")
	if targetID == "" {
		writeErr(w, http.StatusBadRequest, "missing device id")
		return
	}

	switch r.Method {
	case http.MethodPatch:
		var req struct {
			Name    *string `json:"name"`
			IsAdmin *bool   `json:"isAdmin"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&req); err != nil {
			writeErr(w, http.StatusBadRequest, "invalid JSON payload")
			return
		}
		if req.Name == nil && req.IsAdmin == nil {
			writeErr(w, http.StatusBadRequest, "缺少需要更新的字段（name 或 isAdmin）")
			return
		}
		if req.IsAdmin != nil && !dev.CanManage() {
			writeErr(w, http.StatusForbidden, "仅管理员设备可调整设备管理员权限")
			return
		}
		if req.Name != nil && !dev.CanManage() && dev.ID != targetID {
			writeErr(w, http.StatusForbidden, "仅管理员设备可重命名其他设备")
			return
		}

		respBody := map[string]any{
			"deviceId": targetID,
		}
		if req.Name != nil {
			cleanName := strings.TrimSpace(*req.Name)
			if cleanName == "" {
				writeErr(w, http.StatusBadRequest, "设备名称不能为空")
				return
			}
			updated, err := s.store.RenameDevice(dev.WorkspaceID, targetID, cleanName)
			if err != nil {
				writeErr(w, http.StatusInternalServerError, "rename device failed")
				return
			}
			if !updated {
				writeErr(w, http.StatusNotFound, "device not found")
				return
			}
			respBody["renamed"] = true
			respBody["name"] = cleanName
		}
		if req.IsAdmin != nil {
			updatedDev, err := s.store.SetDeviceManageRole(dev.WorkspaceID, targetID, *req.IsAdmin)
			if errors.Is(err, store.ErrNotFound) {
				writeErr(w, http.StatusNotFound, "device not found")
				return
			}
			if errors.Is(err, store.ErrDeviceRevoked) {
				writeErr(w, http.StatusBadRequest, "已吊销设备不可调整管理员权限")
				return
			}
			if errors.Is(err, store.ErrLastAdmin) {
				writeErr(w, http.StatusConflict, "必须至少保留一台活跃的管理员设备，不可降级最后一台管理员")
				return
			}
			if err != nil {
				writeErr(w, http.StatusInternalServerError, "update device role failed")
				return
			}
			respBody["roleUpdated"] = true
			respBody["isAdmin"] = updatedDev.IsAdmin
			respBody["scope"] = updatedDev.Scope
			respBody["allowedVaultId"] = updatedDev.AllowedVaultID
		}
		writeJSON(w, http.StatusOK, respBody)

	case http.MethodDelete:
		if !dev.CanManage() {
			writeErr(w, http.StatusForbidden, "仅管理员设备可吊销或删除其他设备")
			return
		}
		purge := r.URL.Query().Get("purge") == "true"
		if purge {
			if targetID == dev.ID {
				writeErr(w, http.StatusBadRequest, "不可删除当前正在使用的本机设备，请先断开本机绑定或从其他管理员设备移除")
				return
			}
			// 若设备尚未吊销，先断开其在线 WebSocket 连接再彻底清除记录
			kicked := s.hub.DisconnectDevice(targetID)
			purged, err := s.store.PurgeDevice(dev.WorkspaceID, targetID)
			if err != nil {
				writeErr(w, http.StatusInternalServerError, "delete device failed")
				return
			}
			if !purged {
				writeErr(w, http.StatusNotFound, "device not found")
				return
			}
			writeJSON(w, http.StatusOK, map[string]any{
				"deleted":           true,
				"deviceId":          targetID,
				"closedConnections": kicked,
			})
			return
		}

		if targetID == dev.ID {
			writeErr(w, http.StatusBadRequest, "不可吊销当前正在使用的本机设备")
			return
		}
		revoked, err := s.store.RevokeDevice(dev.WorkspaceID, targetID)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, "revoke device failed")
			return
		}
		if !revoked {
			writeErr(w, http.StatusNotFound, "device not found or already revoked")
			return
		}

		kicked := s.hub.DisconnectDevice(targetID)
		writeJSON(w, http.StatusOK, map[string]any{
			"revoked":           true,
			"deviceId":          targetID,
			"closedConnections": kicked,
		})

	default:
		writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleVaults(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	switch r.Method {
	case http.MethodGet:
		allVaults, err := s.store.ListVaults(dev.WorkspaceID)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, "list vaults failed")
			return
		}
		filtered := make([]store.VaultRecord, 0, len(allVaults))
		for _, v := range allVaults {
			if dev.CanAccessVault(v.VaultID) {
				filtered = append(filtered, v)
			}
		}
		writeJSON(w, http.StatusOK, map[string]any{"vaults": filtered})
	case http.MethodPost:
		var req struct {
			VaultID string `json:"vaultId"`
		}
		_ = json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&req)
		if !dev.CanAccessVault(req.VaultID) {
			writeErr(w, http.StatusForbidden, "当前设备未获授权访问目标密码库")
			return
		}
		rec, err := s.store.EnsureVault(dev.WorkspaceID, req.VaultID)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, "create vault failed")
			return
		}
		writeJSON(w, http.StatusOK, rec)
	default:
		writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleVaultSubpaths(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticate(w, r)
	if !ok {
		return
	}

	trimmed := strings.TrimPrefix(r.URL.Path, "/v1/vaults/")
	parts := strings.Split(strings.Trim(trimmed, "/"), "/")
	if len(parts) < 2 {
		writeErr(w, http.StatusNotFound, "not found")
		return
	}
	vaultID := parts[0]
	if !dev.CanAccessVault(vaultID) {
		writeErr(w, http.StatusForbidden, "当前设备未获授权访问该密码库（跨库越权已拦截）")
		return
	}

	if parts[1] == "content" && len(parts) == 2 {
		switch r.Method {
		case http.MethodHead:
			s.handleVaultHead(w, dev, vaultID)
		case http.MethodGet:
			s.handleVaultGet(w, dev, vaultID)
		case http.MethodPut:
			s.handleVaultPut(w, r, dev, vaultID)
		default:
			writeErr(w, http.StatusMethodNotAllowed, "method not allowed")
		}
		return
	}

	if parts[1] == "ack" && len(parts) == 2 && r.Method == http.MethodPost {
		s.handleVaultAck(w, r, dev, vaultID)
		return
	}

	if parts[1] == "status" && len(parts) == 2 && r.Method == http.MethodGet {
		s.handleVaultStatus(w, dev, vaultID)
		return
	}

	if parts[1] == "versions" && len(parts) == 3 && r.Method == http.MethodGet {
		ver, err := strconv.ParseInt(parts[2], 10, 64)
		if err != nil || ver <= 0 {
			writeErr(w, http.StatusBadRequest, "invalid version number")
			return
		}
		s.handleVaultGetVersion(w, dev, vaultID, ver)
		return
	}

	writeErr(w, http.StatusNotFound, "not found")
}

func (s *Server) handleVaultHead(w http.ResponseWriter, dev store.Device, vaultID string) {
	v, err := s.store.GetVault(dev.WorkspaceID, vaultID)
	if errors.Is(err, store.ErrNotFound) || v.CurrentVersion == 0 {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	w.Header().Set("ETag", v.CurrentETag)
	w.Header().Set("X-Vault-Version", strconv.FormatInt(v.CurrentVersion, 10))
	w.Header().Set("X-Vault-Sha256", v.CurrentSHA256)
	w.Header().Set("Content-Length", strconv.FormatInt(v.CurrentSize, 10))
	w.WriteHeader(http.StatusOK)
}

func (s *Server) handleVaultGet(w http.ResponseWriter, dev store.Device, vaultID string) {
	v, err := s.store.GetVault(dev.WorkspaceID, vaultID)
	if errors.Is(err, store.ErrNotFound) || v.CurrentVersion == 0 {
		writeErr(w, http.StatusNotFound, "vault has no uploaded version yet")
		return
	}
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "read vault metadata failed")
		return
	}
	s.streamBlob(w, v.CurrentSHA256, v.CurrentETag, v.CurrentVersion, v.CurrentSize)
}

func (s *Server) handleVaultGetVersion(w http.ResponseWriter, dev store.Device, vaultID string, ver int64) {
	rec, err := s.store.GetVersion(dev.WorkspaceID, vaultID, ver)
	if errors.Is(err, store.ErrNotFound) {
		writeErr(w, http.StatusNotFound, "version not found")
		return
	}
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "read version failed")
		return
	}
	s.streamBlob(w, rec.BlobSHA256, rec.ETag, rec.Version, rec.SizeBytes)
}

func (s *Server) handleVaultAck(w http.ResponseWriter, r *http.Request, dev store.Device, vaultID string) {
	var req struct {
		Version int64  `json:"version"`
		ETag    string `json:"etag"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON payload")
		return
	}
	if err := s.store.AckVaultVersion(dev.WorkspaceID, vaultID, dev.ID, req.Version, req.ETag); err != nil {
		switch {
		case errors.Is(err, store.ErrNotFound):
			writeErr(w, http.StatusNotFound, "上报的版本号在服务端提交记录中不存在")
		case errors.Is(err, store.ErrPreconditionFailed):
			writeErr(w, http.StatusConflict, "上报的 ETag 与服务端已提交版本不匹配")
		default:
			writeErr(w, http.StatusInternalServerError, "record ack failed")
		}
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"acked":   true,
		"vaultId": vaultID,
		"version": req.Version,
	})
}

func (s *Server) handleVaultStatus(w http.ResponseWriter, dev store.Device, vaultID string) {
	st, err := s.store.GetVaultSyncStatus(dev.WorkspaceID, vaultID, dev.ID, s.hub.ActiveConnections())
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "load vault sync status failed")
		return
	}
	writeJSON(w, http.StatusOK, st)
}

func (s *Server) streamBlob(w http.ResponseWriter, shaHex, etag string, ver, size int64) {
	f, err := s.blobs.Open(shaHex)
	if err != nil {
		writeErr(w, http.StatusGone, "encrypted blob unavailable")
		return
	}
	defer f.Close()

	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("ETag", etag)
	w.Header().Set("X-Vault-Version", strconv.FormatInt(ver, 10))
	w.Header().Set("X-Vault-Sha256", shaHex)
	w.Header().Set("Content-Length", strconv.FormatInt(size, 10))
	w.WriteHeader(http.StatusOK)
	_, _ = io.Copy(w, f)
}

func (s *Server) handleVaultPut(w http.ResponseWriter, r *http.Request, dev store.Device, vaultID string) {
	expectedHash := r.Header.Get("X-Vault-Sha256")
	blobHash, sizeBytes, err := s.blobs.SaveStream(r.Body, expectedHash)
	if err != nil {
		switch {
		case errors.Is(err, blob.ErrTooLarge):
			writeErr(w, http.StatusRequestEntityTooLarge, "密码库大小超出服务器单文件上限（20 MiB）")
		case errors.Is(err, blob.ErrInvalidMagic):
			writeErr(w, http.StatusBadRequest, "拒绝写入：文件头不符合 KDBX 魔数规范")
		case errors.Is(err, blob.ErrHashMismatch):
			writeErr(w, http.StatusBadRequest, "传输完整性校验失败：SHA-256 摘要不匹配")
		default:
			writeErr(w, http.StatusInternalServerError, "保存密文对象失败")
		}
		return
	}

	commitRes, err := s.store.CommitVaultVersion(store.CommitRequest{
		Device:         dev,
		VaultID:        vaultID,
		BlobSHA256:     blobHash,
		SizeBytes:      sizeBytes,
		IfMatch:        r.Header.Get("If-Match"),
		IfNoneMatch:    r.Header.Get("If-None-Match"),
		IdempotencyKey: r.Header.Get("Idempotency-Key"),
	}, func(status int, version int64, etag string, updatedAt int64) []byte {
		b, _ := json.Marshal(map[string]any{
			"vaultId":      vaultID,
			"version":      version,
			"etag":         etag,
			"cipherSha256": blobHash,
			"sizeBytes":    sizeBytes,
			"updatedAt":    updatedAt,
		})
		return b
	})
	if err != nil {
		switch {
		case errors.Is(err, store.ErrUnauthorized):
			writeErr(w, http.StatusUnauthorized, "设备授权已失效")
		case errors.Is(err, store.ErrPreconditionRequired):
			writeErr(w, http.StatusPreconditionRequired, "必须携带 If-None-Match: * 或 If-Match 条件头")
		case errors.Is(err, store.ErrPreconditionFailed):
			writeErr(w, http.StatusPreconditionFailed, "版本已过期（HTTP 412），请先拉取最新版本合并")
		case errors.Is(err, store.ErrIdempotencyConflict):
			writeErr(w, http.StatusConflict, "Idempotency-Key 被复用于不同密文内容（HTTP 409）")
		default:
			writeErr(w, http.StatusInternalServerError, "提交版本元数据失败")
		}
		return
	}

	// 仅在新版本真正提交（非幂等重放）成功后广播 WebSocket 通知
	if !commitRes.Replayed {
		s.hub.BroadcastVaultUpdated(dev.WorkspaceID, vaultID, commitRes.Version, commitRes.ETag, dev.ID)
	}

	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	if commitRes.ETag != "" {
		w.Header().Set("ETag", commitRes.ETag)
	}
	if commitRes.Version > 0 {
		w.Header().Set("X-Vault-Version", strconv.FormatInt(commitRes.Version, 10))
	}
	w.WriteHeader(commitRes.StatusCode)
	_, _ = w.Write(commitRes.CachedReply)
}

func (s *Server) handleEventsWS(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	ws, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}

	conn := s.hub.Register(dev.WorkspaceID, dev.ID, dev.AllowedVaultID, ws)
	defer s.hub.Unregister(conn)

	_ = ws.SetReadDeadline(time.Now().Add(70 * time.Second))
	ws.SetPongHandler(func(string) error {
		return ws.SetReadDeadline(time.Now().Add(70 * time.Second))
	})

	for {
		if _, _, err := ws.ReadMessage(); err != nil {
			return
		}
	}
}

func (s *Server) authenticate(w http.ResponseWriter, r *http.Request) (store.Device, bool) {
	auth := strings.TrimSpace(r.Header.Get("Authorization"))
	if !strings.HasPrefix(strings.ToLower(auth), "bearer ") {
		writeErr(w, http.StatusUnauthorized, "缺少 Bearer 设备访问令牌")
		return store.Device{}, false
	}
	rawToken := strings.TrimSpace(auth[7:])
	dev, err := s.store.AuthenticateDevice(rawToken)
	if err != nil {
		writeErr(w, http.StatusUnauthorized, "设备令牌无效或已被吊销")
		return store.Device{}, false
	}
	return dev, true
}

func (s *Server) allowRedeemAttempt(ip string) bool {
	s.rateMu.Lock()
	defer s.rateMu.Unlock()
	now := time.Now()
	cutoff := now.Add(-1 * time.Minute)
	hits := s.redeemHits[ip]
	kept := hits[:0]
	for _, ts := range hits {
		if ts.After(cutoff) {
			kept = append(kept, ts)
		}
	}
	if len(kept) >= 12 {
		s.redeemHits[ip] = kept
		return false
	}
	s.redeemHits[ip] = append(kept, now)
	return true
}

func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

type PairingBundle struct {
	BaseURL          string `json:"baseUrl"`
	TLSCertSHA256Pin string `json:"tlsCertSha256Pin"`
	InviteCode       string `json:"inviteCode"`
	VaultID          string `json:"vaultId,omitempty"`
	ExpiresAt        int64  `json:"expiresAt"`
}

func EncodePairingBundle(b PairingBundle) (string, error) {
	raw, err := json.Marshal(b)
	if err != nil {
		return "", err
	}
	return "vaultkeep-pair://v1/" + base64.RawURLEncoding.EncodeToString(raw), nil
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]string{"error": msg})
}
