package transferops

import (
	"bkx/internal/validation"
	"math"
	"path/filepath"
	"testing"
)

func TestSTG10TransferFileLimitAndAggregateCapacity(t *testing.T) {
	root := t.TempDir()
	limit := validation.FATMaxFileBytes
	f := validation.FilesystemObservation{Type: "fat", MaxFileBytes: &limit, FreeBytes: math.MaxInt64}
	observe := func(string) (validation.FilesystemObservation, error) { return f, nil }
	m := Mapping{Destination: filepath.Join(root, "x"), SizeBytes: limit + 1}
	if e := preflightMappings([]Mapping{m}, observe); e == nil {
		t.Fatal("oversized file accepted")
	}
	m.SizeBytes = limit
	if e := preflightMappings([]Mapping{m}, observe); e != nil {
		t.Fatal(e)
	}
	f.FreeBytes = limit + 64*1024*1024
	if e := preflightMappings([]Mapping{m, {Destination: filepath.Join(root, "y"), SizeBytes: limit}}, observe); e == nil {
		t.Fatal("aggregate capacity accepted")
	}
}
