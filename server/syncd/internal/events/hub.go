package events

import (
	"encoding/json"
	"fmt"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

type VaultEvent struct {
	Type           string `json:"type"`
	VaultID        string `json:"vaultId"`
	Version        int64  `json:"version"`
	ETag           string `json:"etag"`
	SourceDeviceID string `json:"sourceDeviceId"`
	EventID        string `json:"eventId"`
	Timestamp      int64  `json:"timestamp"`
}

type clientConn struct {
	workspaceID    string
	deviceID       string
	allowedVaultID string
	ws             *websocket.Conn
	send           chan []byte
	closeOnce      sync.Once
}

func (c *clientConn) closeWithCode(code int, reason string) {
	c.closeOnce.Do(func() {
		_ = c.ws.WriteControl(
			websocket.CloseMessage,
			websocket.FormatCloseMessage(code, reason),
			time.Now().Add(2*time.Second),
		)
		_ = c.ws.Close()
		close(c.send)
	})
}

// Hub 管理按 workspace 与 device 索引的轻量级 WebSocket 实时推送连接。
type Hub struct {
	mu              sync.RWMutex
	byWorkspace     map[string]map[*clientConn]struct{}
	byDevice        map[string]map[*clientConn]struct{}
	maxPerDevice    int
	eventSeq        atomic.Int64
}

func NewHub(maxPerDevice int) *Hub {
	if maxPerDevice <= 0 {
		maxPerDevice = 4
	}
	return &Hub{
		byWorkspace:  make(map[string]map[*clientConn]struct{}),
		byDevice:     make(map[string]map[*clientConn]struct{}),
		maxPerDevice: maxPerDevice,
	}
}

func (h *Hub) Register(workspaceID, deviceID, allowedVaultID string, ws *websocket.Conn) *clientConn {
	c := &clientConn{
		workspaceID:    workspaceID,
		deviceID:       deviceID,
		allowedVaultID: allowedVaultID,
		ws:             ws,
		send:           make(chan []byte, 16),
	}

	h.mu.Lock()
	if h.byWorkspace[workspaceID] == nil {
		h.byWorkspace[workspaceID] = make(map[*clientConn]struct{})
	}
	if h.byDevice[deviceID] == nil {
		h.byDevice[deviceID] = make(map[*clientConn]struct{})
	}
	// 超出单设备并发连接上限时踢掉最早的一条旧连接
	if len(h.byDevice[deviceID]) >= h.maxPerDevice {
		for old := range h.byDevice[deviceID] {
			delete(h.byDevice[deviceID], old)
			delete(h.byWorkspace[old.workspaceID], old)
			go old.closeWithCode(websocket.ClosePolicyViolation, "too many connections")
			break
		}
	}
	h.byWorkspace[workspaceID][c] = struct{}{}
	h.byDevice[deviceID][c] = struct{}{}
	h.mu.Unlock()

	go h.writePump(c)
	return c
}

func (h *Hub) Unregister(c *clientConn) {
	h.mu.Lock()
	if set, ok := h.byWorkspace[c.workspaceID]; ok {
		delete(set, c)
		if len(set) == 0 {
			delete(h.byWorkspace, c.workspaceID)
		}
	}
	if set, ok := h.byDevice[c.deviceID]; ok {
		delete(set, c)
		if len(set) == 0 {
			delete(h.byDevice, c.deviceID)
		}
	}
	h.mu.Unlock()
	c.closeWithCode(websocket.CloseNormalClosure, "bye")
}

// BroadcastVaultUpdated 仅在 SQLite 成功提交后广播极轻量事件（~120 字节，零明文）。
func (h *Hub) BroadcastVaultUpdated(workspaceID, vaultID string, version int64, etag, sourceDeviceID string) {
	seq := h.eventSeq.Add(1)
	evt := VaultEvent{
		Type:           "vault.updated",
		VaultID:        vaultID,
		Version:        version,
		ETag:           etag,
		SourceDeviceID: sourceDeviceID,
		EventID:        fmt.Sprintf("evt_%d_%d", version, seq),
		Timestamp:      time.Now().UnixMilli(),
	}
	payload, err := json.Marshal(evt)
	if err != nil {
		return
	}

	h.mu.RLock()
	targets := make([]*clientConn, 0, len(h.byWorkspace[workspaceID]))
	for c := range h.byWorkspace[workspaceID] {
		if c.deviceID == sourceDeviceID {
			continue // 不向触发本次上传的本机回声推送
		}
		if c.allowedVaultID != "" && c.allowedVaultID != vaultID {
			continue // 沿用 HTTP 层按库授权策略：单库受限设备不接收其他密码库的事件通知
		}
		targets = append(targets, c)
	}
	h.mu.RUnlock()

	for _, c := range targets {
		select {
		case c.send <- payload:
		default:
			// 慢客户端直接丢弃缓冲，由客户端 HEAD 对账自动兜底
		}
	}
}

// DisconnectDevice 在设备被吊销后立即强踢该设备所有在线 WebSocket 连接（CloseCode 4401）。
func (h *Hub) DisconnectDevice(deviceID string) int {
	h.mu.Lock()
	conns := make([]*clientConn, 0, len(h.byDevice[deviceID]))
	for c := range h.byDevice[deviceID] {
		conns = append(conns, c)
		delete(h.byWorkspace[c.workspaceID], c)
	}
	delete(h.byDevice, deviceID)
	h.mu.Unlock()

	for _, c := range conns {
		c.closeWithCode(4401, "device revoked")
	}
	return len(conns)
}

func (h *Hub) ActiveConnections() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	total := 0
	for _, set := range h.byWorkspace {
		total += len(set)
	}
	return total
}

func (h *Hub) writePump(c *clientConn) {
	ticker := time.NewTicker(25 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case msg, ok := <-c.send:
			if !ok {
				return
			}
			_ = c.ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if err := c.ws.WriteMessage(websocket.TextMessage, msg); err != nil {
				h.Unregister(c)
				return
			}
		case <-ticker.C:
			_ = c.ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if err := c.ws.WriteMessage(websocket.PingMessage, nil); err != nil {
				h.Unregister(c)
				return
			}
		}
	}
}
