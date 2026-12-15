package services

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestNativeDirectorySnapshotStableAcrossEqualCountMutation(t *testing.T) {
	root := t.TempDir()
	for _, name := range []string{"a", "b", "c", "d"} {
		if err := os.WriteFile(filepath.Join(root, name), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	d := New(nil)
	ctx := OperationContext{Owner: "android"}
	id := "00000000-0000-4000-8000-000000000001"
	page := func(offset int) (Result, error) {
		return d.filesystemList(ctx, map[string]any{"path": root, "limit": 2, "offset": offset, directorySnapshotField: id})
	}
	first, err := page(0)
	if err != nil || len(first.Artifacts) != 2 || !strings.Contains(first.Summary, "Listed 2 of 4") {
		t.Fatal(first, err)
	}
	if err = os.Rename(filepath.Join(root, "c"), filepath.Join(root, "x")); err != nil {
		t.Fatal(err)
	}
	second, err := page(2)
	if err != nil || len(second.Artifacts) != 2 || filepath.Base(second.Artifacts[0].Path) != "c" || filepath.Base(second.Artifacts[1].Path) != "d" {
		t.Fatal(second, err)
	}
	id = "00000000-0000-4000-8000-000000000002"
	if _, err = page(2); err == nil {
		t.Fatal("unknown continuation was re-enumerated")
	}
	if _, err = page(0); err != nil {
		t.Fatal(err)
	}
	refreshed, err := page(2)
	if err != nil || len(refreshed.Artifacts) != 2 || filepath.Base(refreshed.Artifacts[0].Path) != "d" || filepath.Base(refreshed.Artifacts[1].Path) != "x" {
		t.Fatal(refreshed, err)
	}
}

func TestRemoteDirectorySnapshotRunsOneListingPerGeneration(t *testing.T) {
	dir := t.TempDir()
	conf := filepath.Join(dir, "rclone.conf")
	runtime := filepath.Join(dir, "rclone")
	counter := filepath.Join(dir, "count")
	if err := os.WriteFile(conf, []byte("[drive]\ntype = local\n"), 0600); err != nil {
		t.Fatal(err)
	}
	body := "#!/bin/sh\nprintf 'x' >> \"$BKX_TEST_LIST_COUNTER\"\nprintf '%s\\n' '[{\"Name\":\"a\",\"Path\":\"a\",\"Size\":1},{\"Name\":\"b\",\"Path\":\"b\",\"Size\":1},{\"Name\":\"c\",\"Path\":\"c\",\"Size\":1}]'\n"
	if err := os.WriteFile(runtime, []byte(body), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("BKX_RCLONE_PATH", runtime)
	t.Setenv("BKX_RCLONE_CONFIG", conf)
	t.Setenv("BKX_TEST_LIST_COUNTER", counter)
	d := New(nil)
	var observed []Progress
	ctx := OperationContext{Owner: "android", Progress: func(p Progress) { observed = append(observed, p) }}
	id := "00000000-0000-4000-8000-000000000003"
	page := func(offset int) (Result, error) {
		return d.filesystemList(ctx, map[string]any{"path": "rclone://drive/root", "limit": 2, "offset": offset, directorySnapshotField: id})
	}
	if r, e := page(0); e != nil || len(r.Artifacts) != 2 {
		t.Fatal(r, e)
	}
	if r, e := page(2); e != nil || len(r.Artifacts) != 1 {
		t.Fatal(r, e)
	}
	if data, e := os.ReadFile(counter); e != nil || string(data) != "x" {
		t.Fatal(string(data), e)
	}
	if len(observed) != 1 || observed[0].Phase != "remote-listing" || observed[0].Message != "Reading remote directory entries." {
		t.Fatal("Remote enumeration progress must occur once and contain no remote identity", observed)
	}
	if err := os.WriteFile(conf, []byte("[drive]\ntype = local\n# changed\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := page(2); err == nil {
		t.Fatal("changed configuration did not invalidate snapshot")
	}
}

func TestDirectorySnapshotRejectsNonAndroidOwner(t *testing.T) {
	d := New(nil)
	_, err := d.filesystemList(OperationContext{Owner: "cli"}, map[string]any{"path": t.TempDir(), directorySnapshotField: "00000000-0000-4000-8000-000000000004"})
	if err == nil {
		t.Fatal("non-Android snapshot admitted")
	}
}

// Real native dispatcher listing through a symlink whose target contains the
// old continuation suffix. The metadata must remain unambiguous on both pages.
func TestStructuredDirectoryPageThroughUnknownAlias(t *testing.T) {
	root := t.TempDir()
	target := filepath.Join(root, "actual. More entries are available")
	if err := os.Mkdir(target, 0700); err != nil {
		t.Fatal(err)
	}
	alias := filepath.Join(root, "link")
	if err := os.Symlink(target, alias); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"a", "b", "c"} {
		if err := os.WriteFile(filepath.Join(target, name), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	d := New(nil)
	ctx := OperationContext{Owner: "android"}
	p := map[string]any{"path": alias, "limit": 2, "offset": 0, directorySnapshotField: "00000000-0000-4000-8000-000000000005", "directory_page_metadata": true}
	first, e := d.filesystemList(ctx, p)
	if e != nil || first.DirectoryPage == nil {
		t.Fatal(first, e)
	}
	m := first.DirectoryPage
	if m.RequestedPath != alias || m.ResolvedPath != target || !m.HasMore || m.Returned != 2 || m.Total != 3 || m.SnapshotID != p[directorySnapshotField] {
		t.Fatal(m)
	}
	p["offset"] = 2
	second, e := d.filesystemList(ctx, p)
	if e != nil || second.DirectoryPage == nil || second.DirectoryPage.HasMore || second.DirectoryPage.Returned != 1 || second.DirectoryPage.Offset != 2 {
		t.Fatal(second, e)
	}
	p["path"] = target
	if _, e = d.filesystemList(ctx, p); e == nil {
		t.Fatal("changed original request alias accepted")
	}
	// Legacy callers get the original envelope, including empty lists.
	delete(p, directorySnapshotField)
	delete(p, "directory_page_metadata")
	p["offset"] = 0
	legacy, e := d.filesystemList(ctx, p)
	if e != nil || legacy.DirectoryPage != nil {
		t.Fatal(legacy, e)
	}
	p["directory_page_metadata"] = true
	p["path"] = t.TempDir()
	empty, e := d.filesystemList(ctx, p)
	if e != nil || empty.DirectoryPage == nil || empty.DirectoryPage.Total != 0 || empty.DirectoryPage.HasMore {
		t.Fatal(empty, e)
	}
}

func TestDirectorySnapshotCancellationCanRetryConfirmedContinuation(t *testing.T) {
	root := t.TempDir()
	for _, name := range []string{"a", "b", "c"} {
		if e := os.WriteFile(filepath.Join(root, name), nil, 0600); e != nil {
			t.Fatal(e)
		}
	}
	d := New(nil)
	ctx := OperationContext{Owner: "android"}
	p := map[string]any{"path": root, "limit": 2, "offset": 0, directorySnapshotField: "00000000-0000-4000-8000-000000000006", "directory_page_metadata": true}
	if r, e := d.filesystemList(ctx, p); e != nil || r.DirectoryPage == nil || !r.DirectoryPage.HasMore {
		t.Fatal(r, e)
	}
	p["offset"] = 2
	cancelled := ctx
	cancelled.Cancelled = func() bool { return true }
	if _, e := d.filesystemList(cancelled, p); e == nil {
		t.Fatal("cancelled continuation accepted")
	}
	if r, e := d.filesystemList(ctx, p); e != nil || len(r.Artifacts) != 1 || filepath.Base(r.Artifacts[0].Path) != "c" {
		t.Fatal(r, e)
	}
}

// Exercises the actual dispatcher v2 path and permission/binding checks. This
// test must run with the full pinned module set; it is not a component fixture.
func TestAdaptiveProjectedDispatcherNativeReplay(t *testing.T) {
	root := t.TempDir()
	for _, name := range []string{"a.tar.gz", "b.tar.gz", "c.tar.gz", "d.txt"} {
		if e := os.WriteFile(filepath.Join(root, name), []byte(name), 0600); e != nil {
			t.Fatal(e)
		}
	}
	d := New(nil)
	defer d.CloseDirectorySnapshots()
	ctx := OperationContext{Owner: "android"}
	projection := `{"query":".tar","kind":"Files","sort":"Name","descending":true}`
	p := map[string]any{"path": root, "limit": 2, "offset": 0, directorySnapshotField: "00000000-0000-4000-8000-000000000007", "directory_page_metadata": true, "directory_adaptive_pages": true, "directory_projection": projection}
	first, e := d.filesystemList(ctx, p)
	if e != nil || first.DirectoryPage == nil || first.DirectoryPage.Version != 2 || first.DirectoryPage.Projection != projection || first.DirectoryPage.Total != 3 || len(first.Artifacts) != 2 || filepath.Base(first.Artifacts[0].Path) != "c.tar.gz" {
		t.Fatal(first, e)
	}
	if e = os.Rename(filepath.Join(root, "a.tar.gz"), filepath.Join(root, "changed")); e != nil {
		t.Fatal(e)
	}
	p["offset"] = 2
	next, e := d.filesystemList(ctx, p)
	if e != nil || next.DirectoryPage == nil || next.DirectoryPage.HasMore || len(next.Artifacts) != 1 || filepath.Base(next.Artifacts[0].Path) != "a.tar.gz" {
		t.Fatal(next, e)
	}
	p["directory_projection"] = `{"kind":"All","sort":"Name"}`
	if _, e = d.filesystemList(ctx, p); e == nil {
		t.Fatal("changed projection accepted")
	}
	p["directory_projection"] = projection
	p["offset"] = 0
	p["directory_replay"] = true
	again, e := d.filesystemList(ctx, p)
	if e != nil || len(again.Artifacts) != 2 || again.Artifacts[0].Path != first.Artifacts[0].Path {
		t.Fatal(again, e)
	}
	p[directorySnapshotField] = "00000000-0000-4000-8000-000000000008"
	if _, e = d.filesystemList(ctx, p); e == nil {
		t.Fatal("unknown replay recaptured directory")
	}
	delete(p, "directory_replay")
	delete(p, "directory_adaptive_pages")
	if _, e = d.filesystemList(ctx, p); e == nil {
		t.Fatal("unnegotiated projection accepted")
	}
}

// Exercise the dispatcher rather than just the rclone decoder: unknown sizes
// must stay unknown on both fixed and adaptive paths and not match size bounds.
func TestRemoteDirectoryUnknownMetadataAndInvalidUnicode(t *testing.T) {
	dir := t.TempDir()
	conf := filepath.Join(dir, "rclone.conf")
	runtime := filepath.Join(dir, "rclone")
	fixture := filepath.Join(dir, "listing.json")
	if err := os.WriteFile(conf, []byte("[drive]\ntype = local\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(runtime, []byte("#!/bin/sh\ncat \"$BKX_TEST_LIST_FIXTURE\"\n"), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("BKX_RCLONE_PATH", runtime)
	t.Setenv("BKX_RCLONE_CONFIG", conf)
	t.Setenv("BKX_TEST_LIST_FIXTURE", fixture)
	if err := os.WriteFile(fixture, []byte(`[{"Name":"negative","Path":"negative","Size":-1},{"Name":"missing","Path":"missing"},{"Name":"null","Path":"null","Size":null},{"Name":"zero","Path":"zero","Size":0}]`), 0600); err != nil {
		t.Fatal(err)
	}
	d := New(nil)
	defer d.CloseDirectorySnapshots()
	ctx := OperationContext{Owner: "android"}
	p := map[string]any{"path": "rclone://drive/root", "limit": 64, "offset": 0, "directory_page_metadata": true}
	check := func(r Result, e error) {
		t.Helper()
		if e != nil || len(r.Artifacts) != 4 {
			t.Fatal(r, e)
		}
		for _, a := range r.Artifacts {
			if strings.HasSuffix(a.Path, "/zero") {
				if a.SizeBytes == nil || *a.SizeBytes != 0 {
					t.Fatal(a)
				}
			} else if a.SizeBytes != nil {
				t.Fatal(a)
			}
		}
	}
	check(d.filesystemList(ctx, p))
	p[directorySnapshotField] = "00000000-0000-4000-8000-000000000091"
	p["directory_adaptive_pages"] = true
	check(d.filesystemList(ctx, p))
	p[directorySnapshotField] = "00000000-0000-4000-8000-000000000092"
	p["directory_projection"] = `{"kind":"Files","sort":"Name","max_size_exclusive":1}`
	r, e := d.filesystemList(ctx, p)
	if e != nil || len(r.Artifacts) != 1 || !strings.HasSuffix(r.Artifacts[0].Path, "/zero") {
		t.Fatal(r, e)
	}
	if err := os.WriteFile(fixture, []byte(`[{"Name":"\ud800","Path":"\ud800","Size":1}]`), 0600); err != nil {
		t.Fatal(err)
	}
	p[directorySnapshotField] = "00000000-0000-4000-8000-000000000093"
	delete(p, "directory_projection")
	if _, e = d.filesystemList(ctx, p); e == nil {
		t.Fatal("invalid Unicode accepted by adaptive listing")
	}
	delete(p, directorySnapshotField)
	delete(p, "directory_adaptive_pages")
	if _, e = d.filesystemList(ctx, p); e == nil {
		t.Fatal("invalid Unicode accepted by fixed listing")
	}
}

// POSIX filenames can contain non-UTF-8 bytes. Do not publish the replacement
// character as a different, potentially selectable filename on legacy pages.
func TestNativeDirectoryInvalidUnicodeNeverPublished(t *testing.T) {
	root := t.TempDir()
	if e := os.WriteFile(filepath.Join(root, "invalid-\xff"), nil, 0600); e != nil {
		t.Skipf("filesystem does not permit raw invalid UTF-8: %v", e)
	}
	d := New(nil)
	defer d.CloseDirectorySnapshots()
	ctx := OperationContext{Owner: "android"}
	p := map[string]any{"path": root, "limit": 64, "offset": 0, "directory_page_metadata": true}
	if _, e := d.filesystemList(ctx, p); e == nil {
		t.Fatal("invalid native identity accepted by fixed page")
	}
	p[directorySnapshotField] = "00000000-0000-4000-8000-000000000096"
	p["directory_adaptive_pages"] = true
	if _, e := d.filesystemList(ctx, p); e == nil {
		t.Fatal("invalid native identity accepted by adaptive page")
	}
}
