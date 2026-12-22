package httpapi

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"vaultkeep/syncd/internal/blob"
	"vaultkeep/syncd/internal/events"
	"vaultkeep/syncd/internal/store"
)

func makeFakeKdbx(tag string) []byte {
	// KDBX 4.1 合法文件头魔数 (03 d9 a2 9a 67 fb 4b b5 01 00 04 00) + 模拟密文负载
	hdr := []byte{0x03, 0xD9, 0xA2, 0x9A, 0x67, 0xFB, 0x4B, 0xB5, 0x01, 0x00, 0x04, 0x00}
	return append(hdr, []byte("synthetic-encrypted-payload-"+tag)...)
}

func shaHex(b []byte) string {
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

func TestSyncdEndToEndVersioningWebsocketAndRevocation(t *testing.T) {
	tmp := t.TempDir()
	st, err := store.Open(filepath.Join(tmp, "syncd.db"))
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()

	bl, err := blob.New(filepath.Join(tmp, "blobs"), 1024*1024)
	if err != nil {
		t.Fatalf("open blobs: %v", err)
	}
	hub := events.NewHub(4)
	srv := NewServer(st, bl, hub, ServerConfig{DisplayName: "Test-Syncd"})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	// 1. /healthz & /v1/info
	resp, err := http.Get(ts.URL + "/v1/info")
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("info failed: err=%v status=%v", err, resp)
	}
	_ = resp.Body.Close()

	// 2. 签发一次性邀请并注册设备 A（且第二次复用必须失败）
	invA, err := st.CreateInvite(store.DefaultWorkspaceID, "cli", "PC-A", "vault_main", 300)
	if err != nil {
		t.Fatalf("create invite A: %v", err)
	}
	redeemA := func() (*http.Response, map[string]any) {
		body, _ := json.Marshal(map[string]string{
			"inviteCode": invA.InviteCode,
			"deviceName": "Home-PC",
			"platform":   "Windows",
		})
		r, err := http.Post(ts.URL+"/v1/pairings/redeem", "application/json", bytes.NewReader(body))
		if err != nil {
			t.Fatalf("redeem: %v", err)
		}
		defer r.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(r.Body).Decode(&out)
		return r, out
	}
	rA, outA := redeemA()
	if rA.StatusCode != 200 {
		t.Fatalf("expected 200 redeem A, got %d: %v", rA.StatusCode, outA)
	}
	tokenA := outA["accessToken"].(string)

	rReuse, _ := redeemA()
	if rReuse.StatusCode != 401 {
		t.Fatalf("reused invite must fail 401, got %d", rReuse.StatusCode)
	}

	// 3. 设备 A 签发邀请让设备 B 加入
	createInvReq, _ := http.NewRequest("POST", ts.URL+"/v1/pairings/create", strings.NewReader(`{"deviceHint":"Phone-B","vaultId":"vault_main"}`))
	createInvReq.Header.Set("Authorization", "Bearer "+tokenA)
	respInvB, err := http.DefaultClient.Do(createInvReq)
	if err != nil || respInvB.StatusCode != 201 {
		t.Fatalf("create invite B failed: %v %v", err, respInvB)
	}
	var invBResp map[string]any
	_ = json.NewDecoder(respInvB.Body).Decode(&invBResp)
	_ = respInvB.Body.Close()

	bodyB, _ := json.Marshal(map[string]string{
		"inviteCode": invBResp["inviteCode"].(string),
		"deviceName": "Android-Phone",
		"platform":   "Android",
	})
	respRedeemB, err := http.Post(ts.URL+"/v1/pairings/redeem", "application/json", bytes.NewReader(bodyB))
	if err != nil || respRedeemB.StatusCode != 200 {
		t.Fatalf("redeem B failed: %v %v", err, respRedeemB)
	}
	var outB map[string]any
	_ = json.NewDecoder(respRedeemB.Body).Decode(&outB)
	_ = respRedeemB.Body.Close()
	tokenB := outB["accessToken"].(string)
	deviceB := outB["deviceId"].(string)

	// 4. 设备 B 建立 WebSocket 实时监听
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/v1/events"
	wsHdr := http.Header{}
	wsHdr.Set("Authorization", "Bearer "+tokenB)
	wsB, _, err := websocket.DefaultDialer.Dial(wsURL, wsHdr)
	if err != nil {
		t.Fatalf("ws dial B failed: %v", err)
	}
	defer wsB.Close()

	// 5. 条件写校验：缺条件头 -> 428；垃圾魔数 -> 400；If-None-Match: * -> 201 v1
	v1 := makeFakeKdbx("v1")
	putReq := func(tok string, data []byte, ifMatch, ifNoneMatch, idemKey string) *http.Response {
		req, _ := http.NewRequest("PUT", ts.URL+"/v1/vaults/vault_main/content", bytes.NewReader(data))
		req.Header.Set("Authorization", "Bearer "+tok)
		req.Header.Set("X-Vault-Sha256", shaHex(data))
		if ifMatch != "" {
			req.Header.Set("If-Match", ifMatch)
		}
		if ifNoneMatch != "" {
			req.Header.Set("If-None-Match", ifNoneMatch)
		}
		if idemKey != "" {
			req.Header.Set("Idempotency-Key", idemKey)
		}
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("put failed: %v", err)
		}
		return r
	}

	if r := putReq(tokenA, []byte("not-a-kdbx-file-at-all"), "", "*", "k0"); r.StatusCode != 400 {
		t.Fatalf("invalid magic expected 400, got %d", r.StatusCode)
	}
	if r := putReq(tokenA, v1, "", "", "k1-no-cond"); r.StatusCode != 428 {
		t.Fatalf("missing precondition expected 428, got %d", r.StatusCode)
	}
	rV1 := putReq(tokenA, v1, "", "*", "idem-v1")
	if rV1.StatusCode != 201 {
		t.Fatalf("v1 expected 201, got %d", rV1.StatusCode)
	}
	etag1 := rV1.Header.Get("ETag")
	_ = rV1.Body.Close()

	// 设备 B 应该在 2 秒内收到 WebSocket v1 推送事件！
	_ = wsB.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, msgBytes, err := wsB.ReadMessage()
	if err != nil {
		t.Fatalf("device B did not receive ws event: %v", err)
	}
	var evt events.VaultEvent
	if err := json.Unmarshal(msgBytes, &evt); err != nil || evt.Version != 1 || evt.VaultID != "vault_main" {
		t.Fatalf("unexpected ws event: %s", string(msgBytes))
	}

	// 5.5 设备 B 上报伪造版本/错误 ETag 必须被拒，上报合法 v1 回执成功并校验 /status
	badVerAck, _ := http.NewRequest("POST", ts.URL+"/v1/vaults/vault_main/ack", strings.NewReader(`{"version":999,"etag":"\"v999-fake\""}`))
	badVerAck.Header.Set("Authorization", "Bearer "+tokenB)
	if rBadAck, err := http.DefaultClient.Do(badVerAck); err != nil || rBadAck.StatusCode != 404 {
		t.Fatalf("fabricated version ack must fail 404, got err=%v status=%v", err, rBadAck)
	}
	badEtagAck, _ := http.NewRequest("POST", ts.URL+"/v1/vaults/vault_main/ack", strings.NewReader(`{"version":1,"etag":"\"v1-wrong\""}`))
	badEtagAck.Header.Set("Authorization", "Bearer "+tokenB)
	if rBadEtag, err := http.DefaultClient.Do(badEtagAck); err != nil || rBadEtag.StatusCode != 409 {
		t.Fatalf("mismatched etag ack must fail 409, got err=%v status=%v", err, rBadEtag)
	}

	// 5.6 权限隔离校验：普通同步设备 B 禁止跨库访问其他 vault，也禁止签发配对、吊销他机或接收其他库的 WS 事件
	crossVaultReq, _ := http.NewRequest("GET", ts.URL+"/v1/vaults/vault_other/content", nil)
	crossVaultReq.Header.Set("Authorization", "Bearer "+tokenB)
	if rCross, err := http.DefaultClient.Do(crossVaultReq); err != nil || rCross.StatusCode != 403 {
		t.Fatalf("ordinary device cross-vault read must fail 403, got err=%v status=%v", err, rCross)
	}
	otherPutReq, _ := http.NewRequest("PUT", ts.URL+"/v1/vaults/vault_other/content", bytes.NewReader(makeFakeKdbx("other-v1")))
	otherPutReq.Header.Set("Authorization", "Bearer "+tokenA)
	otherPutReq.Header.Set("If-None-Match", "*")
	otherPutReq.Header.Set("Idempotency-Key", "idem-other-v1")
	if rOtherPut, err := http.DefaultClient.Do(otherPutReq); err != nil || rOtherPut.StatusCode != 201 {
		t.Fatalf("admin device put vault_other failed: err=%v status=%v", err, rOtherPut)
	} else {
		_ = rOtherPut.Body.Close()
	}
	_ = wsB.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
	if _, leakedMsg, err := wsB.ReadMessage(); err == nil {
		t.Fatalf("vault-scoped device B must not receive WS event for vault_other: %s", string(leakedMsg))
	}
	bMintReq, _ := http.NewRequest("POST", ts.URL+"/v1/pairings/create", strings.NewReader(`{"deviceHint":"Evil"}`))
	bMintReq.Header.Set("Authorization", "Bearer "+tokenB)
	if rBMint, err := http.DefaultClient.Do(bMintReq); err != nil || rBMint.StatusCode != 403 {
		t.Fatalf("ordinary device pairing creation must fail 403, got err=%v status=%v", err, rBMint)
	}
	bRevokeReq, _ := http.NewRequest("DELETE", ts.URL+"/v1/devices/"+outA["deviceId"].(string), nil)
	bRevokeReq.Header.Set("Authorization", "Bearer "+tokenB)
	if rBRevoke, err := http.DefaultClient.Do(bRevokeReq); err != nil || rBRevoke.StatusCode != 403 {
		t.Fatalf("ordinary device revoke must fail 403, got err=%v status=%v", err, rBRevoke)
	}

	ackReq, _ := http.NewRequest("POST", ts.URL+"/v1/vaults/vault_main/ack", strings.NewReader(`{"version":1,"etag":"`+strings.ReplaceAll(etag1, `"`, `\"`)+`"}`))
	ackReq.Header.Set("Authorization", "Bearer "+tokenB)
	rAck, err := http.DefaultClient.Do(ackReq)
	if err != nil || rAck.StatusCode != 200 {
		t.Fatalf("device B ack failed: %v %v", err, rAck)
	}
	_ = rAck.Body.Close()

	statusReq, _ := http.NewRequest("GET", ts.URL+"/v1/vaults/vault_main/status", nil)
	statusReq.Header.Set("Authorization", "Bearer "+tokenA)
	rStatus, err := http.DefaultClient.Do(statusReq)
	if err != nil || rStatus.StatusCode != 200 {
		t.Fatalf("status request failed: %v %v", err, rStatus)
	}
	var stOut store.VaultSyncStatus
	if err := json.NewDecoder(rStatus.Body).Decode(&stOut); err != nil {
		t.Fatalf("decode status: %v", err)
	}
	_ = rStatus.Body.Close()
	if stOut.CurrentVersion != 1 || len(stOut.Devices) != 2 || len(stOut.RecentVersions) != 1 {
		t.Fatalf("unexpected status payload: %+v", stOut)
	}
	for _, d := range stOut.Devices {
		if d.AckedVersion != 1 {
			t.Fatalf("expected all devices acked v1, got %+v", d)
		}
	}

	// 6. 幂等重放 -> 原样返回 201；同 Idempotency-Key 换内容 -> 409；过时 If-Match -> 412
	if r := putReq(tokenA, v1, "", "*", "idem-v1"); r.StatusCode != 201 {
		t.Fatalf("idempotency replay expected 201, got %d", r.StatusCode)
	}
	v2 := makeFakeKdbx("v2")
	if r := putReq(tokenA, v2, etag1, "", "idem-v1"); r.StatusCode != 409 {
		t.Fatalf("reused idem key with diff body expected 409, got %d", r.StatusCode)
	}
	if r := putReq(tokenA, v2, `"v99-stale"`, "", "idem-v2-stale"); r.StatusCode != 412 {
		t.Fatalf("stale If-Match expected 412, got %d", r.StatusCode)
	}
	rV2 := putReq(tokenA, v2, etag1, "", "idem-v2")
	if rV2.StatusCode != 200 {
		t.Fatalf("v2 expected 200, got %d", rV2.StatusCode)
	}
	_ = rV2.Body.Close()

	// 7. 设备 A 吊销设备 B -> 设备 B 的 WebSocket 被立刻踢断且 REST 请求返 401
	delReq, _ := http.NewRequest("DELETE", ts.URL+"/v1/devices/"+deviceB, nil)
	delReq.Header.Set("Authorization", "Bearer "+tokenA)
	respDel, err := http.DefaultClient.Do(delReq)
	if err != nil || respDel.StatusCode != 200 {
		t.Fatalf("revoke B failed: %v %v", err, respDel)
	}
	_ = respDel.Body.Close()

	// 验证设备 B 后续请求直接 401
	checkB, _ := http.NewRequest("GET", ts.URL+"/v1/vaults", nil)
	checkB.Header.Set("Authorization", "Bearer "+tokenB)
	rAfterRevoke, _ := http.DefaultClient.Do(checkB)
	if rAfterRevoke.StatusCode != 401 {
		t.Fatalf("revoked device B expected 401, got %d", rAfterRevoke.StatusCode)
	}
	_ = rAfterRevoke.Body.Close()

	// 验证设备 A 仍可正常下载 v2
	getA, _ := http.NewRequest("GET", ts.URL+"/v1/vaults/vault_main/content", nil)
	getA.Header.Set("Authorization", "Bearer "+tokenA)
	rGetA, err := http.DefaultClient.Do(getA)
	if err != nil || rGetA.StatusCode != 200 {
		t.Fatalf("device A get v2 failed: %v %v", err, rGetA)
	}
	gotV2, _ := io.ReadAll(rGetA.Body)
	_ = rGetA.Body.Close()
	if !bytes.Equal(gotV2, v2) {
		t.Fatalf("downloaded v2 mismatch")
	}

	// 8. 设备管理：重命名设备 A、拒绝删除自身、永久删除已吊销设备 B、并批量清理其余已吊销设备
	deviceA := outA["deviceId"].(string)
	renameA, _ := http.NewRequest("PATCH", ts.URL+"/v1/devices/"+deviceA, strings.NewReader(`{"name":"主力台式机"}`))
	renameA.Header.Set("Authorization", "Bearer "+tokenA)
	rRenameA, err := http.DefaultClient.Do(renameA)
	if err != nil || rRenameA.StatusCode != 200 {
		t.Fatalf("rename device A failed: %v %v", err, rRenameA)
	}
	_ = rRenameA.Body.Close()

	// 禁止删除当前自身设备
	purgeSelf, _ := http.NewRequest("DELETE", ts.URL+"/v1/devices/"+deviceA+"?purge=true", nil)
	purgeSelf.Header.Set("Authorization", "Bearer "+tokenA)
	if rSelf, err := http.DefaultClient.Do(purgeSelf); err != nil || rSelf.StatusCode != 400 {
		t.Fatalf("purging self must fail 400, got err=%v status=%v", err, rSelf)
	}

	// 彻底删除已吊销的设备 B（验证 FK 关联清理干净且 versions 历史仍在）
	purgeB, _ := http.NewRequest("DELETE", ts.URL+"/v1/devices/"+deviceB+"?purge=true", nil)
	purgeB.Header.Set("Authorization", "Bearer "+tokenA)
	if rPurgeB, err := http.DefaultClient.Do(purgeB); err != nil || rPurgeB.StatusCode != 200 {
		t.Fatalf("purge revoked device B failed: err=%v status=%v", err, rPurgeB)
	} else {
		_ = rPurgeB.Body.Close()
	}

	// 再接入并吊销设备 C，然后验证批量清理 ?revoked=true
	invC, err := st.CreateInvite(store.DefaultWorkspaceID, deviceA, "Old-Phone", "vault_main", 300)
	if err != nil {
		t.Fatalf("create invite C: %v", err)
	}
	devC, _, _, err := st.RedeemInvite(invC.InviteCode, "Old-Phone", "Android")
	if err != nil {
		t.Fatalf("redeem C: %v", err)
	}
	if ok, err := st.RevokeDevice(store.DefaultWorkspaceID, devC.ID); err != nil || !ok {
		t.Fatalf("revoke C failed: %v %v", ok, err)
	}

	bulkPurge, _ := http.NewRequest("DELETE", ts.URL+"/v1/devices?revoked=true", nil)
	bulkPurge.Header.Set("Authorization", "Bearer "+tokenA)
	rBulk, err := http.DefaultClient.Do(bulkPurge)
	if err != nil || rBulk.StatusCode != 200 {
		t.Fatalf("bulk purge revoked failed: err=%v status=%v", err, rBulk)
	}
	var bulkOut map[string]any
	_ = json.NewDecoder(rBulk.Body).Decode(&bulkOut)
	_ = rBulk.Body.Close()
	if int(bulkOut["purged"].(float64)) != 1 {
		t.Fatalf("expected 1 purged revoked device, got %+v", bulkOut)
	}

	// 最终仅剩更名后的设备 A，且历史版本记录完好
	listReq, _ := http.NewRequest("GET", ts.URL+"/v1/devices", nil)
	listReq.Header.Set("Authorization", "Bearer "+tokenA)
	rList, err := http.DefaultClient.Do(listReq)
	if err != nil || rList.StatusCode != 200 {
		t.Fatalf("list devices after purge failed: %v %v", err, rList)
	}
	var listOut struct {
		Devices []store.Device `json:"devices"`
	}
	_ = json.NewDecoder(rList.Body).Decode(&listOut)
	_ = rList.Body.Close()
	if len(listOut.Devices) != 1 || listOut.Devices[0].ID != deviceA || listOut.Devices[0].Name != "主力台式机" {
		t.Fatalf("unexpected devices after management ops: %+v", listOut.Devices)
	}
}

