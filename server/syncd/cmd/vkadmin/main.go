package main

import (
	"crypto/sha256"
	"encoding/hex"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"vaultkeep/syncd/internal/blob"
	"vaultkeep/syncd/internal/httpapi"
	"vaultkeep/syncd/internal/store"
	"vaultkeep/syncd/internal/tlsutil"
)

func main() {
	if len(os.Args) < 2 {
		printUsage()
		os.Exit(1)
	}

	subcmd := os.Args[1]
	fs := flag.NewFlagSet(subcmd, flag.ExitOnError)
	dataDir := fs.String("data-dir", "/opt/vaultkeep-syncd/data", "syncd data directory")
	publicURL := fs.String("public-url", "https://your-server.example.com:18443", "public or Tailscale server URL")
	certHosts := fs.String("cert-hosts", "your-server.example.com", "comma-separated IPs/hostnames for TLS cert")
	deviceHint := fs.String("device-hint", "主设备", "device name hint for invite")
	vaultID := fs.String("vault-id", "", "optional target vaultId")
	grantAdmin := fs.Bool("admin", true, "grant admin (manage) permission for vkadmin invite")
	ttl := fs.Int64("ttl", 900, "invite TTL in seconds")
	backupDest := fs.String("dest", "/var/backups/vaultkeep-syncd", "backup destination directory")
	keepSnapshots := fs.Int("keep", 24, "number of consistent snapshots to retain")
	_ = fs.Parse(os.Args[2:])

	dbPath := filepath.Join(*dataDir, "syncd.db")
	blobDir := filepath.Join(*dataDir, "blobs")
	certPath := filepath.Join(*dataDir, "certs", "server.crt")
	keyPath := filepath.Join(*dataDir, "certs", "server.key")

	st, err := store.Open(dbPath)
	if err != nil {
		log.Fatalf("open store: %v", err)
	}
	defer st.Close()

	switch subcmd {
	case "init":
		pin, err := tlsutil.EnsureSelfSignedCert(certPath, keyPath, strings.Split(*certHosts, ","))
		if err != nil {
			log.Fatalf("ensure cert: %v", err)
		}
		serverID, name, _ := st.GetServerMeta()
		fmt.Printf("INIT_OK\n")
		fmt.Printf("serverId=%s\n", serverID)
		fmt.Printf("displayName=%s\n", name)
		fmt.Printf("tlsCertSha256Pin=%s\n", pin)

	case "invite":
		pin, _ := tlsutil.ComputeCertSHA256Pin(certPath)
		creator := "vkadmin"
		if !*grantAdmin {
			creator = "vkadmin-member"
		}
		inv, err := st.CreateInviteWithRole(store.DefaultWorkspaceID, creator, *deviceHint, *vaultID, *ttl, *grantAdmin)
		if err != nil {
			log.Fatalf("create invite: %v", err)
		}
		bundle, err := httpapi.EncodePairingBundle(httpapi.PairingBundle{
			BaseURL:          strings.TrimRight(*publicURL, "/"),
			TLSCertSHA256Pin: pin,
			InviteCode:       inv.InviteCode,
			VaultID:          inv.VaultID,
			ExpiresAt:        inv.ExpiresAt,
		})
		if err != nil {
			log.Fatalf("encode bundle: %v", err)
		}
		fmt.Printf("INVITE_CODE=%s\n", inv.InviteCode)
		fmt.Printf("GRANT_ADMIN=%v\n", *grantAdmin)
		fmt.Printf("TLS_CERT_PIN=%s\n", pin)
		fmt.Printf("EXPIRES_AT=%s\n", time.UnixMilli(inv.ExpiresAt).Format(time.RFC3339))
		fmt.Printf("PAIRING_BUNDLE=%s\n", bundle)

	case "list-devices":
		devices, err := st.ListDevices(store.DefaultWorkspaceID, "")
		if err != nil {
			log.Fatalf("list devices: %v", err)
		}
		for _, d := range devices {
			status := "ACTIVE"
			if d.RevokedAt != nil {
				status = "REVOKED"
			}
			role := "MEMBER"
			if d.IsAdmin {
				role = "ADMIN"
			}
			fmt.Printf("%s\t%s\t%s\t%s\t%s\tscope=%s\tlastSeen=%s\n", d.ID, status, role, d.Platform, d.Name, d.Scope, time.UnixMilli(d.LastSeenAt).Format(time.RFC3339))
		}

	case "set-role":
		args := fs.Args()
		if len(args) < 2 {
			log.Fatalf("usage: vkadmin set-role [flags] <deviceId> <admin|member>")
		}
		roleArg := strings.ToLower(strings.TrimSpace(args[1]))
		var makeAdmin bool
		switch roleArg {
		case "admin", "manage":
			makeAdmin = true
		case "member", "normal", "device":
			makeAdmin = false
		default:
			log.Fatalf("invalid role %q: expected admin or member", args[1])
		}
		updated, err := st.SetDeviceManageRole(store.DefaultWorkspaceID, args[0], makeAdmin)
		if err != nil {
			log.Fatalf("set-role failed: %v", err)
		}
		fmt.Printf("updated=true deviceId=%s isAdmin=%v scope=%s\n", updated.ID, updated.IsAdmin, updated.Scope)

	case "revoke-device":
		args := fs.Args()
		if len(args) < 1 {
			log.Fatalf("usage: vkadmin revoke-device [flags] <deviceId>")
		}
		ok, err := st.RevokeDevice(store.DefaultWorkspaceID, args[0])
		if err != nil {
			log.Fatalf("revoke failed: %v", err)
		}
		fmt.Printf("revoked=%v deviceId=%s\n", ok, args[0])

	case "delete-device":
		args := fs.Args()
		if len(args) < 1 {
			log.Fatalf("usage: vkadmin delete-device [flags] <deviceId>")
		}
		ok, err := st.PurgeDevice(store.DefaultWorkspaceID, args[0])
		if err != nil {
			log.Fatalf("delete failed: %v", err)
		}
		fmt.Printf("deleted=%v deviceId=%s\n", ok, args[0])

	case "purge-revoked":
		n, err := st.PurgeRevokedDevices(store.DefaultWorkspaceID)
		if err != nil {
			log.Fatalf("purge revoked failed: %v", err)
		}
		fmt.Printf("purged_revoked=%d\n", n)

	case "backup":
		runConsistentBackup(st, blobDir, *backupDest, *keepSnapshots)

	default:
		printUsage()
		os.Exit(1)
	}
}

