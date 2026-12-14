package storageguard

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestDirectoryReplacementRefused(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "volume")
	if e := os.Mkdir(path, 0700); e != nil {
		t.Fatal(e)
	}
	d, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer d.Close()
	if e = os.WriteFile(filepath.Join(d.FDPath(), "staged"), []byte("old"), 0600); e != nil {
		t.Fatal(e)
	}
	if e = os.Rename(path, path+"-detached"); e != nil {
		t.Fatal(e)
	}
	if e = os.Mkdir(path, 0700); e != nil {
		t.Fatal(e)
	}
	if e = d.Check(); !errors.Is(e, ErrChanged) {
		t.Fatalf("expected replacement refusal, got %v", e)
	}
	if e = d.RenameNoReplace("staged", "final"); !errors.Is(e, ErrChanged) {
		t.Fatalf("rename accepted: %v", e)
	}
	if _, e = os.Stat(filepath.Join(path, "final")); !os.IsNotExist(e) {
		t.Fatalf("replacement modified: %v", e)
	}
	if b, e := os.ReadFile(filepath.Join(path+"-detached", "staged")); e != nil || string(b) != "old" {
		t.Fatalf("original changed: %q %v", b, e)
	}
}
func TestAtomicNoReplace(t *testing.T) {
	d, e := Open(t.TempDir())
	if e != nil {
		t.Fatal(e)
	}
	defer d.Close()
	for _, n := range []string{"stage", "final"} {
		if e = os.WriteFile(filepath.Join(d.FDPath(), n), []byte(n), 0600); e != nil {
			t.Fatal(e)
		}
	}
	if e = d.RenameNoReplace("stage", "final"); !errors.Is(e, os.ErrExist) {
		t.Fatalf("expected collision refusal: %v", e)
	}
	if e = d.RenameNoReplace("stage", "new"); e != nil {
		t.Fatal(e)
	}
	if b, e := os.ReadFile(filepath.Join(d.Path(), "new")); e != nil || string(b) != "stage" {
		t.Fatalf("wrong output: %q %v", b, e)
	}
}

func TestSourceRootReplacement(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "source")
	if e := os.WriteFile(path, []byte("old"), 0600); e != nil {
		t.Fatal(e)
	}
	s, e := BindSources([]string{path})
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	if e = os.Rename(path, path+"-old"); e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(path, []byte("new"), 0600); e != nil {
		t.Fatal(e)
	}
	if e = s.Check(); !errors.Is(e, ErrChanged) {
		t.Fatalf("expected source replacement refusal: %v", e)
	}
}
func TestCreateDirectoryRefusesInsertedSymlink(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "missing", "child")
	d, e := OpenAncestor(path)
	if e != nil {
		t.Fatal(e)
	}
	defer d.Close()
	other := t.TempDir()
	if e = os.Symlink(other, filepath.Join(root, "missing")); e != nil {
		t.Fatal(e)
	}
	if nested, e := d.CreateDirectory(path); e == nil {
		nested.Close()
		t.Fatal("followed inserted symlink")
	}
	if _, e = os.Stat(filepath.Join(other, "child")); !os.IsNotExist(e) {
		t.Fatalf("wrote through inserted symlink: %v", e)
	}
}

func TestBoundCrossDirectoryRenameAndNoCreate(t *testing.T) {
	root, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	if d, e := root.OpenDirectory(filepath.Join(root.Path(), "absent")); e == nil {
		d.Close()
		t.Fatal("opened missing descendant")
	}
	if _, e := os.Stat(filepath.Join(root.Path(), "absent")); !os.IsNotExist(e) {
		t.Fatal("open created directory", e)
	}
	a, e := root.CreateDirectory(filepath.Join(root.Path(), "a"))
	if e != nil {
		t.Fatal(e)
	}
	defer a.Close()
	b, e := root.CreateDirectory(filepath.Join(root.Path(), "b"))
	if e != nil {
		t.Fatal(e)
	}
	defer b.Close()
	if e = os.WriteFile(filepath.Join(a.FDPath(), "staged"), []byte("input"), 0600); e != nil {
		t.Fatal(e)
	}
	if e = os.Rename(b.Path(), b.Path()+"-old"); e != nil {
		t.Fatal(e)
	}
	if e = os.Mkdir(b.Path(), 0700); e != nil {
		t.Fatal(e)
	}
	if e = b.RenameFromNoReplace(a, "staged", "final"); !errors.Is(e, ErrChanged) {
		t.Fatal("replacement accepted", e)
	}
	if _, e = os.Stat(filepath.Join(b.Path(), "final")); !os.IsNotExist(e) {
		t.Fatal("replacement modified", e)
	}
	if _, e = os.Stat(filepath.Join(a.Path(), "staged")); e != nil {
		t.Fatal("source removed", e)
	}
}
