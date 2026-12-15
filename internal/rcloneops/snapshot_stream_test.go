package rcloneops

import (
	"bkx/internal/dirsnapshot"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestStreamEntriesValidationAndBounds(t *testing.T) {
	for _, body := range []string{`[{"Name":"a","Path":"a"},]`, `[{"Name":"a","Path":"a"}] false`, `[{"Name":"a","Path":"a"}`, `null`, `[{"Name":"","Path":"a"}]`, `[{"Name":"a","Path":"../a"}]`, `[{"Name":"a","Path":"nested/a"}]`, `[{"Name":"a","Path":"b"}]`} {
		if e := streamEntries(context.Background(), strings.NewReader(body), func(Entry) error { return nil }); e == nil {
			t.Fatal(body)
		}
	}
	body := `[{"Name":"a","Path":"a","Other":"` + strings.Repeat("x", 65536) + `"}]`
	if e := streamEntries(context.Background(), strings.NewReader(body), func(Entry) error { return nil }); !errors.Is(e, dirsnapshot.ErrCapacity) {
		t.Fatal(e)
	}
	n := 0
	if e := streamEntries(context.Background(), strings.NewReader(` [ {"Name":"a\"b}","Path":"a\"b}","Size":-3,"Unknown":[{"x":"["}]} ] `), func(v Entry) error {
		n++
		if v.Name != `a"b}` || v.Size != 0 {
			t.Fatal(v)
		}
		return nil
	}); e != nil || n != 1 {
		t.Fatal(n, e)
	}
}
func TestStreamSnapshotCancellationReapsActualChild(t *testing.T) {
	r, _ := fakeRuntime(t)
	pidfile := filepath.Join(t.TempDir(), "pid")
	t.Setenv("BKX_STREAM_PID", pidfile)
	if e := os.WriteFile(r.Executable, []byte("#!/bin/sh\nprintf '%s' $$ > \"$BKX_STREAM_PID\"\nprintf '['\nwhile :; do :; done\n"), 0700); e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- r.StreamSnapshot(ctx, "rclone://drive/root", func(Entry) error { return nil }) }()
	var pid int
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if b, e := os.ReadFile(pidfile); e == nil {
			pid, _ = strconv.Atoi(string(b))
			if pid > 0 {
				break
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	if pid == 0 {
		t.Fatal("child never started")
	}
	cancel()
	select {
	case e := <-done:
		if !errors.Is(e, context.Canceled) {
			t.Fatal(e)
		}
	case <-time.After(4 * time.Second):
		t.Fatal("cancel did not stop blocked stdout")
	}
	if e := syscall.Kill(pid, 0); !errors.Is(e, syscall.ESRCH) {
		t.Fatal("child still exists", pid, e)
	}
}
func TestStreamSnapshotProducerFailureReapsChild(t *testing.T) {
	r, _ := fakeRuntime(t)
	if e := os.WriteFile(r.Executable, []byte("#!/bin/sh\nprintf '[{\"Name\":\"a\",\"Path\":\"a\"},'\nwhile :; do :; done\n"), 0700); e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	sentinel := fmt.Errorf("index refused row")
	if e := r.StreamSnapshot(ctx, "rclone://drive/root", func(Entry) error { return sentinel }); !errors.Is(e, sentinel) {
		t.Fatal(e)
	}
}

// The child produces more than 32 MiB without accumulating the JSON array.
func TestStreamSnapshotBeyondOldOutputCap(t *testing.T) {
	if testing.Short() {
		t.Skip("large subprocess output integration")
	}
	r, _ := fakeRuntime(t)
	padding := strings.Repeat("x", 700)
	script := "#!/bin/sh\nprintf '['\ni=0\nwhile [ \"$i\" -lt 50001 ]; do\n if [ \"$i\" -gt 0 ]; then printf ','; fi\n printf '{\"Name\":\"f%s\",\"Path\":\"f%s\",\"Other\":\"" + padding + "\"}' \"$i\" \"$i\"\n i=$((i+1))\ndone\nprintf ']'\n"
	if e := os.WriteFile(r.Executable, []byte(script), 0700); e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	count := 0
	if e := r.StreamSnapshot(ctx, "rclone://drive/root", func(entry Entry) error {
		if entry.Name != fmt.Sprintf("f%d", count) {
			t.Fatal(entry, count)
		}
		count++
		return nil
	}); e != nil || count != 50001 {
		t.Fatal(count, e)
	}
}
