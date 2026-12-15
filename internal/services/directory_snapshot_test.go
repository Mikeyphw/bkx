package services

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestNativeDirectorySnapshotStableAcrossEqualCountMutation(t *testing.T) {
	root := t.TempDir()
	for _, name := range []string{"a", "b", "c", "d"} {
		if err := os.WriteFile(filepath.Join(root, name), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	d := New(nil)
	ctx := OperationContext{Owner: "android"}
	id := "00000000-0000-4000-8000-000000000001"
	page := func(offset int) (Result, error) {
		return d.filesystemList(ctx, map[string]any{"path": root, "limit": 2, "offset": offset, directorySnapshotField: id})
	}
	first, err := page(0)
	if err != nil || len(first.Artifacts) != 2 || !strings.Contains(first.Summary, "Listed 2 of 4") {
		t.Fatal(first, err)
	}
	if err = os.Rename(filepath.Join(root, "c"), filepath.Join(root, "x")); err != nil {
		t.Fatal(err)
	}
	second, err := page(2)
	if err != nil || len(second.Artifacts) != 2 || filepath.Base(second.Artifacts[0].Path) != "c" || filepath.Base(second.Artifacts[1].Path) != "d" {
		t.Fatal(second, err)
	}
	id = "00000000-0000-4000-8000-000000000002"
	if _, err = page(2); err == nil {
		t.Fatal("unknown continuation was re-enumerated")
	}
	if _, err = page(0); err != nil {
		t.Fatal(err)
	}
	refreshed, err := page(2)
	if err != nil || len(refreshed.Artifacts) != 2 || filepath.Base(refreshed.Artifacts[0].Path) != "d" || filepath.Base(refreshed.Artifacts[1].Path) != "x" {
		t.Fatal(refreshed, err)
	}
}

func TestRemoteDirectorySnapshotRunsOneListingPerGeneration(t *testing.T) {
	dir := t.TempDir()
	conf := filepath.Join(dir, "rclone.conf")
	runtime := filepath.Join(dir, "rclone")
	counter := filepath.Join(dir, "count")
	if err := os.WriteFile(conf, []byte("[drive]\ntype = local\n"), 0600); err != nil {
		t.Fatal(err)
	}
	body := "#!/bin/sh\nprintf 'x' >> \"$BKX_TEST_LIST_COUNTER\"\nprintf '%s\\n' '[{\"Name\":\"a\",\"Path\":\"a\",\"Size\":1},{\"Name\":\"b\",\"Path\":\"b\",\"Size\":1},{\"Name\":\"c\",\"Path\":\"c\",\"Size\":1}]'\n"
	if err := os.WriteFile(runtime, []byte(body), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("BKX_RCLONE_PATH", runtime)
	t.Setenv("BKX_RCLONE_CONFIG", conf)
	t.Setenv("BKX_TEST_LIST_COUNTER", counter)
	d := New(nil)
	ctx := OperationContext{Owner: "android"}
	id := "00000000-0000-4000-8000-000000000003"
	page := func(offset int) (Result, error) {
		return d.filesystemList(ctx, map[string]any{"path": "rclone://drive/root", "limit": 2, "offset": offset, directorySnapshotField: id})
	}
	if r, e := page(0); e != nil || len(r.Artifacts) != 2 {
		t.Fatal(r, e)
	}
	if r, e := page(2); e != nil || len(r.Artifacts) != 1 {
		t.Fatal(r, e)
	}
	if data, e := os.ReadFile(counter); e != nil || string(data) != "x" {
		t.Fatal(string(data), e)
	}
	if err := os.WriteFile(conf, []byte("[drive]\ntype = local\n# changed\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := page(2); err == nil {
		t.Fatal("changed configuration did not invalidate snapshot")
	}
}

func TestDirectorySnapshotRejectsNonAndroidOwner(t *testing.T) {
	d := New(nil)
	_, err := d.filesystemList(OperationContext{Owner: "cli"}, map[string]any{"path": t.TempDir(), directorySnapshotField: "00000000-0000-4000-8000-000000000004"})
	if err == nil {
		t.Fatal("non-Android snapshot admitted")
	}
}
