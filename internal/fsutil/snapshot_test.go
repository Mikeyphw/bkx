package fsutil

import (
	"os"
	"path/filepath"
	"testing"
)

func TestSnapshotCapacityCountsHiddenRowsAndNeverReturnsPartial(t *testing.T) {
	root := t.TempDir()
	for _, name := range []string{"a", "b", ".hidden"} {
		if e := os.WriteFile(filepath.Join(root, name), nil, 0600); e != nil {
			t.Fatal(e)
		}
	}
	if r, e := SnapshotWithCheck(root, false, 2, nil); e == nil || len(r.Entries) != 0 {
		t.Fatal(r, e)
	}
	if r, e := SnapshotWithCheck(root, false, 3, nil); e != nil || len(r.Entries) != 2 || r.TotalCount != 2 || r.More {
		t.Fatal(r, e)
	}
}

func TestSnapshotOpenDoesNotReadReplacementDirectory(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "original")
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(path, "old"), []byte("123"), 0600); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if err = os.Rename(path, filepath.Join(root, "moved")); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(path, "old"), []byte("replacement"), 0600); err != nil {
		t.Fatal(err)
	}
	r, err := SnapshotOpenWithCheck(f, path, false, 100, nil)
	if err != nil || len(r.Entries) != 1 || r.Entries[0].SizeBytes != 3 || r.Entries[0].Path != filepath.Join(path, "old") {
		t.Fatalf("%+v %v", r, err)
	}
}
