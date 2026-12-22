package main

import (
	"context"
	"crypto/tls"
	"flag"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"vaultkeep/syncd/internal/blob"
	"vaultkeep/syncd/internal/events"
	"vaultkeep/syncd/internal/httpapi"
	"vaultkeep/syncd/internal/store"
	"vaultkeep/syncd/internal/tlsutil"
)

func main() {
	listenAddr := flag.String("listen", "0.0.0.0:18443", "HTTPS/WSS listen address")
	dataDir := flag.String("data-dir", "/opt/vaultkeep-syncd/data", "Data directory for SQLite, blobs, and TLS certs")
	publicURL := flag.String("public-url", "", "Public or Tailscale base URL used in pairing bundles")
	certHosts := flag.String("cert-hosts", "127.0.0.1", "Comma-separated IPs/hostnames for self-signed TLS cert")
	maxVaultMB := flag.Int64("max-vault-mb", 20, "Max allowed encrypted KDBX upload size in MiB")
	disableTLS := flag.Bool("no-tls", false, "Disable native TLS (ONLY use behind Tailscale Serve / local reverse proxy)")
	flag.Parse()

	dbPath := filepath.Join(*dataDir, "syncd.db")
	blobDir := filepath.Join(*dataDir, "blobs")
	certPath := filepath.Join(*dataDir, "certs", "server.crt")
	keyPath := filepath.Join(*dataDir, "certs", "server.key")

	st, err := store.Open(dbPath)
	if err != nil {
		log.Fatalf("open sqlite store: %v", err)
	}
	defer st.Close()

	bl, err := blob.New(blobDir, (*maxVaultMB)*1024*1024)
	if err != nil {
		log.Fatalf("init blob store: %v", err)
	}

	var certPin string
	if !*disableTLS {
		hosts := strings.Split(*certHosts, ",")
		certPin, err = tlsutil.EnsureSelfSignedCert(certPath, keyPath, hosts)
		if err != nil {
			log.Fatalf("ensure tls cert: %v", err)
		}
	}

	serverID, displayName, _ := st.GetServerMeta()
	hub := events.NewHub(4)
	api := httpapi.NewServer(st, bl, hub, httpapi.ServerConfig{
		PublicURL:   strings.TrimRight(*publicURL, "/"),
		CertPinHex:  certPin,
		DisplayName: displayName,
	})

	httpServer := &http.Server{
		Addr:              *listenAddr,
		Handler:           api.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       90 * time.Second,
	}
	if !*disableTLS {
		httpServer.TLSConfig = &tls.Config{
			MinVersion: tls.VersionTLS13,
		}
	}

	go func() {
		sigCh := make(chan os.Signal, 1)
		signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
		<-sigCh
		log.Printf("shutting down syncd gracefully...")
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpServer.Shutdown(ctx)
	}()

	log.Printf("VaultKeep syncd started | serverId=%s | listen=%s | tls=%v | certPin=%s", serverID, *listenAddr, !*disableTLS, certPin)
	if *disableTLS {
		err = httpServer.ListenAndServe()
	} else {
		err = httpServer.ListenAndServeTLS(certPath, keyPath)
	}
	if err != nil && err != http.ErrServerClosed {
		log.Fatalf("server error: %v", err)
	}
}
