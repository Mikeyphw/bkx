package dirsnapshot

import (
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestAdaptiveProjectionPagesBoundedAndStable(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("projection")
	k.Adaptive = true
	k.Limit = 500
	k.Projection = `{"query":"archive","kind":"Files","sort":"Size","descending":true,"folders_first":true,"extensions":["tar.gz"],"min_size":10,"max_size_exclusive":2000,"min_modified":100,"max_modified":200}`
	calls := 0
	capture := func(emit Emit[string]) error {
		calls++
		for i := 0; i < 1000; i++ {
			name := fmt.Sprintf("archive-%04d.tar.gz", i)
			size, mt := int64(i+10), int64(150)
			if e := emit(name, Order{Name: name, Kind: "file", Size: &size, Modified: &mt}, name+strings.Repeat("x", 8192)); e != nil {
				return e
			}
		}
		size, mt := int64(99), int64(150)
		return emit("directory", Order{Name: "archive.tar.gz", Kind: "directory", Directory: true, Size: &size, Modified: &mt}, "excluded")
	}
	now := time.Now()
	first, n, e := c.Page(k, 0, now, nil, capture)
	if e != nil || n != 1000 || len(first) < 1 || len(first) >= 500 || !strings.HasPrefix(first[0], "archive-0999") {
		t.Fatal(len(first), n, e)
	}
	// Starting at zero again is not an implicit replay. The caller must
	// explicitly bind a replay to this snapshot.
	if _, _, e = c.Page(k, 0, now, nil, capture); !errors.Is(e, ErrExpired) || calls != 1 {
		t.Fatal("implicit zero-offset replay", e, calls)
	}
	// A forged boundary or changed projection cannot expose a page.
	if _, _, e = c.Page(k, len(first)-1, now, nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
	other := k
	other.Projection = strings.Replace(k.Projection, `"Files"`, `"Other"`, 1)
	if _, _, e = c.Page(other, len(first), now, nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
	if len(first)*(8192+32) > adaptivePageBytes {
		t.Fatal("first page exceeded Binder-safe budget")
	}
	offset := len(first)
	for offset < n {
		p, total, e := c.Page(k, offset, now, nil, nil)
		if e != nil || total != n || len(p) == 0 {
			t.Fatal(offset, total, e)
		}
		for j, row := range p {
			if !strings.HasPrefix(row, fmt.Sprintf("archive-%04d", n-1-offset-j)) {
				t.Fatal(offset, j)
			}
		}
		offset += len(p)
	}
	again, total, e := c.PageWithReplay(k, 0, true, now, nil, capture)
	if e != nil || total != n || len(again) != len(first) || again[0] != first[0] || calls != 1 {
		t.Fatal(total, len(again), calls, e)
	}
	c.Invalidate(k)
	if _, _, e = c.PageWithReplay(k, 0, true, now, nil, capture); !errors.Is(e, ErrExpired) || calls != 1 {
		t.Fatal(e, calls)
	}
}
func TestProjectionRejectsDuplicatesEvenWhenFilteredOut(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("excluded-duplicates")
	k.Adaptive = true
	k.Projection = `{"query":"absent","kind":"All","sort":"Name"}`
	_, _, e := c.Page(k, 0, time.Now(), nil, func(emit Emit[string]) error {
		if e := emit("dup", Order{Name: "a", Kind: "file"}, "a"); e != nil {
			return e
		}
		return emit("dup", Order{Name: "b", Kind: "file"}, "b")
	})
	if !errors.Is(e, ErrDuplicate) {
		t.Fatal(e)
	}
}
func TestProjectionOrderingKnownValuesAndStableTies(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("sort")
	k.Adaptive = true
	k.Projection = `{"kind":"All","sort":"Size","descending":true,"folders_first":true}`
	x, y := int64(20), int64(10)
	p, total, e := c.Page(k, 0, time.Now(), nil, func(emit Emit[string]) error {
		for _, o := range []Order{{Name: "folder", Directory: true, Kind: "directory"}, {Name: "z", Kind: "file", Size: &x}, {Name: "a", Kind: "file", Size: &x}, {Name: "b", Kind: "file", Size: &y}, {Name: "missing", Kind: "file"}, {Name: "link", Kind: "symlink"}} {
			if e := emit(o.Name, o, o.Name); e != nil {
				return e
			}
		}
		return nil
	})
	if e != nil || total != 6 || fmt.Sprint(p) != "[folder a z b link missing]" {
		t.Fatal(p, total, e)
	}
}
func TestAdaptiveSnapshotIdleAndAbsoluteExpiry(t *testing.T) {
	var c DiskCache[int]
	defer c.Close()
	k := key("lease")
	k.Limit = 1
	k.Adaptive = true
	now := time.Now()
	capture := func(emit Emit[int]) error {
		for i := 0; i < 3; i++ {
			s := fmt.Sprint(i)
			if e := emit(s, Order{Name: s}, i); e != nil {
				return e
			}
		}
		return nil
	}
	if _, _, e := c.Page(k, 0, now, nil, capture); e != nil {
		t.Fatal(e)
	}
	for elapsed := 4 * time.Minute; elapsed < diskMaxLifetime; elapsed += 4 * time.Minute {
		if p, _, e := c.Page(k, 1, now.Add(elapsed), nil, nil); e != nil || p[0] != 1 {
			t.Fatal(elapsed, e)
		}
	}
	if _, _, e := c.Page(k, 1, now.Add(diskMaxLifetime+time.Second), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
	k.ID = "idle"
	if _, _, e := c.Page(k, 0, now, nil, capture); e != nil {
		t.Fatal(e)
	}
	if _, _, e := c.Page(k, 1, now.Add(lifetime+time.Second), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
func TestInvalidProjectionRequests(t *testing.T) {
	for _, raw := range []string{`null`, `{}`, `{"kind":"All","sort":"Name","path":"/private"}`, `{"kind":"All","sort":"Name","extensions":["../x"]}`, `{"kind":"All","sort":"Name","min_size":2,"max_size_exclusive":1}`, `{"kind":"All","sort":"Name"} {}`, `{"kind":"All","sort":"Unknown"}`} {
		if _, e := ParseProjection(raw); e == nil {
			t.Fatal(raw)
		}
	}
}

func TestCancelledProjectionCannotPublishPartialIndex(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("cancel-projection")
	k.Adaptive = true
	k.Projection = `{"kind":"All","sort":"Name","descending":true}`
	sentinel := errors.New("cancelled before merge")
	cancelled := false
	check := func() error {
		if cancelled {
			return sentinel
		}
		return nil
	}
	_, _, e := c.Page(k, 0, time.Now(), check, func(emit Emit[string]) error {
		for i := 0; i < 10000; i++ {
			s := fmt.Sprint(i)
			if e := emit(s, Order{Name: s, Kind: "file"}, s); e != nil {
				return e
			}
		}
		cancelled = true
		return nil
	})
	if !errors.Is(e, sentinel) {
		t.Fatal(e)
	}
	if _, _, e = c.PageWithReplay(k, 0, true, time.Now(), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}

func TestExceptionalUnicodeProjection(t *testing.T) {
	for _, pair := range [][2]string{{"İ", "ı"}, {"Σ", "ς"}, {"K", "k"}, {"ẞ", "ß"}, {"𐐀", "𐐨"}, {"Ა", "ა"}} {
		if !containsFold(pair[0], pair[1]) {
			t.Fatalf("%q did not match %q", pair[0], pair[1])
		}
	}
	var c DiskCache[string]
	defer c.Close()
	k := key("unicode")
	k.Adaptive = true
	k.Projection = `{"kind":"All","sort":"Name","extensions":[]}`
	names := []string{"𐀀", "\ue000", "ς", "Σ", "σ", "İ", "ı", "I", "K", "K", "k", "𐐨", "𐐀"}
	expected := []string{"I", "İ", "ı", "K", "k", "K", "Σ", "ς", "σ", "\ue000", "𐀀", "𐐀", "𐐨"}
	rows, total, e := c.Page(k, 0, time.Now(), nil, func(emit Emit[string]) error {
		for _, n := range names {
			if e := emit(n, Order{Name: n, Kind: "file"}, n); e != nil {
				return e
			}
		}
		return nil
	})
	if e != nil || total != len(names) || fmt.Sprint(rows) != fmt.Sprint(expected) {
		t.Fatal(rows, total, e)
	}
	for _, raw := range []string{`{"kind":"All","sort":"Name","query":"\ud800"}`, `{"kind":"All","sort":"Name","query":"\udc00"}`, `{"kind":"All","sort":"Name","query":"\ud800\u0041"}`} {
		if _, e := ParseProjection(raw); e == nil {
			t.Fatal("accepted invalid surrogate", raw)
		}
	}
	for _, raw := range []string{`{"kind":"All","sort":"Name","query":"\ud801\udc00"}`, `{"kind":"All","sort":"Name","query":"\\ud800"}`} {
		if _, e := ParseProjection(raw); e != nil {
			t.Fatal(e)
		}
	}
}
