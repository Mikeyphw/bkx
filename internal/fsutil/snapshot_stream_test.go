package fsutil

import (
	"bkx/internal/dirsnapshot"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// Real file creation, descriptor enumeration and the production external index
// exercise the old 50,000-entry boundary, not just a generated row fixture.
func TestLargeNativeDirectoryStreamAndIndex(t *testing.T) {
	if testing.Short() {
		t.Skip("large real directory integration")
	}
	root := t.TempDir()
	const count = 50017
	for i := count - 1; i >= 0; i-- {
		f, e := os.OpenFile(filepath.Join(root, fmt.Sprintf("f%06d", i)), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if e != nil {
			t.Fatal(e)
		}
		if e = f.Close(); e != nil {
			t.Fatal(e)
		}
	}
	if e := os.Mkdir(filepath.Join(root, "Zfolder"), 0700); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink("Zfolder", filepath.Join(root, "alink")); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(filepath.Join(root, ".hidden"), nil, 0600); e != nil {
		t.Fatal(e)
	}
	f, e := os.Open(root)
	if e != nil {
		t.Fatal(e)
	}
	defer f.Close()
	var cache dirsnapshot.DiskCache[Entry]
	defer cache.Close()
	key := dirsnapshot.Key{ID: "real-large", Owner: "test", Path: root, Limit: 500}
	now := time.Now()
	first, n, e := cache.Page(key, 0, now, nil, func(emit dirsnapshot.Emit[Entry]) error {
		return StreamSnapshotOpen(f, root, false, nil, func(row Entry, isDir bool) error {
			return emit(row.Path, dirsnapshot.Order{Directory: isDir, Name: row.Name}, row)
		})
	})
	if e != nil || n != count+2 || len(first) != 500 {
		t.Fatal(n, len(first), e)
	}
	if first[0].Name != "alink" || first[0].Kind != "symlink" || first[1].Name != "Zfolder" || first[2].Name != "f000000" {
		t.Fatal(first[:3])
	}
	if e = os.Rename(filepath.Join(root, "f050016"), filepath.Join(root, "renamed")); e != nil {
		t.Fatal(e)
	}
	last, n, e := cache.Page(key, 50000, now, nil, nil)
	if e != nil || n != count+2 || len(last) != 19 || last[len(last)-1].Name != "f050016" {
		t.Fatal(n, len(last), e)
	}

	// Project the same real, oversized directory on the backend, not in the UI.
	// Query and global descending order must include matches outside any first page.
	projected := dirsnapshot.Key{ID: "projected-real-large", Owner: "test", Path: root, Limit: 500, Adaptive: true,
		Projection: `{"query":"f000","kind":"Files","sort":"Name","descending":true}`}
	held, e := os.Open(root)
	if e != nil {
		t.Fatal(e)
	}
	defer held.Close()
	page, total, e := cache.Page(projected, 0, time.Now(), nil, func(emit dirsnapshot.Emit[Entry]) error {
		return StreamSnapshotOpen(held, root, false, nil, func(row Entry, isDir bool) error {
			sz, mt := row.SizeBytes, row.ModifiedAtEpochMillis
			return emit(row.Path, dirsnapshot.Order{Directory: isDir, Name: row.Name, Kind: row.Kind, Size: &sz, Modified: &mt}, row)
		})
	})
	if e != nil || total != 1000 || len(page) != 500 || page[0].Name != "f000999" || page[499].Name != "f000500" {
		t.Fatal(total, len(page), e)
	}
	if e = os.Rename(filepath.Join(root, "f000000"), filepath.Join(root, "projected-renamed")); e != nil {
		t.Fatal(e)
	}
	next, total, e := cache.Page(projected, len(page), time.Now(), nil, nil)
	if e != nil || total != 1000 || len(next) != 500 || next[0].Name != "f000499" || next[499].Name != "f000000" {
		t.Fatal(total, len(next), e)
	}
	again, total, e := cache.PageWithReplay(projected, 0, true, time.Now(), nil, nil)
	if e != nil || total != 1000 || len(again) != 500 || again[0].Name != page[0].Name {
		t.Fatal(total, len(again), e)
	}
}
func TestStreamSnapshotDescriptorAndCancellation(t *testing.T) {
	parent := t.TempDir()
	root := filepath.Join(parent, "dir")
	if e := os.Mkdir(root, 0700); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(filepath.Join(root, "old"), []byte("old"), 0600); e != nil {
		t.Fatal(e)
	}
	f, e := os.Open(root)
	if e != nil {
		t.Fatal(e)
	}
	defer f.Close()
	if e = os.Rename(root, root+"-old"); e != nil {
		t.Fatal(e)
	}
	if e = os.Mkdir(root, 0700); e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(root, "new"), nil, 0600); e != nil {
		t.Fatal(e)
	}
	var names []string
	e = StreamSnapshotOpen(f, root, false, nil, func(row Entry, _ bool) error { names = append(names, row.Name); return nil })
	if e != nil || fmt.Sprint(names) != "[old]" {
		t.Fatal(names, e)
	}
	sentinel := errors.New("cancelled")
	if e = StreamSnapshotOpen(f, root, false, func() error { return sentinel }, func(Entry, bool) error { t.Fatal("cancelled producer emitted"); return nil }); !errors.Is(e, sentinel) {
		t.Fatal(e)
	}
}
