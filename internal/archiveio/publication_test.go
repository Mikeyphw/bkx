package archiveio

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"syscall"
	"testing"

	"bkx/internal/storageguard"
)

func publicationFixture(t *testing.T) (*storageguard.Directory, []string, []string) {
	t.Helper()
	d, e := storageguard.Open(t.TempDir())
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { d.Close() })
	staged := []string{filepath.Join(d.FDPath(), ".stage-base"), filepath.Join(d.FDPath(), ".stage-sidecar")}
	finals := []string{filepath.Join(d.Path(), "backup.tar"), filepath.Join(d.Path(), "backup.tar.part002")}
	for i, p := range staged {
		if e = os.WriteFile(p, []byte{byte(i + 1)}, 0600); e != nil {
			t.Fatal(e)
		}
		if e = syncFile(p); e != nil {
			t.Fatal(e)
		}
	}
	return d, staged, finals
}
func TestPublicationCommitsVerifiedSet(t *testing.T) {
	d, stage, final := publicationFixture(t)
	if e := publishBoundSet(d, stage, final, nil); e != nil {
		t.Fatal(e)
	}
	for i, p := range final {
		b, e := os.ReadFile(p)
		if e != nil || len(b) != 1 || b[0] != byte(i+1) {
			t.Fatalf("incorrect member: %v %v", b, e)
		}
	}
	if e := requireNoPublicationJournal(final[0]); e != nil {
		t.Fatal(e)
	}
}
func TestPublicationCancellationRollsBackSidecar(t *testing.T) {
	d, stage, final := publicationFixture(t)
	n := 0
	e := publishBoundSet(d, stage, final, func() bool { n++; return n == 3 })
	if !errors.Is(e, ErrPublicationCancelled) {
		t.Fatalf("expected cancellation: %v", e)
	}
	for _, p := range final {
		if _, e = os.Lstat(p); !os.IsNotExist(e) {
			t.Fatalf("partial final remains: %s %v", p, e)
		}
	}
	if e = requireNoPublicationJournal(final[0]); e != nil {
		t.Fatal(e)
	}
}
func TestPublicationReplacementRetainsJournalAndNeverTouchesNewDirectory(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "volume")
	if e := os.Mkdir(path, 0700); e != nil {
		t.Fatal(e)
	}
	d, e := storageguard.Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer d.Close()
	staged := []string{filepath.Join(d.FDPath(), ".stage-base"), filepath.Join(d.FDPath(), ".stage-part")}
	final := []string{filepath.Join(path, "backup.tar"), filepath.Join(path, "backup.tar.part002")}
	for _, p := range staged {
		if e = os.WriteFile(p, []byte("original"), 0600); e != nil {
			t.Fatal(e)
		}
		if e = syncFile(p); e != nil {
			t.Fatal(e)
		}
	}
	n := 0
	e = publishBoundSet(d, staged, final, func() bool {
		n++
		if n == 3 {
			if e := os.Rename(path, path+"-old"); e != nil {
				t.Fatal(e)
			}
			if e := os.Mkdir(path, 0700); e != nil {
				t.Fatal(e)
			}
			if e := os.WriteFile(final[1], []byte("replacement"), 0600); e != nil {
				t.Fatal(e)
			}
		}
		return false
	})
	if !errors.Is(e, storageguard.ErrChanged) {
		t.Fatalf("expected disconnect refusal: %v", e)
	}
	if b, e := os.ReadFile(final[1]); e != nil || string(b) != "replacement" {
		t.Fatalf("replacement affected: %q %v", b, e)
	}
	if e := requireNoPublicationJournal(filepath.Join(path+"-old", "backup.tar")); !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("journal lost: %v", e)
	}
	if _, e := os.Stat(filepath.Join(path+"-old", "backup.tar.part002")); e != nil {
		t.Fatal(e)
	}
}
func TestInterruptedJournalBlocksReadAndRetry(t *testing.T) {
	d, _, final := publicationFixture(t)
	if e := os.WriteFile(final[0], []byte("incomplete"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(publicationJournalPath(final[0]), []byte("{broken"), 0600); e != nil {
		t.Fatal(e)
	}
	if _, e := multipartPartPaths(final[0]); !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("pending base was readable: %v", e)
	}
	if e := RequireArchiveOutputSetAbsent(filepath.Join(d.FDPath(), filepath.Base(final[0]))); e == nil {
		t.Fatal("retry accepted")
	}
}
func TestPublicationConcurrentCollisionPreservesExistingMember(t *testing.T) {
	d, stage, final := publicationFixture(t)
	n := 0
	e := publishBoundSet(d, stage, final, func() bool {
		n++
		if n == 3 {
			if e := os.WriteFile(final[0], []byte("not ours"), 0600); e != nil {
				t.Fatal(e)
			}
		}
		return false
	})
	if !errors.Is(e, os.ErrExist) {
		t.Fatalf("expected conflict: %v", e)
	}
	if b, e := os.ReadFile(final[0]); e != nil || string(b) != "not ours" {
		t.Fatalf("conflicting member changed: %q %v", b, e)
	}
	if _, e := os.Stat(final[1]); !os.IsNotExist(e) {
		t.Fatalf("our sidecar not rolled back: %v", e)
	}
}

// Model an interrupted process after the fsynced publication decision. The
// real member identities are captured before the descriptor is closed.
func recoveryFixture(t *testing.T, ready bool) (*storageguard.Directory, string, string) {
	t.Helper()
	d, e := storageguard.Open(t.TempDir())
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { d.Close() })
	binding, e := d.RecoveryBinding()
	if e != nil {
		t.Fatal(e)
	}
	base := filepath.Join(d.Path(), "backup.tar")
	j := publicationJournal{Version: 2, Base: "backup.tar", Binding: binding}
	for i, final := range []string{"backup.tar", "backup.tar.part002"} {
		path := filepath.Join(d.FDPath(), final)
		if e = os.WriteFile(path, []byte{byte(i + 1)}, 0600); e != nil {
			t.Fatal(e)
		}
		st, e := os.Stat(path)
		if e != nil {
			t.Fatal(e)
		}
		id := st.Sys().(*syscall.Stat_t)
		digest, e := sha256File(path)
		if e != nil {
			t.Fatal(e)
		}
		j.Members = append(j.Members, publicationMember{".backup.tar.stage-" + final, final, st.Size(), digest, uint64(id.Dev), uint64(id.Ino)})
	}
	raw, e := json.Marshal(j)
	if e != nil {
		t.Fatal(e)
	}
	if ready {
		raw = append(raw, commitReadyMarker(raw)...)
	}
	marker := publicationJournalPath(base)
	if e = os.WriteFile(marker, raw, 0600); e != nil {
		t.Fatal(e)
	}
	return d, base, marker
}
func TestPublicationRecoveryFinalizesOnlyDurableVerifiedDecision(t *testing.T) {
	_, base, marker := recoveryFixture(t, true)
	parts, e := multipartPartPaths(base)
	if e != nil || len(parts) != 2 {
		t.Fatalf("reconcile: %v %v", parts, e)
	}
	if _, e = os.Lstat(marker); e != nil {
		t.Fatal("read-only inspection removed marker", e)
	}
	if e = ReconcileArchivePublication(base); e != nil {
		t.Fatal(e)
	}
	if _, e = os.Lstat(marker); !os.IsNotExist(e) {
		t.Fatal("marker retained", e)
	}
	for i, part := range parts {
		b, e := os.ReadFile(part)
		if e != nil || len(b) != 1 || b[0] != byte(i+1) {
			t.Fatal("member changed", e)
		}
	}
}
func TestPublicationRecoveryRefusesUnsafeEvidence(t *testing.T) {
	for _, test := range []string{"intent", "active", "tampered", "extra", "missing", "replacement"} {
		t.Run(test, func(t *testing.T) {
			_, base, marker := recoveryFixture(t, test != "intent")
			switch test {
			case "active":
				f, e := os.Open(marker)
				if e != nil {
					t.Fatal(e)
				}
				defer f.Close()
				if e = syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); e != nil {
					t.Fatal(e)
				}
			case "tampered":
				if e := os.WriteFile(base, []byte{9}, 0600); e != nil {
					t.Fatal(e)
				}
			case "extra":
				if e := os.WriteFile(base+".part003", []byte{9}, 0600); e != nil {
					t.Fatal(e)
				}
			case "missing":
				if e := os.Remove(base + ".part002"); e != nil {
					t.Fatal(e)
				}
			case "replacement":
				if e := os.Rename(base, base+".old"); e != nil {
					t.Fatal(e)
				}
				if e := os.WriteFile(base, []byte{1}, 0600); e != nil {
					t.Fatal(e)
				}
			}
			if _, e := multipartPartPaths(base); !errors.Is(e, ErrPublicationPending) {
				t.Fatalf("unsafe recovery admitted: %v", e)
			}
			if _, e := os.Lstat(marker); e != nil {
				t.Fatal("lost recovery evidence", e)
			}
		})
	}
}
