package dirsnapshot

import (
	"errors"
	"fmt"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestDiskIndexBeyondOldCapacity(t *testing.T) {
	t.Setenv("TMPDIR", t.TempDir())
	var cache DiskCache[string]
	defer cache.Close()
	k := key("large")
	k.Limit = 500
	const count = 52003
	captures := 0
	capture := func(emit Emit[string]) error {
		captures++
		for i := count - 1; i >= 0; i-- {
			name := fmt.Sprintf("file-%06d", i)
			if e := emit(name, Order{Name: name}, name+strings.Repeat("x", 260)); e != nil {
				return e
			}
		}
		return nil
	}
	p, n, e := cache.Page(k, 0, time.Now(), nil, capture)
	if e != nil || n != count || len(p) != 500 || !strings.HasPrefix(p[0], "file-000000") {
		t.Fatal(n, len(p), e)
	}
	for _, offset := range []int{500, 50000, 52000, 1000} {
		p, n, e = cache.Page(k, offset, time.Now(), nil, nil)
		if e != nil || n != count || !strings.HasPrefix(p[0], fmt.Sprintf("file-%06d", offset)) {
			t.Fatal(offset, n, e)
		}
	}
	if captures != 1 {
		t.Fatal(captures)
	}
	if d, e := os.ReadDir(os.TempDir()); e != nil || len(d) != 0 {
		t.Fatal("nonanonymous snapshot files", d, e)
	}
	cache.Invalidate(k)
	if _, _, e = cache.Page(k, 500, time.Now(), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
func TestDiskIndexDuplicateAcrossRunsAndSortClasses(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("duplicate")
	_, _, e := c.Page(k, 0, time.Now(), nil, func(emit Emit[string]) error {
		for i := 0; i < diskChunkRows+1; i++ {
			n := fmt.Sprint(i)
			if e := emit(n, Order{Name: n}, n); e != nil {
				return e
			}
		}
		return emit("0", Order{Directory: true, Name: "different"}, "duplicate")
	})
	if !errors.Is(e, ErrDuplicate) {
		t.Fatal(e)
	}
	if _, _, e = c.Page(k, 500, time.Now(), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
func TestDiskIndexOrderingAndEmpty(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("order")
	k.Limit = 2
	p, n, e := c.Page(k, 0, time.Now(), nil, func(emit Emit[string]) error {
		for _, x := range []struct {
			name, id string
			dir      bool
		}{{"a", "a", false}, {"A", "A", false}, {"z", "z", true}, {"a", "a2", false}} {
			if e := emit(x.id, Order{Directory: x.dir, Name: x.name}, x.id); e != nil {
				return e
			}
		}
		return nil
	})
	if e != nil || n != 4 || fmt.Sprint(p) != "[z A]" {
		t.Fatal(p, n, e)
	}
	p, n, e = c.Page(k, 2, time.Now(), nil, nil)
	if e != nil || fmt.Sprint(p) != "[a a2]" {
		t.Fatal(p, n, e)
	}
	p, n, e = c.Page(key("empty"), 0, time.Now(), nil, func(Emit[string]) error { return nil })
	if e != nil || len(p) != 0 || n != 0 {
		t.Fatal(p, n, e)
	}
}
func TestDiskIndexConcurrentCapturesQueuedCancellationAndIsolation(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	started := make(chan string, 2)
	release := make(chan struct{})
	results := make(chan error, 2)
	for _, id := range []string{"one", "two"} {
		go func(id string) {
			_, _, e := c.Page(key(id), 0, time.Now(), nil, func(emit Emit[string]) error { started <- id; <-release; return emit(id, Order{Name: id}, id) })
			results <- e
		}(id)
	}
	for i := 0; i < 2; i++ {
		select {
		case <-started:
		case <-time.After(3 * time.Second):
			close(release)
			t.Fatal("captures serialized")
		}
	}
	var cancel atomic.Bool
	sentinel := errors.New("cancelled")
	done := make(chan error, 1)
	go func() {
		_, _, e := c.Page(key("third"), 0, time.Now(), func() error {
			if cancel.Load() {
				return sentinel
			}
			return nil
		}, func(Emit[string]) error { return errors.New("queued capture ran") })
		done <- e
	}()
	cancel.Store(true)
	select {
	case e := <-done:
		if !errors.Is(e, sentinel) {
			t.Error(e)
		}
	case <-time.After(time.Second):
		t.Error("queued request could not cancel")
	}
	c.Invalidate(key("one"))
	close(release)
	a, b := <-results, <-results
	if !((errors.Is(a, ErrExpired) && b == nil) || (errors.Is(b, ErrExpired) && a == nil)) {
		t.Fatal(a, b)
	}
}
func TestDiskIndexCancelledContinuationRetry(t *testing.T) {
	var c DiskCache[int]
	defer c.Close()
	k := key("retry")
	k.Limit = 1
	now := time.Now()
	_, _, e := c.Page(k, 0, now, nil, func(emit Emit[int]) error {
		for i := 0; i < 3; i++ {
			s := fmt.Sprint(i)
			if e := emit(s, Order{Name: s}, i); e != nil {
				return e
			}
		}
		return nil
	})
	if e != nil {
		t.Fatal(e)
	}
	sentinel := errors.New("cancelled")
	if _, _, e = c.Page(k, 1, now, func() error { return sentinel }, nil); !errors.Is(e, sentinel) {
		t.Fatal(e)
	}
	p, n, e := c.Page(k, 1, now, nil, nil)
	if e != nil || n != 3 || p[0] != 1 {
		t.Fatal(p, n, e)
	}
	if _, _, e = c.Page(k, 1, now.Add(lifetime+time.Second), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
func TestDiskIndexOversizedRecordAndCancellation(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("oversize")
	if _, _, e := c.Page(k, 0, time.Now(), nil, func(emit Emit[string]) error {
		return emit("a", Order{Name: "a"}, strings.Repeat("x", diskMaxRecord+1))
	}); !errors.Is(e, ErrCapacity) {
		t.Fatal(e)
	}
	sentinel := errors.New("cancelled")
	var checks int
	if _, _, e := c.Page(k, 0, time.Now(), func() error {
		checks++
		if checks > 100 {
			return sentinel
		}
		return nil
	}, func(emit Emit[string]) error {
		for i := 0; i < 10000; i++ {
			s := fmt.Sprint(i)
			if e := emit(s, Order{Name: s}, s); e != nil {
				return e
			}
		}
		return nil
	}); !errors.Is(e, sentinel) {
		t.Fatal(e)
	}
	if _, _, e := c.Page(k, 500, time.Now(), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}

func TestDiskIndexOversizedPageReturnsExplicitCapacityFailure(t *testing.T) {
	var c DiskCache[string]
	defer c.Close()
	k := key("oversize-page")
	_, _, e := c.Page(k, 0, time.Now(), nil, func(emit Emit[string]) error {
		for i := 0; i < 500; i++ {
			name := fmt.Sprintf("%04d", i)
			if e := emit(name, Order{Name: name}, strings.Repeat("x", 8192)); e != nil {
				return e
			}
		}
		return nil
	})
	if !errors.Is(e, ErrPageCapacity) {
		t.Fatal(e)
	}
	if _, _, e = c.Page(k, 500, time.Now(), nil, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
