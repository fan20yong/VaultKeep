package store
import (
 "testing"
 "path/filepath"
 "strings"
)
func reviewHistory(t *testing.T,bulk bool) {
 s,e:=Open(filepath.Join(t.TempDir(),"audit.db")); if e!=nil { t.Fatal(e) }; defer s.Close()
 invite,e:=s.CreateInvite(DefaultWorkspaceID,"cli","synthetic","alpha",300); if e!=nil { t.Fatal(e) }
 d,_,_,e:=s.RedeemInvite(invite.InviteCode,"synthetic","test"); if e!=nil { t.Fatal(e) }
 if _,e=s.EnsureVault(DefaultWorkspaceID,"alpha");e!=nil { t.Fatal(e) }
 h:=strings.Repeat("b",64)
 c,e:=s.CommitVaultVersion(CommitRequest{Device:d,VaultID:"alpha",BlobSHA256:h,SizeBytes:16,IfNoneMatch:"*",IdempotencyKey:"synthetic"},func(_ int,_ int64,_ string,_ int64)[]byte{return []byte("{}")})
 if e!=nil || c.Version!=1 {t.Fatalf("create history: %v version %d",e,c.Version)}
 if ok,e:=s.RevokeDevice(DefaultWorkspaceID,d.ID);!ok||e!=nil {t.Fatal(e)}
 if bulk {
   n,e:=s.PurgeRevokedDevices(DefaultWorkspaceID);if e!=nil || n!=1 {t.Fatalf("count %v err %v",n,e)}
 } else {
   ok,e:=s.PurgeDevice(DefaultWorkspaceID,d.ID);if !ok||e!=nil {t.Fatal(e)}
 }
 v,e:=s.GetVersion(DefaultWorkspaceID,"alpha",1)
 if e!=nil||v.BlobSHA256!=h||v.DeviceID!=d.ID {t.Fatalf("version not preserved: %v",e)}
 hashes,e:=s.ListReferencedBlobHashes()
 if e!=nil||len(hashes)!=1||hashes[0]!=h {t.Fatal("lost backup reference")}
}
func Test171RetainHistorySingle(t *testing.T){reviewHistory(t,false)}
func Test171RetainHistoryBulk(t *testing.T){reviewHistory(t,true)}
