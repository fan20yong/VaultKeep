package blob

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

var (
	ErrTooLarge     = errors.New("vault exceeds max allowed size")
	ErrInvalidMagic = errors.New("invalid KDBX magic header")
	ErrHashMismatch = errors.New("payload sha256 does not match X-Vault-Sha256 header")
)

type BlobStore struct {
	dir      string
	maxBytes int64
}

func New(dir string, maxBytes int64) (*BlobStore, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	if maxBytes <= 0 {
		maxBytes = 20 * 1024 * 1024 // 默认上限 20 MiB
	}
	return &BlobStore{dir: dir, maxBytes: maxBytes}, nil
}

func (b *BlobStore) PathForHash(hash string) string {
	clean := strings.ToLower(strings.TrimSpace(hash))
	return filepath.Join(b.dir, clean+".kdbx")
}

// SaveStream 流式写入临时文件、校验大小上限、校验 KDBX 文件头魔数（03 d9 a2 9a）和 SHA-256，fsync 后原子重命名为不可变内容寻址对象。
func (b *BlobStore) SaveStream(r io.Reader, expectedSHA256 string) (sha256Hex string, size int64, err error) {
	tmp, err := os.CreateTemp(b.dir, ".upload-*.tmp")
	if err != nil {
		return "", 0, err
	}
	tmpPath := tmp.Name()
	cleanup := true
	defer func() {
		_ = tmp.Close()
		if cleanup {
			_ = os.Remove(tmpPath)
		}
	}()

	hasher := sha256.New()
	limited := io.LimitReader(r, b.maxBytes+1)
	tee := io.TeeReader(limited, hasher)

	// 先读前 12 字节验证 KDBX 文件头魔数
	header := make([]byte, 12)
	n, err := io.ReadFull(tee, header)
	if err != nil && !errors.Is(err, io.EOF) && !errors.Is(err, io.ErrUnexpectedEOF) {
		return "", 0, err
	}
	if n < 12 || header[0] != 0x03 || header[1] != 0xD9 || header[2] != 0xA2 || header[3] != 0x9A {
		return "", 0, ErrInvalidMagic
	}
	if _, err := tmp.Write(header[:n]); err != nil {
		return "", 0, err
	}

	copied, err := io.Copy(tmp, tee)
	if err != nil {
		return "", 0, err
	}
	total := int64(n) + copied
	if total > b.maxBytes {
		return "", total, ErrTooLarge
	}

	actualHash := hex.EncodeToString(hasher.Sum(nil))
	if exp := strings.ToLower(strings.TrimSpace(expectedSHA256)); exp != "" && exp != actualHash {
		return "", total, ErrHashMismatch
	}

	if err := tmp.Sync(); err != nil {
		return "", total, err
	}
	if err := tmp.Close(); err != nil {
		return "", total, err
	}

	finalPath := b.PathForHash(actualHash)
	if _, statErr := os.Stat(finalPath); statErr == nil {
		// 相同内容的不可变对象已存在，直接复用
		_ = os.Remove(tmpPath)
		cleanup = false
		return actualHash, total, nil
	}

	if err := os.Chmod(tmpPath, 0o600); err != nil {
		return "", total, err
	}
	if err := os.Rename(tmpPath, finalPath); err != nil {
		return "", total, fmt.Errorf("commit blob: %w", err)
	}
	cleanup = false
	return actualHash, total, nil
}

func (b *BlobStore) Open(hash string) (*os.File, error) {
	return os.Open(b.PathForHash(hash))
}
