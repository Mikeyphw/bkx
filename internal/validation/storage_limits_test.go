package validation

import (
	"math"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func TestSTG10ObservedFilesystemLimits(t *testing.T) {
	for _, tc := range []struct {
		magic    int64
		name     string
		limit    bool
		metadata bool
	}{{0x4d44, "fat", true, true}, {0x2011bab0, "exfat", false, true}, {0x65735546, "fuse", false, false}, {0xef53, "ext", false, false}, {123, "unknown", false, false}} {
		f, err := filesystemObservation(syscall.Statfs_t{Type: tc.magic, Bsize: 4096, Frsize: 1024, Bavail: 1024})
		if err != nil || f.Type != tc.name || (f.MaxFileBytes != nil) != tc.limit || f.POSIXMetadataUnavailable != tc.metadata || f.FreeBytes != 1024*1024 {
			t.Fatalf("%+v %v", f, err)
		}
		if tc.limit {
			if *f.MaxFileBytes != 4294967295 || f.CheckFileSize("x", 4294967295) != nil || f.CheckFileSize("x", 4294967296) == nil {
				t.Fatal("FAT boundary")
			}
		}
		split, w, e := f.ResolveArchiveSplit(nil)
		if e != nil {
			t.Fatal(e)
		}
		if tc.limit || tc.name == "fuse" {
			if split == nil || *split != FATMaxFileBytes || len(w) == 0 {
				t.Fatal("missing auto split")
			}
		} else if split != nil {
			t.Fatal("invented limit")
		}
		if !tc.limit && f.Metadata()["max_file_bytes_state"] != "unknown" {
			t.Fatal("false capability")
		}
	}
	f, err := filesystemObservation(syscall.Statfs_t{Type: 0x4d44, Bsize: 4096, Bavail: math.MaxUint64, Flags: 1})
	if err != nil || f.FreeBytes != math.MaxInt64 || f.CheckCapacity("x", 0) == nil {
		t.Fatalf("overflow or ro: %+v %v", f, err)
	}
	f.ReadOnly = false
	if f.CheckCapacity("x", math.MaxInt64) == nil || f.CheckFileSize("x", -1) == nil {
		t.Fatal("overflow or negative accepted")
	}
	big := FATMaxFileBytes + 1
	small := MinSplitSizeBytes
	for _, p := range []*int64{&big, &small} {
		got, _, e := f.ResolveArchiveSplit(p)
		if e != nil || got == nil || *got > FATMaxFileBytes || *got > *p {
			t.Fatal("bad effective split", got, e)
		}
	}
}
func TestSTG10FilesystemPathAndDescriptor(t *testing.T) {
	root := t.TempDir()
	d := filepath.Join(root, "a.b")
	if e := os.Mkdir(d, 0700); e != nil {
		t.Fatal(e)
	}
	want, e := ObserveFilesystem(d)
	if e != nil {
		t.Fatal(e)
	}
	got, e := ObserveFilesystem(filepath.Join(d, "extensionless", "file"))
	if e != nil || got.Type != want.Type {
		t.Fatal(got, e)
	}
	f, e := os.Open(d)
	if e != nil {
		t.Fatal(e)
	}
	defer f.Close()
	got, e = ObserveFilesystemFD(int(f.Fd()))
	if e != nil || got.Type != want.Type {
		t.Fatal(got, e)
	}
	bad := filepath.Join(root, "bad")
	if e = os.Symlink(filepath.Join(root, "missing"), bad); e != nil {
		t.Fatal(e)
	}
	if _, e = ObserveFilesystem(bad); e == nil {
		t.Fatal("dangling symlink accepted")
	}
	if _, e = ObserveFilesystem("content://provider/item"); e == nil {
		t.Fatal("invented provider observation")
	}
}
