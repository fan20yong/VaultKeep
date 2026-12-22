package store

import (
    "path/filepath"
    "testing"
)

func TestReviewReceiptPopulation(t *testing.T) {
    db,err:=Open(filepath.Join(t.TempDir(),"test.db"))
    if err!=nil { t.Fatal(err) }
    defer db.Close()
    enroll:=func(by, name, vault string) Device {
        invite,e:=db.CreateInvite(DefaultWorkspaceID,by,name,vault,300)
        if e!=nil { t.Fatal(e) }
        d,_,_,e:=db.RedeemInvite(invite.InviteCode,name,"synthetic")
        if e!=nil { t.Fatal(e) }
        return d
    }
    owner:=enroll("cli","owner","alpha")
    alpha:=enroll(owner.ID,"phone","alpha")
    beta:=enroll(owner.ID,"tablet","beta")
    if !alpha.CanAccessVault("alpha") || beta.CanAccessVault("alpha") { t.Fatal("fixture scopes") }
    if _,err:=db.EnsureVault(DefaultWorkspaceID,"alpha");err!=nil { t.Fatal(err) }
    state,err:=db.GetVaultSyncStatus(DefaultWorkspaceID,"alpha",owner.ID,0)
    if err!=nil { t.Fatal(err) }
    found:=false
    for _, d:=range state.Devices {
        if d.DeviceID==alpha.ID { found=true }
        if d.DeviceID==beta.ID { t.Error("receipt list includes a device assigned only to another vault") }
    }
    if !found { t.Fatal("missing eligible phone") }
}