func runConsistentBackup(st *store.Store, blobDir, destRoot string, keep int) {
	stamp := time.Now().Format("20060102_150405")
	snapDir := filepath.Join(destRoot, "snap_"+stamp)
	sharedBlobsDir := filepath.Join(destRoot, "blobs")
	if err := os.MkdirAll(snapDir, 0o700); err != nil {
		log.Fatalf("mkdir snap: %v", err)
	}
	if err := os.MkdirAll(sharedBlobsDir, 0o700); err != nil {
		log.Fatalf("mkdir blobs: %v", err)
	}

	// 1. SQLite VACUUM INTO 在线一致性快照
	snapDB := filepath.Join(snapDir, "syncd.db")
	if err := st.BackupDatabaseTo(snapDB); err != nil {
		log.Fatalf("sqlite backup failed: %v", err)
	}

	// 2. 复制并逐一校验该快照引用的不可变密文对象（按内容哈希去重复用）
	hashes, err := st.ListReferencedBlobHashes()
	if err != nil {
		log.Fatalf("list blobs: %v", err)
	}
	bl, err := blob.New(blobDir, 20*1024*1024)
	if err != nil {
		log.Fatalf("open blob dir: %v", err)
	}
	verified := 0
	for _, h := range hashes {
		dst := filepath.Join(sharedBlobsDir, h+".kdbx")
		needCopy := false
		if _, err := os.Stat(dst); err != nil {
			needCopy = true
		} else if err := verifyFileSHA256(dst, h); err != nil {
			// 已存在的目标备份块损坏或摘要不符，先删除并从源密文重新拷贝校验，绝不盲目记为已验真（C09）
			log.Printf("warning: existing backup blob %s failed sha256 verification (%v), re-copying", h, err)
			_ = os.Remove(dst)
			needCopy = true
		}
		if needCopy {
			if err := copyAndVerifyFile(bl.PathForHash(h), dst, h); err != nil {
				log.Fatalf("backup blob %s failed: %v", h, err)
			}
		}
		verified++
	}

	// 3. 滚动清理旧快照目录
	entries, _ := os.ReadDir(destRoot)
	var snaps []string
	for _, e := range entries {
		if e.IsDir() && strings.HasPrefix(e.Name(), "snap_") {
			snaps = append(snaps, e.Name())
		}
	}
	sort.Sort(sort.Reverse(sort.StringSlice(snaps)))
	if keep > 0 && len(snaps) > keep {
		for _, old := range snaps[keep:] {
			_ = os.RemoveAll(filepath.Join(destRoot, old))
		}
	}

	fmt.Printf("BACKUP_OK dir=%s verified_blobs=%d retained_snaps=%d\n", snapDir, verified, min(len(snaps), keep))
}

func copyAndVerifyFile(srcPath, dstPath, expectedHash string) error {
	src, err := os.Open(srcPath)
	if err != nil {
		return err
	}
	defer src.Close()

	tmp := dstPath + ".tmp"
	dst, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o400)
	if err != nil {
		return err
	}
	hasher := sha256.New()
	if _, err := io.Copy(io.MultiWriter(dst, hasher), src); err != nil {
		_ = dst.Close()
		_ = os.Remove(tmp)
		return err
	}
	_ = dst.Sync()
	_ = dst.Close()

	actual := hex.EncodeToString(hasher.Sum(nil))
	if actual != strings.ToLower(expectedHash) {
		_ = os.Remove(tmp)
		return fmt.Errorf("sha256 mismatch: expected=%s actual=%s", expectedHash, actual)
	}
	return os.Rename(tmp, dstPath)
}

func verifyFileSHA256(path, expectedHash string) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	hasher := sha256.New()
	if _, err := io.Copy(hasher, f); err != nil {
		return err
	}
	actual := hex.EncodeToString(hasher.Sum(nil))
	if actual != strings.ToLower(expectedHash) {
		return fmt.Errorf("sha256 mismatch: expected=%s actual=%s", expectedHash, actual)
	}
	return nil
}

func printUsage() {
	fmt.Println("Usage: vkadmin <init|invite|list-devices|set-role|revoke-device|delete-device|purge-revoked|backup> [flags]")
}
