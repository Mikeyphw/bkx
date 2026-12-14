package archiveio

import (
	"bkx/internal/validation"
	"bytes"
	"math"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestSTG10AutomaticSplitAndMetadata(t *testing.T) {
	src := fixtureTree(t)
	file := filepath.Join(src, "large")
	payload := bytes.Repeat([]byte("stg10!"), int(validation.MinSplitSizeBytes/2))
	if e := os.WriteFile(file, payload, 0640); e != nil {
		t.Fatal(e)
	}
	stamp := time.Unix(1700000000, 0)
	for _, p := range []string{file, filepath.Join(src, "nested")} {
		if e := os.Chtimes(p, stamp, stamp); e != nil {
			t.Fatal(e)
		}
	}
	if e := os.Chmod(filepath.Join(src, "nested"), 0710); e != nil {
		t.Fatal(e)
	}
	limit := validation.MinSplitSizeBytes
	probe := func(string) (validation.FilesystemObservation, error) {
		return validation.FilesystemObservation{Type: "fat", MaxFileBytes: &limit, FreeBytes: math.MaxInt64, POSIXMetadataUnavailable: true}, nil
	}
	for _, ext := range []string{"tar", "zip"} {
		t.Run(ext, func(t *testing.T) {
			out := filepath.Join(t.TempDir(), "test."+ext)
			spec := createSpec(src, out, "none", 0)
			r, e := createWithFilesystem(spec, false, nil, probe)
			if e != nil || len(r.SplitParts) < 2 || r.MultipartManifestPath == "" {
				t.Fatalf("%+v %v", r, e)
			}
			for _, p := range r.SplitParts {
				st, e := os.Stat(p)
				if e != nil || st.Size() > limit {
					t.Fatal(p, e)
				}
			}
			target := filepath.Join(t.TempDir(), "restored")
			restored, e := ExtractRestore(restoreSpec(out, target), nil)
			if e != nil || !restored.Success {
				t.Fatalf("%+v %v", restored, e)
			}
			got, e := os.ReadFile(filepath.Join(target, "source", "large"))
			if e != nil || !bytes.Equal(got, payload) {
				t.Fatal("content", e)
			}
			for p, mode := range map[string]os.FileMode{"large": 0640, "nested": 0710} {
				st, e := os.Stat(filepath.Join(target, "source", p))
				if e != nil || st.Mode().Perm() != mode || st.ModTime().Unix() != stamp.Unix() {
					t.Fatalf("metadata %s: %v %v", p, st, e)
				}
			}
			if e := RequireArchiveOutputSetAbsent(out); e == nil {
				t.Fatal("existing output accepted")
			}
		})
	}
}
func TestSTG10RestoreRejectsOversizedMemberBeforeMutation(t *testing.T) {
	dest := filepath.Join(t.TempDir(), "restored")
	limit := validation.FATMaxFileBytes
	observe := func(string) (validation.FilesystemObservation, error) {
		return validation.FilesystemObservation{Type: "fat", MaxFileBytes: &limit, FreeBytes: math.MaxInt64}, nil
	}
	if _, e := preflightRestoreStorage(dest, []restoreMember{{Name: "large", Size: limit + 1}}, observe); e == nil {
		t.Fatal("oversized accepted")
	}
	if _, e := os.Lstat(dest); !os.IsNotExist(e) {
		t.Fatal("mutated")
	}
	if _, e := preflightRestoreStorage(dest, []restoreMember{{Name: "large", Size: limit}}, observe); e != nil {
		t.Fatal(e)
	}
}