// TestDevicesBulkPurgeScopes 校验 DELETE /v1/devices?revoked=true 的三种范围（ids / vaultId / 全空间）
// 返回的 purged 计数准确，且绝不误删活跃设备、其他库设备或未列出的已吊销设备。
func TestDevicesBulkPurgeScopes(t *testing.T) {
	tmp := t.TempDir()
	st, err := store.Open(filepath.Join(tmp, "syncd.db"))
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()

	bl, err := blob.New(filepath.Join(tmp, "blobs"), 1024*1024)
	if err != nil {
		t.Fatalf("open blobs: %v", err)
	}
	srv := NewServer(st, bl, events.NewHub(4), ServerConfig{DisplayName: "Bulk-Purge"})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	enroll := func(createdBy, name, vaultHint string) (store.Device, string) {
		inv, err := st.CreateInvite(store.DefaultWorkspaceID, createdBy, name, vaultHint, 300)
		if err != nil {
			t.Fatalf("create invite %s: %v", name, err)
		}
		dev, token, _, err := st.RedeemInvite(inv.InviteCode, name, "test")
		if err != nil {
			t.Fatalf("redeem %s: %v", name, err)
		}
		return dev, token
	}
	revoke := func(deviceID string) {
		t.Helper()
		ok, err := st.RevokeDevice(store.DefaultWorkspaceID, deviceID)
		if err != nil || !ok {
			t.Fatalf("revoke %s: ok=%v err=%v", deviceID, ok, err)
		}
	}
	bulkDelete := func(token, query string) (int, float64) {
		t.Helper()
		req, err := http.NewRequest("DELETE", ts.URL+"/v1/devices"+query, nil)
		if err != nil {
			t.Fatalf("build request: %v", err)
		}
		req.Header.Set("Authorization", "Bearer "+token)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("delete %s: %v", query, err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		purged, _ := out["purged"].(float64)
		return resp.StatusCode, purged
	}
	listIDs := func(token string) map[string]store.Device {
		t.Helper()
		req, _ := http.NewRequest("GET", ts.URL+"/v1/devices", nil)
		req.Header.Set("Authorization", "Bearer "+token)
		resp, err := http.DefaultClient.Do(req)
		if err != nil || resp.StatusCode != 200 {
			t.Fatalf("list devices failed: err=%v status=%v", err, resp)
		}
		defer resp.Body.Close()
		var out struct {
			Devices []store.Device `json:"devices"`
		}
		_ = json.NewDecoder(resp.Body).Decode(&out)
		m := make(map[string]store.Device, len(out.Devices))
		for _, d := range out.Devices {
			m[d.ID] = d
		}
		return m
	}

	admin, adminToken := enroll("cli", "admin", "")
	alphaRevoked, _ := enroll(admin.ID, "alpha-revoked", "alpha")
	alphaActive, alphaActiveToken := enroll(admin.ID, "alpha-active", "alpha")
	betaRevoked, _ := enroll(admin.ID, "beta-revoked", "beta")
	revoke(alphaRevoked.ID)
	revoke(betaRevoked.ID)

	// 参数校验：ids 存在但全部为空 -> 400；非管理员设备 -> 403。
	if status, _ := bulkDelete(adminToken, "?revoked=true&ids="); status != 400 {
		t.Fatalf("empty ids must be rejected with 400, got %d", status)
	}
	if status, _ := bulkDelete(adminToken, "?revoked=true&ids=%20,%20"); status != 400 {
		t.Fatalf("blank ids must be rejected with 400, got %d", status)
	}
	if status, _ := bulkDelete(alphaActiveToken, "?revoked=true&ids="+alphaRevoked.ID); status != 403 {
		t.Fatalf("non-manage device bulk purge must fail 403, got %d", status)
	}
	if _, ok := listIDs(adminToken)[alphaRevoked.ID]; !ok {
		t.Fatalf("rejected requests must not purge anything")
	}

	// 1) 显式 ids：重复与空白被忽略，活跃设备与未列出的已吊销设备必须保留。
	status, purged := bulkDelete(adminToken, "?revoked=true&ids="+alphaRevoked.ID+",%20,"+alphaRevoked.ID+","+alphaActive.ID)
	if status != 200 || purged != 1 {
		t.Fatalf("ids purge expected 200/1, got %d/%v", status, purged)
	}
	devices := listIDs(adminToken)
	if _, ok := devices[alphaRevoked.ID]; ok {
		t.Fatalf("listed revoked device must be purged")
	}
	if _, ok := devices[alphaActive.ID]; !ok {
		t.Fatalf("active device must survive ids purge")
	}
	if _, ok := devices[betaRevoked.ID]; !ok {
		t.Fatalf("unlisted revoked device must survive ids purge")
	}

	// 2) 按 vaultId：只清理该库的已吊销设备，其他库的已吊销设备与活跃设备保持原样。
	alphaRevoked2, _ := enroll(admin.ID, "alpha-revoked-2", "alpha")
	revoke(alphaRevoked2.ID)

	status, purged = bulkDelete(adminToken, "?revoked=true&vaultId=alpha")
	if status != 200 || purged != 1 {
		t.Fatalf("vaultId purge expected 200/1, got %d/%v", status, purged)
	}
	devices = listIDs(adminToken)
	if _, ok := devices[alphaRevoked2.ID]; ok {
		t.Fatalf("revoked alpha device must be purged by vaultId")
	}
	if _, ok := devices[betaRevoked.ID]; !ok {
		t.Fatalf("revoked beta device must survive alpha-scoped purge")
	}
	if _, ok := devices[alphaActive.ID]; !ok {
		t.Fatalf("active alpha device must survive alpha-scoped purge")
	}
	if len(devices) != 3 {
		t.Fatalf("expected admin + alpha-active + beta-revoked, got %d devices", len(devices))
	}

	// 3) 无 ids / vaultId：清理整个工作空间的已吊销设备，活跃设备保持在线。
	status, purged = bulkDelete(adminToken, "?revoked=true")
	if status != 200 || purged != 1 {
		t.Fatalf("workspace purge expected 200/1, got %d/%v", status, purged)
	}
	devices = listIDs(adminToken)
	if len(devices) != 2 {
		t.Fatalf("expected admin + alpha-active to remain, got %d devices", len(devices))
	}
	if _, ok := devices[admin.ID]; !ok {
		t.Fatalf("admin device must never be purged")
	}
	if _, ok := devices[alphaActive.ID]; !ok {
		t.Fatalf("active device must never be purged")
	}
}

// TestMultiAdminPairingAndRoleManagement 校验：
// 1. vkadmin CLI 签发的邀请在已有活跃设备时也能获得管理员权限；
// 2. 管理员签发配对码支持可选 grantManage=true/false；
// 3. 管理员可通过 PATCH /v1/devices/{id} 提升/取消其他设备的管理员权限，并保护最后一台活跃管理员；
// 4. 非管理员设备不可调整角色，已吊销设备不可调整角色，GET /v1/devices 返回准确角色与 currentDeviceIsAdmin。
func TestMultiAdminPairingAndRoleManagement(t *testing.T) {
	tmp := t.TempDir()
	st, err := store.Open(filepath.Join(tmp, "syncd.db"))
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()

	bl, err := blob.New(filepath.Join(tmp, "blobs"), 1024*1024)
	if err != nil {
		t.Fatalf("open blobs: %v", err)
	}
	srv := NewServer(st, bl, events.NewHub(4), ServerConfig{DisplayName: "Multi-Admin-Test"})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	redeem := func(inviteCode, name, platform string) (string, string, bool) {
		t.Helper()
		body, _ := json.Marshal(map[string]string{
			"inviteCode": inviteCode,
			"deviceName": name,
			"platform":   platform,
		})
		resp, err := http.Post(ts.URL+"/v1/pairings/redeem", "application/json", bytes.NewReader(body))
		if err != nil || resp.StatusCode != 200 {
			t.Fatalf("redeem %s failed: err=%v resp=%v", name, err, resp)
		}
		defer resp.Body.Close()
		var out struct {
			DeviceID    string `json:"deviceId"`
			AccessToken string `json:"accessToken"`
			IsAdmin     bool   `json:"isAdmin"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
			t.Fatalf("decode redeem %s: %v", name, err)
		}
		return out.DeviceID, out.AccessToken, out.IsAdmin
	}

	createInvite := func(token, hint, vaultID string, grantManage bool) (int, string) {
		t.Helper()
		payload, _ := json.Marshal(map[string]any{
			"deviceHint":  hint,
			"vaultId":     vaultID,
			"grantManage": grantManage,
		})
		req, _ := http.NewRequest("POST", ts.URL+"/v1/pairings/create", bytes.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+token)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("create invite %s: %v", hint, err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		code, _ := out["inviteCode"].(string)
		return resp.StatusCode, code
	}

	setRole := func(token, deviceID string, isAdmin bool) int {
		t.Helper()
		body, _ := json.Marshal(map[string]any{"isAdmin": isAdmin})
		req, _ := http.NewRequest("PATCH", ts.URL+"/v1/devices/"+deviceID, bytes.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+token)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("setRole %s: %v", deviceID, err)
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}

	// 1. 首台管理员设备接入
	inv1, err := st.CreateInvite(store.DefaultWorkspaceID, "cli", "PC-Admin", "vault_main", 300)
	if err != nil {
		t.Fatalf("create invite 1: %v", err)
	}
	admin1ID, admin1Tok, admin1IsAdmin := redeem(inv1.InviteCode, "PC-Admin", "Windows")
	if !admin1IsAdmin {
		t.Fatalf("first device must be admin")
	}

	// 2. 在已有活跃设备时，vkadmin CLI 签发的邀请也必须授予管理员权限
	invVk, err := st.CreateInviteWithRole(store.DefaultWorkspaceID, "vkadmin", "CLI-Phone", "vault_main", 300, true)
	if err != nil {
		t.Fatalf("create vkadmin invite: %v", err)
	}
	cliDevID, cliTok, cliIsAdmin := redeem(invVk.InviteCode, "CLI-Phone", "Android")
	if !cliIsAdmin {
		t.Fatalf("vkadmin invite must grant admin even when activeCount > 0")
	}
	if status, _ := createInvite(cliTok, "Check", "vault_main", false); status != 201 {
		t.Fatalf("vkadmin-enrolled admin must be able to create invites, got %d", status)
	}

	// 3. 管理员签发普通配对码（grantManage=false）-> 普通手机无权签发或调整角色
	stCode, memberInv := createInvite(admin1Tok, "Member-Phone", "vault_main", false)
	if stCode != 201 {
		t.Fatalf("expected 201 for member invite, got %d", stCode)
	}
	memberID, memberTok, memberIsAdmin := redeem(memberInv, "Member-Phone", "Android")
	if memberIsAdmin {
		t.Fatalf("member invite must not grant admin")
	}
	if status, _ := createInvite(memberTok, "Blocked", "vault_main", false); status != 403 {
		t.Fatalf("member device must get 403 on createInvite, got %d", status)
	}
	if status := setRole(memberTok, memberID, true); status != 403 {
		t.Fatalf("member device must get 403 on setRole, got %d", status)
	}

	// 4. 管理员将普通手机提权为管理员 -> 手机立即可签发新设备配对码（含 grantManage=true）
	if status := setRole(admin1Tok, memberID, true); status != 200 {
		t.Fatalf("promoting member device expected 200, got %d", status)
	}
	stCode, admin3Inv := createInvite(memberTok, "Second-Admin", "vault_main", true)
	if stCode != 201 {
		t.Fatalf("promoted phone must be able to create admin invite, got %d", stCode)
	}
	admin3ID, admin3Tok, admin3IsAdmin := redeem(admin3Inv, "Second-Admin", "Windows")
	if !admin3IsAdmin {
		t.Fatalf("grantManage=true invite must create admin device")
	}

	// 5. GET /v1/devices 返回 currentDeviceIsAdmin 与逐设备 isAdmin/scope
	listReq, _ := http.NewRequest("GET", ts.URL+"/v1/devices", nil)
	listReq.Header.Set("Authorization", "Bearer "+memberTok)
	rList, err := http.DefaultClient.Do(listReq)
	if err != nil || rList.StatusCode != 200 {
		t.Fatalf("list devices failed: err=%v resp=%v", err, rList)
	}
	var listOut struct {
		CurrentDeviceIsAdmin bool           `json:"currentDeviceIsAdmin"`
		Devices              []store.Device `json:"devices"`
	}
	if err := json.NewDecoder(rList.Body).Decode(&listOut); err != nil {
		t.Fatalf("decode list devices: %v", err)
	}
	_ = rList.Body.Close()
	if !listOut.CurrentDeviceIsAdmin {
		t.Fatalf("expected currentDeviceIsAdmin=true for promoted phone")
	}
	adminCount := 0
	for _, d := range listOut.Devices {
		if d.IsAdmin {
			adminCount++
		}
	}
	if adminCount != 4 {
		t.Fatalf("expected 4 admin devices, got %d (%+v)", adminCount, listOut.Devices)
	}

	// 6. 降级多余管理员，验证降级后立刻失去签发权限，且最后一台管理员禁止降级（409）
	if status := setRole(memberTok, cliDevID, false); status != 200 {
		t.Fatalf("demote cliDev expected 200, got %d", status)
	}
	if status := setRole(memberTok, admin3ID, false); status != 200 {
		t.Fatalf("demote admin3 expected 200, got %d", status)
	}
	if status := setRole(memberTok, admin1ID, false); status != 200 {
		t.Fatalf("demote admin1 expected 200, got %d", status)
	}
	if status, _ := createInvite(admin3Tok, "AfterDemote", "vault_main", false); status != 403 {
		t.Fatalf("demoted device must get 403 on createInvite, got %d", status)
	}
	if status := setRole(memberTok, memberID, false); status != 409 {
		t.Fatalf("demoting last active admin must fail 409, got %d", status)
	}

	// 7. 已吊销设备不可调整权限（400）
	if ok, err := st.RevokeDevice(store.DefaultWorkspaceID, admin3ID); err != nil || !ok {
		t.Fatalf("revoke admin3: ok=%v err=%v", ok, err)
	}
	if status := setRole(memberTok, admin3ID, true); status != 400 {
		t.Fatalf("modifying role of revoked device must fail 400, got %d", status)
	}
}
