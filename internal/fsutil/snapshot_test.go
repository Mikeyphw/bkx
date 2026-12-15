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
