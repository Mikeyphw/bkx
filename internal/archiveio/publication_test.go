package archiveio

import (
	"bytes"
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
func TestPortablePublicationCopyOnUnsupportedRename(t *testing.T) {
	for _, errno := range []error{syscall.ENOSYS, syscall.EOPNOTSUPP, syscall.EINVAL, syscall.EPERM} {
		t.Run(errno.Error(), func(t *testing.T) {
			d, stage, final := publicationFixture(t)
			if e := publishBoundSetWithRename(d, stage, final, nil, func(_, _ string) error { return errno }, true); e != nil {
				t.Fatal(e)
			}
			for i, p := range final {
				b, e := os.ReadFile(p)
				if e != nil || len(b) != 1 || b[0] != byte(i+1) {
					t.Fatalf("copied member incorrect: %v %v", b, e)
				}
				if _, e = os.Lstat(stage[i]); !os.IsNotExist(e) {
					t.Fatalf("staging name retained: %v", e)
				}
			}
			if e := requireNoPublicationJournal(final[0]); e != nil {
				t.Fatal(e)
			}
		})
	}
}

func TestPortablePublicationCopyPolicyAndCollision(t *testing.T) {
	for _, fs := range []string{"fuse", "fat", "exfat", "ext", "f2fs", "overlay", "unknown"} {
		expected := fs == "fuse" || fs == "fat" || fs == "exfat"
		if portableCopyAllowed(fs) != expected {
			t.Fatalf("incorrect compatibility policy: %s", fs)
		}
	}
	t.Run("strict", func(t *testing.T) {
		d, stage, final := publicationFixture(t)
		e := publishBoundSetWithRename(d, stage, final, nil, func(_, _ string) error { return syscall.ENOSYS }, false)
		if !errors.Is(e, ErrAtomicPublicationUnsupported) {
			t.Fatalf("strict mode did not fail closed: %v", e)
		}
		for _, p := range final {
			if _, e = os.Lstat(p); !os.IsNotExist(e) {
				t.Fatalf("strict mode created output: %v", e)
			}
		}
	})
	t.Run("collision", func(t *testing.T) {
		d, stage, final := publicationFixture(t)
		calls := 0
		e := publishBoundSetWithRename(d, stage, final, nil, func(_, _ string) error {
			calls++
			if calls == 2 {
				if err := os.WriteFile(final[0], []byte("original"), 0600); err != nil {
					t.Fatal(err)
				}
			}
			return syscall.ENOSYS
		}, true)
		if !errors.Is(e, os.ErrExist) {
			t.Fatalf("expected no-overwrite collision, got %v", e)
		}
		if b, e := os.ReadFile(final[0]); e != nil || string(b) != "original" {
			t.Fatalf("existing archive changed: %q %v", b, e)
		}
		if _, e = os.Lstat(final[1]); !os.IsNotExist(e) {
			t.Fatalf("owned sidecar not rolled back: %v", e)
		}
	})
	t.Run("no-fallback-on-unrelated-error", func(t *testing.T) {
		d, stage, final := publicationFixture(t)
		e := publishBoundSetWithRename(d, stage, final, nil, func(_, _ string) error { return syscall.EIO }, true)
		if !errors.Is(e, syscall.EIO) {
			t.Fatalf("unrelated I/O failure was retried: %v", e)
		}
		for _, p := range final {
			if _, e = os.Lstat(p); !os.IsNotExist(e) {
				t.Fatalf("I/O failure created output: %v", e)
			}
		}
	})
}

func TestPortablePublicationCopyCancellationRollsBackOnlyOwnedMembers(t *testing.T) {
	d, stage, final := publicationFixture(t)
	if e := os.WriteFile(stage[1], bytes.Repeat([]byte{7}, 2*1024*1024), 0600); e != nil {
		t.Fatal(e)
	}
	if e := syncFile(stage[1]); e != nil {
		t.Fatal(e)
	}
	cancel := func() bool {
		st, e := os.Stat(final[1])
		return e == nil && st.Size() > 0
	}
	e := publishBoundSetWithRename(d, stage, final, cancel, func(_, _ string) error { return syscall.ENOSYS }, true)
	if !errors.Is(e, ErrPublicationCancelled) || errors.Is(e, ErrPublicationPending) {
		t.Fatalf("expected clean cancellation: %v", e)
	}
	for _, p := range final {
		if _, e = os.Lstat(p); !os.IsNotExist(e) {
			t.Fatalf("partial final survived cancellation: %v", e)
		}
	}
	if e := requireNoPublicationJournal(final[0]); e != nil {
		t.Fatal(e)
	}
}

func TestPortablePublicationCopyReplacementRetainsJournal(t *testing.T) {
	d, stage, final := publicationFixture(t)
	replaced := false
	observe := func() bool {
		st, e := os.Stat(final[1])
		if !replaced && e == nil && st.Size() > 0 {
			if err := os.Rename(final[1], final[1]+".external"); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(final[1], []byte("replacement"), 0600); err != nil {
				t.Fatal(err)
			}
			replaced = true
		}
		return false
	}
	e := publishBoundSetWithRename(d, stage, final, observe, func(_, _ string) error { return syscall.ENOSYS }, true)
	if !replaced || !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("uncertain rollback was not retained: %v", e)
	}
	if b, e := os.ReadFile(final[1]); e != nil || string(b) != "replacement" {
		t.Fatalf("replacement affected: %q %v", b, e)
	}
	if e := requireNoPublicationJournal(final[0]); !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("journal missing: %v", e)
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
	if _, e := LogicalSize(final[0]); !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("logical size lost pending publication identity: %v", e)
	}
	if _, e := Info(final[0]); !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("archive info lost pending publication identity: %v", e)
	}
	if _, e := Verify(final[0], []string{"sha256"}); !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("verification lost pending publication identity: %v", e)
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

