package dirpage_test

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"bkx/internal/dirpage"
	"bkx/internal/dirsnapshot"
	"bkx/internal/fsutil"
)

// Real filesystem -> descriptor enumeration -> disk projection -> adaptive
// page -> actual JSON wire contract. No services/bridge or Android runtime
// substitute is implied by this component integration test.
func TestNativeProjectionWireIntegration(t *testing.T) {
	root := t.TempDir()
	for i := 0; i < 4; i++ {
		root = filepath.Join(root, strings.Repeat("d", 180))
		if err := os.Mkdir(root, 0700); err != nil {
			t.Fatal(err)
		}
	}
	const total = 1103
	for i := 0; i < total; i++ {
		name := fmt.Sprintf("item-%04d.tar", i)
		if err := os.WriteFile(filepath.Join(root, name), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(root, "excluded"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(root, "item-folder.tar"), 0700); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(root)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	projection := `{"query":"item-","kind":"Files","sort":"Name","descending":true}`
	key := dirsnapshot.Key{ID: "wire-native", Owner: "android", Path: root, RequestedPath: root, Limit: 500, RequestedLimit: 500, Adaptive: true, Projection: projection}
	var cache dirsnapshot.DiskCache[fsutil.Entry]
	defer cache.Close()
	now := time.Now()
	captures := 0
	capture := func(emit dirsnapshot.Emit[fsutil.Entry]) error {
		captures++
		return fsutil.StreamSnapshotOpen(f, root, true, nil, func(row fsutil.Entry, isDir bool) error {
			size, mod := row.SizeBytes, row.ModifiedAtEpochMillis
			return emit(row.Path, dirsnapshot.Order{Name: row.Name, Directory: isDir, Kind: row.Kind, Size: &size, Modified: &mod}, row)
		})
	}
	request := dirpage.Request{Path: root, SnapshotID: key.ID, Hidden: true, Limit: 500, Enabled: true, Adaptive: true, Projection: projection}
	type traceRow struct {
		Page   *dirpage.Page  `json:"page"`
		Rows   []fsutil.Entry `json:"rows"`
		Replay bool           `json:"replay"`
	}
	var trace []traceRow
	verify := func(rows []fsutil.Entry, n, offset int, replay bool) {
		t.Helper()
		request.Offset = offset
		request.Replay = replay
		m, e := request.Build(root, "native", 500, len(rows), n, offset+len(rows) < n)
		if e != nil {
			t.Fatal(e)
		}
		raw, e := json.Marshal(m)
		if e != nil {
			t.Fatal(e)
		}
		var decoded dirpage.Page
		if e = json.Unmarshal(raw, &decoded); e != nil || decoded != *m {
			t.Fatal(decoded, e)
		}
		for i, row := range rows {
			if row.Name != fmt.Sprintf("item-%04d.tar", total-1-offset-i) {
				t.Fatal(offset, i, row.Name)
			}
		}
		trace = append(trace, traceRow{&decoded, rows, replay})
	}
	first, n, e := cache.Page(key, 0, now, nil, capture)
	if e != nil || n != total || len(first) == 0 || len(first) >= 500 {
		t.Fatal(n, len(first), e)
	}
	verify(first, n, 0, false)
	if e = os.Rename(filepath.Join(root, "item-0000.tar"), filepath.Join(root, "renamed")); e != nil {
		t.Fatal(e)
	}
	sentinel := errors.New("cancel page")
	if _, _, e = cache.Page(key, len(first), now, func() error { return sentinel }, nil); !errors.Is(e, sentinel) {
		t.Fatal(e)
	}
	for offset := len(first); offset < n; {
		rows, count, e := cache.Page(key, offset, now, nil, nil)
		if e != nil || count != n || len(rows) == 0 {
			t.Fatal(offset, count, e)
		}
		verify(rows, count, offset, false)
		offset += len(rows)
	}
	replay, count, e := cache.PageWithReplay(key, 0, true, now, nil, nil)
	if e != nil || len(replay) != len(first) || captures != 1 {
		t.Fatal(count, e, captures)
	}
	verify(replay, count, 0, true)
	if _, _, e = cache.Page(key, 0, now, nil, capture); !errors.Is(e, dirsnapshot.ErrExpired) {
		t.Fatal("implicit replay", e)
	}
	if name := os.Getenv("BKX_DIRECTORY_WIRE_TRACE"); name != "" {
		b, e := json.Marshal(trace)
		if e != nil {
			t.Fatal(e)
		}
		if e = os.WriteFile(name, b, 0600); e != nil {
			t.Fatal(e)
		}
	}
}
