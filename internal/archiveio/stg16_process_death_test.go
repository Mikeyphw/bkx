package archiveio

import (
	"bkx/internal/storageguard"
	"bytes"
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"syscall"
	"testing"
	"time"
)

// Kill a real isolated child at three durable-intent boundaries. No production
// fault injection hook, synthetic committed journal, or physical mount claim.
func TestSTG16PublicationProcessDeath(t *testing.T) {
	if root := os.Getenv("BKX_STG16_TEST_CHILD_DIR"); root != "" {
		at, err := strconv.Atoi(os.Getenv("BKX_STG16_TEST_CHILD_POINT"))
		if err != nil || at < 2 || at > 4 {
			t.Fatal("bad test checkpoint")
		}
		d, err := storageguard.Open(root)
		if err != nil {
			t.Fatal(err)
		}
		defer d.Close()
		stages := []string{filepath.Join(d.FDPath(), ".stage-base"), filepath.Join(d.FDPath(), ".stage-part")}
		finals := []string{filepath.Join(root, "backup.tar"), filepath.Join(root, "backup.tar.part002")}
		for i, p := range stages {
			if err := os.WriteFile(p, []byte{byte(i + 1)}, 0600); err != nil {
				t.Fatal(err)
			}
			if err := syncFile(p); err != nil {
				t.Fatal(err)
			}
		}
		calls := 0
		err = publishBoundSet(d, stages, finals, func() bool {
			calls++
			if calls == at {
				if err := syscall.Kill(os.Getpid(), syscall.SIGKILL); err != nil {
					panic(err)
				}
			}
			return false
		})
		t.Fatalf("child unexpectedly returned: %v", err)
	}
	for _, point := range []int{2, 3, 4} {
		t.Run(strconv.Itoa(point), func(t *testing.T) {
			root := t.TempDir()
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestSTG16PublicationProcessDeath$")
			cmd.Env = append(os.Environ(), "BKX_STG16_TEST_CHILD_DIR="+root, "BKX_STG16_TEST_CHILD_POINT="+strconv.Itoa(point))
			out, err := cmd.CombinedOutput()
			var exit *exec.ExitError
			if ctx.Err() != nil || !errors.As(err, &exit) {
				t.Fatalf("expected actual child death: %v %s", err, out)
			}
			status, ok := exit.Sys().(syscall.WaitStatus)
			if !ok || !status.Signaled() || status.Signal() != syscall.SIGKILL {
				t.Fatalf("not SIGKILL: %v %s", exit, out)
			}
			base := filepath.Join(root, "backup.tar")
			marker := publicationJournalPath(base)
			before, err := os.ReadFile(marker)
			if err != nil || len(before) == 0 || bytes.Contains(before, []byte("COMMIT_READY")) {
				t.Fatalf("expected incomplete durable intent: %v", err)
			}
			for name, present := range map[string]bool{base: point == 4, base + ".part002": point >= 3} {
				_, e := os.Stat(name)
				if (present && e != nil) || (!present && !os.IsNotExist(e)) {
					t.Fatalf("wrong interruption boundary: %s: %v", name, e)
				}
			}
			if _, err := multipartPartPaths(base); !errors.Is(err, ErrPublicationPending) {
				t.Fatalf("interrupted set was readable: %v", err)
			}
			if err := ReconcileArchivePublication(base); err == nil {
				t.Fatal("incomplete decision was reconciled")
			}
			if err := RequireArchiveOutputSetAbsent(base); err == nil {
				t.Fatal("interrupted destination was reusable")
			}
			after, err := os.ReadFile(marker)
			if err != nil || !bytes.Equal(before, after) {
				t.Fatal("recovery intent modified", err)
			}
		})
	}
}
