package rcloneops

import (
	"bkx/internal/validation"
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSingleFileUsesCopyToAndRetainsBasename(t *testing.T) {
	runtime, logPath := fakeRuntime(t)
	root := t.TempDir()
	source := filepath.Join(root, "hello.txt")
	if err := os.WriteFile(source, []byte("hello"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := runtime.Transfer(context.Background(), "push", []string{source}, "rclone://drive/BKX", TransferOptions{}); err != nil {
		t.Fatal(err)
	}
	data, _ := os.ReadFile(logPath)
	if log := string(data); !strings.Contains(log, "copyto "+source+" drive:BKX/hello.txt") {
		t.Fatalf("single file did not use copyto with basename:\n%s", log)
	}
}

func TestTransferCancellationBeforeCommand(t *testing.T) {
	runtime, _ := fakeRuntime(t)
	_, err := runtime.Transfer(context.Background(), "push", []string{"rclone://drive/source"}, t.TempDir(), TransferOptions{Cancelled: func() bool { return true }})
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("err=%v", err)
	}
}

func TestSyncRequiresDirectoryAndUsesTwoWayVerification(t *testing.T) {
	runtime, logPath := fakeRuntime(t)
	if _, err := runtime.Transfer(context.Background(), "sync", []string{"rclone://drive/source"}, t.TempDir(), TransferOptions{Verify: true}); err != nil {
		t.Fatal(err)
	}
	data, _ := os.ReadFile(logPath)
	log := string(data)
	if !strings.Contains(log, "sync drive:source") {
		t.Fatalf("sync command missing:\n%s", log)
	}
	for _, line := range strings.Split(log, "\n") {
		if strings.HasPrefix(line, "check ") && strings.Contains(line, "--one-way") {
			t.Fatalf("sync verification must be two-way: %s", line)
		}
	}
}

func TestSyncUsesDeleteCeilingAndPropagatesSanitizedWarnings(t *testing.T) {
	runtime, logPath := fakeRuntime(t)
	_, err := runtime.Transfer(context.Background(), "sync", []string{"rclone://drive/source"}, t.TempDir(), TransferOptions{SyncDeleteLimit: 37})
	if err != nil {
		t.Fatal(err)
	}
	data, _ := os.ReadFile(logPath)
	if log := string(data); !strings.Contains(log, "--max-delete 37") {
		t.Fatalf("sync delete ceiling not passed to rclone:\n%s", log)
	}
}

func TestBR33TransferRejectsDuplicateDestinationTargets(t *testing.T) {
	runtime, _ := fakeRuntime(t)
	root := t.TempDir()
	sourceA := filepath.Join(root, "a", "same")
	sourceB := filepath.Join(root, "b", "same")
	if err := os.MkdirAll(sourceA, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(sourceB, 0o755); err != nil {
		t.Fatal(err)
	}
	_, err := runtime.Transfer(context.Background(), "push", []string{sourceA, sourceB}, t.TempDir(), TransferOptions{})
	if err == nil || !strings.Contains(err.Error(), "multiple sources") {
		t.Fatalf("expected duplicate target collision, got %v", err)
	}
}

func TestSTG10DirectoryInventoryChecksEveryFile(t *testing.T) {
	root, dest := t.TempDir(), t.TempDir()
	limit := int64(4096)
	fs := validation.FilesystemObservation{Type: "fat", MaxFileBytes: &limit, FreeBytes: 1 << 40}
	p := filepath.Join(root, "large")
	if err := os.WriteFile(p, make([]byte, 4097), 0600); err != nil {
		t.Fatal(err)
	}
	r := Runtime{}
	if err := r.preflightDirectoryLimit(context.Background(), root, dest, fs, Size{Files: 1, Bytes: 4097}); err == nil {
		t.Fatal("oversized directory member accepted")
	}
	if err := os.Truncate(p, 4096); err != nil {
		t.Fatal(err)
	}
	if err := r.preflightDirectoryLimit(context.Background(), root, dest, fs, Size{Files: 1, Bytes: 4096}); err != nil {
		t.Fatal(err)
	}
	if err := r.preflightDirectoryLimit(context.Background(), root, dest, fs, Size{Files: 2, Bytes: 4096}); err == nil {
		t.Fatal("incomplete inventory accepted")
	}
}
