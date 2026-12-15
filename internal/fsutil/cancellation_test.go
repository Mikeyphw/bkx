package fsutil

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"testing"
)

func TestDirectoryCaptureCancelsBetweenReadBatches(t *testing.T) {
	dir := t.TempDir()
	for i := 0; i < 800; i++ {
		if err := os.WriteFile(filepath.Join(dir, fmt.Sprint(i)), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	sentinel := errors.New("cancelled")
	calls := 0
	entries, err := readDirectoryWithCheck(dir, 1000, func() error {
		calls++
		if calls == 3 {
			return sentinel
		}
		return nil
	})
	if !errors.Is(err, sentinel) || entries != nil || calls != 3 {
		t.Fatalf("partial capture: %d %v %d", len(entries), err, calls)
	}
}
