package dirsnapshot

import (
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"
)

func key(id string) Key {
	return Key{ID: id, Owner: "android", Path: "/storage/test", Identity: "dev:inode", Hidden: true, Limit: 500}
}
func items(n int) []Item[int] {
	v := make([]Item[int], n)
	for i := range v {
		v[i] = Item[int]{Identity: fmt.Sprint(i), Value: i, Bytes: 128}
	}
	return v
}
func TestStablePagesSingleCapture(t *testing.T) {
	var c Cache[int]
	now := time.Now()
	k := key("A")
	calls := 0
	rows := items(1002)
	capture := func() ([]Item[int], error) { calls++; return rows, nil }
	p, total, e := c.Page(k, 0, now, capture)
	if e != nil || total != 1002 || len(p) != 500 {
		t.Fatal(p, total, e)
	}
	p[0] = -1
	rows[500].Value = -2
	for _, offset := range []int{500, 1000} {
		p, total, e = c.Page(k, offset, now, capture)
		if e != nil || total != 1002 || p[0] != offset {
			t.Fatal(offset, total, e)
		}
	}
	if calls != 1 {
		t.Fatal(calls)
	}
}
func TestBindingsExpiryAndNoSilentRecapture(t *testing.T) {
	var c Cache[int]
	now := time.Now()
	k := key("A")
	capture := func() ([]Item[int], error) { return items(1002), nil }
	if _, _, e := c.Page(k, 0, now, capture); e != nil {
		t.Fatal(e)
	}
	never := func() ([]Item[int], error) { t.Fatal("unexpected recapture"); return nil, nil }
	for _, mut := range []func(*Key){func(k *Key) { k.Path = "/different" }, func(k *Key) { k.Hidden = false }, func(k *Key) { k.Identity = "different" }, func(k *Key) { k.Owner = "other" }, func(k *Key) { k.Limit = 250 }, func(k *Key) { k.RequestedLimit = 1500 }, func(k *Key) { k.RequestedPath = "/another-alias" }, func(k *Key) { k.ID = "different" }} {
		x := k
		mut(&x)
		if _, _, e := c.Page(x, 500, now, never); !errors.Is(e, ErrExpired) {
			t.Fatal(x, e)
		}
	}
	if _, _, e := c.Page(k, 500, now.Add(lifetime+time.Second), never); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
func TestBoundsAndDuplicate(t *testing.T) {
	var c Cache[int]
	now := time.Now()
	k := key("A")
	r := items(501)
	r[500].Identity = r[0].Identity
	if _, _, e := c.Page(k, 0, now, func() ([]Item[int], error) { return r, nil }); !errors.Is(e, ErrDuplicate) {
		t.Fatal(e)
	}
	r = items(501)
	r[0].Bytes = MaxBytes
	if _, _, e := c.Page(k, 0, now, func() ([]Item[int], error) { return r, nil }); !errors.Is(e, ErrCapacity) {
		t.Fatal(e)
	}
	for i := 0; i < maxSnapshots+1; i++ {
		if _, _, e := c.Page(key(fmt.Sprint(i)), 0, now, func() ([]Item[int], error) { return items(501), nil }); e != nil {
			t.Fatal(e)
		}
	}
	if _, _, e := c.Page(key("0"), 500, now, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
func TestConcurrentPagesAndInvalidation(t *testing.T) {
	var c Cache[int]
	now := time.Now()
	k := key("A")
	if _, _, e := c.Page(k, 0, now, func() ([]Item[int], error) { return items(1002), nil }); e != nil {
		t.Fatal(e)
	}
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if p, n, e := c.Page(k, 500, now, nil); e != nil || n != 1002 || p[0] != 500 {
				t.Error(n, e)
			}
		}()
	}
	wg.Wait()
	c.Invalidate(k)
	if _, _, e := c.Page(k, 500, now, nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
