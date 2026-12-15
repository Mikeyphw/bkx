package fsutil

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func TestStatAndListParityShape(t *testing.T) {
	root := t.TempDir()
	if err := os.Mkdir(filepath.Join(root, "Dir"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "b.txt"), []byte("bb"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "A.txt"), []byte("a"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, ".hidden"), []byte("h"), 0o644); err != nil {
		t.Fatal(err)
	}

	got, err := List(root, false, 250, 0)
	if err != nil {
		t.Fatal(err)
	}
	if got.TotalCount != 3 || len(got.Entries) != 3 || got.More {
		t.Fatalf("unexpected list result: %#v", got)
	}
	if got.Entries[0].Name != "Dir" || got.Entries[0].Kind != "directory" {
		t.Fatalf("directory-first sort mismatch: %#v", got.Entries)
	}
	if got.Entries[1].Name != "A.txt" || got.Entries[2].Name != "b.txt" {
		t.Fatalf("casefold/name sort mismatch: %#v", got.Entries)
	}
	stat, err := Stat(filepath.Join(root, "b.txt"))
	if err != nil {
		t.Fatal(err)
	}
	if stat.Kind != "file" || stat.SizeBytes != 2 {
		t.Fatalf("unexpected stat: %#v", stat)
	}
}

func TestListPaginationAndSymlinkLstat(t *testing.T) {
	root := t.TempDir()
	target := filepath.Join(root, "target")
	if err := os.Mkdir(target, 0o755); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(root, "link")
	if err := os.Symlink(target, link); err != nil {
		t.Skipf("symlink unavailable: %v", err)
	}
	got, err := List(root, true, 1, 0)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Entries) != 1 || !got.More {
		t.Fatalf("pagination mismatch: %#v", got)
	}
	all, err := List(root, true, 10, 0)
	if err != nil {
		t.Fatal(err)
	}
	kinds := map[string]string{}
	for _, e := range all.Entries {
		kinds[e.Name] = e.Kind
	}
	if kinds["link"] != "symlink" {
		t.Fatalf("expected lstat symlink kind: %#v", kinds)
	}
}

func TestStatMissing(t *testing.T) {
	if _, err := Stat(filepath.Join(t.TempDir(), "missing")); err == nil {
		t.Fatal("expected missing-path error")
	}
}

func TestListWithCheckCancellationAndPagination(t *testing.T) {
	root := t.TempDir()
	for i := 0; i < 80; i++ {
		if err := os.WriteFile(filepath.Join(root, fmt.Sprintf("File-%03d", i)), []byte("data"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	for _, name := range []string{"Z-dir", "a-dir"} {
		if err := os.Mkdir(filepath.Join(root, name), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink(filepath.Join(root, "Z-dir"), filepath.Join(root, "A-link")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(root, "missing"), filepath.Join(root, "broken")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, ".hidden"), nil, 0o644); err != nil {
		t.Fatal(err)
	}
	full, err := List(root, false, 1000, 0)
	if err != nil {
		t.Fatal(err)
	}
	if full.TotalCount != 84 || full.Entries[0].Name != "a-dir" || full.Entries[1].Name != "A-link" || full.Entries[1].Kind != "symlink" || full.Entries[2].Name != "Z-dir" || full.Entries[3].Name != "broken" || full.Entries[3].Kind != "symlink" {
		t.Fatalf("unexpected ordering or metadata: %#v", full)
	}
	checks := 0
	page, err := ListWithCheck(root, false, 10, 13, func() error { checks++; return nil })
	if err != nil || checks < 4 || !page.More || page.TotalCount != full.TotalCount || !reflect.DeepEqual(page.Entries, full.Entries[13:23]) {
		t.Fatalf("page: %#v, checks=%d, error=%v", page, checks, err)
	}
	sentinel := errors.New("cancel listing")
	for _, stop := range []int{1, 3, 5} {
		checks = 0
		got, err := ListWithCheck(root, false, 10, 0, func() error {
			checks++
			if checks == stop {
				return sentinel
			}
			return nil
		})
		if !errors.Is(err, sentinel) || got.TotalCount != 0 || len(got.Entries) != 0 {
			t.Fatalf("partial result on cancellation at %d: %#v, %v", stop, got, err)
		}
	}
}