func TestPortablePublicationV3RecoveryRequiresExactCommittedRoster(t *testing.T) {
	for _, scenario := range []string{"valid", "missing-commit", "changed-roster", "wrong-final-inode"} {
		t.Run(scenario, func(t *testing.T) {
			_, base, marker := recoveryFixture(t, false)
			raw, e := os.ReadFile(marker)
			if e != nil {
				t.Fatal(e)
			}
			var final publicationJournal
			if e = json.Unmarshal(raw, &final); e != nil {
				t.Fatal(e)
			}
			final.Version = 3
			intent := final
			intent.Members = append([]publicationMember(nil), final.Members...)
			// Copied members have different final inodes from their stages.
			for i := range intent.Members {
				intent.Members[i].Inode++
			}
			if scenario == "changed-roster" {
				final.Members[0].Size++
			}
			if scenario == "wrong-final-inode" {
				final.Members[0].Inode++
			}
			a, e := json.Marshal(intent)
			if e != nil {
				t.Fatal(e)
			}
			b, e := json.Marshal(final)
			if e != nil {
				t.Fatal(e)
			}
			combined := append(append(a, '\n'), b...)
			if scenario != "missing-commit" {
				combined = append(combined, commitReadyMarker(combined)...)
			}
			if e = os.WriteFile(marker, combined, 0600); e != nil {
				t.Fatal(e)
			}
			if scenario == "valid" {
				if e = InspectArchivePublication(base); e != nil {
					t.Fatal(e)
				}
				if e = ReconcileArchivePublication(base); e != nil {
					t.Fatal(e)
				}
				if _, e = os.Lstat(marker); !os.IsNotExist(e) {
					t.Fatalf("verified marker retained: %v", e)
				}
			} else {
				if e = InspectArchivePublication(base); !errors.Is(e, ErrPublicationPending) {
					t.Fatalf("unsafe V3 recovery admitted: %v", e)
				}
				if _, e = os.Lstat(marker); e != nil {
					t.Fatalf("recovery evidence removed: %v", e)
				}
			}
		})
	}
}

func TestPortablePublicationUnsupportedJournalLock(t *testing.T) {
	for _, errno := range []error{syscall.ENOSYS, syscall.EOPNOTSUPP, syscall.EAGAIN, syscall.EIO} {
		for _, portable := range []bool{true, false} {
			d, stage, final := publicationFixture(t)
			unsupported := publicationLockUnsupported(errno)
			e := publishBoundSetWithLock(d, stage, final, nil, func(from, to string) error {
				if !portable || !unsupported {
					t.Fatal("publication attempted without an authorized lock mode")
				}
				raw, readErr := os.ReadFile(publicationJournalPath(final[0]))
				var journal publicationJournal
				if readErr != nil || json.Unmarshal(raw, &journal) != nil || journal.Version != 4 {
					t.Fatalf("exclusive writer lacks durable V4 intent: %v", readErr)
				}
				if RequireArchiveOutputSetAbsent(final[0]) == nil || !errors.Is(requireNoPublicationJournal(final[0]), ErrPublicationPending) {
					t.Fatal("live exclusive journal did not block another writer")
				}
				return syscall.ENOSYS
			}, portable, func(_, _ int) error { return errno })
			if portable && unsupported {
				if e != nil {
					t.Fatal(e)
				}
				for _, p := range final {
					if _, e = os.Stat(p); e != nil {
						t.Fatal(e)
					}
				}
			} else if !errors.Is(e, errno) {
				t.Fatalf("lock error was not preserved: %v", e)
			}
			if e = requireNoPublicationJournal(final[0]); e != nil {
				t.Fatal(e)
			}
		}
	}
}

func TestPublicationV4CommitCannotAuthorizeAutomaticRecovery(t *testing.T) {
	_, base, marker := recoveryFixture(t, false)
	raw, e := os.ReadFile(marker)
	if e != nil {
		t.Fatal(e)
	}
	var journal publicationJournal
	if e = json.Unmarshal(raw, &journal); e != nil {
		t.Fatal(e)
	}
	journal.Version = 4
	payload, e := json.Marshal(journal)
	if e != nil {
		t.Fatal(e)
	}
	combined := append(append(append([]byte(nil), payload...), '\n'), payload...)
	if e = os.WriteFile(marker, append(combined, commitReadyMarker(combined)...), 0600); e != nil {
		t.Fatal(e)
	}
	if e = ReconcileArchivePublication(base); !errors.Is(e, ErrPublicationPending) {
		t.Fatalf("unlocked journal reconciled: %v", e)
	}
	if _, e = os.Stat(marker); e != nil {
		t.Fatal("exclusive journal evidence lost", e)
	}
}
