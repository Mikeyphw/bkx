package dirsnapshot

import (
	"errors"
	"sync/atomic"
	"testing"
	"time"
)

func TestQueuedSnapshotCanCancelWhileAnotherCaptureHoldsLock(t *testing.T) {
	var cache Cache[int]
	started, release, finished := make(chan struct{}), make(chan struct{}), make(chan struct{})
	defer close(release)
	go func() {
		defer close(finished)
		_, _, _ = cache.Page(Key{ID: "first", Limit: 1}, 0, time.Now(), func() ([]Item[int], error) {
			close(started)
			<-release
			return []Item[int]{{Identity: "first", Value: 1, Bytes: 1}}, nil
		})
	}()
	<-started
	var cancel atomic.Bool
	sentinel := errors.New("cancelled")
	result := make(chan error, 1)
	go func() {
		_, _, err := cache.PageWithCheck(Key{ID: "second", Limit: 1}, 0, time.Now(), func() error {
			if cancel.Load() {
				return sentinel
			}
			return nil
		}, func() ([]Item[int], error) { return nil, errors.New("queued capture should not run") })
		result <- err
	}()
	cancel.Store(true)
	select {
	case err := <-result:
		if !errors.Is(err, sentinel) {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("queued request blocked on capture")
	}
	select {
	case <-finished:
		t.Fatal("unrelated capture was cancelled")
	default:
	}
}
func TestCancelledSnapshotDoesNotPublishRows(t *testing.T) {
	var cache Cache[int]
	key := Key{ID: "cancelled", Limit: 1}
	var cancel atomic.Bool
	sentinel := errors.New("cancelled")
	rows, total, err := cache.PageWithCheck(key, 0, time.Now(), func() error {
		if cancel.Load() {
			return sentinel
		}
		return nil
	}, func() ([]Item[int], error) {
		cancel.Store(true)
		return []Item[int]{{Identity: "a", Value: 1, Bytes: 1}, {Identity: "b", Value: 2, Bytes: 1}}, nil
	})
	if !errors.Is(err, sentinel) || rows != nil || total != 0 {
		t.Fatalf("partial result: %v %d %v", rows, total, err)
	}
	if _, _, err = cache.Page(key, 1, time.Now(), nil); !errors.Is(err, ErrExpired) {
		t.Fatal("cancelled capture cached", err)
	}
}

func TestCachedPageIndependentOfCaptureAndInvalidation(t *testing.T) {
	var c Cache[int]
	k := key("ready")
	if _, _, err := c.Page(k, 0, time.Now(), func() ([]Item[int], error) { return items(1002), nil }); err != nil {
		t.Fatal(err)
	}
	slow := key("slow")
	started, release := make(chan struct{}), make(chan struct{})
	result := make(chan error, 1)
	go func() {
		_, _, e := c.Page(slow, 0, time.Now(), func() ([]Item[int], error) { close(started); <-release; return items(1002), nil })
		result <- e
	}()
	<-started
	done := make(chan error, 1)
	go func() {
		p, n, e := c.Page(k, 500, time.Now(), nil)
		if e == nil && (n != 1002 || p[0] != 500) {
			e = errors.New("invalid page")
		}
		done <- e
	}()
	select {
	case e := <-done:
		if e != nil {
			t.Error(e)
		}
	case <-time.After(time.Second):
		t.Error("cached page blocked")
	}
	c.Invalidate(slow)
	close(release)
	if e := <-result; !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
	if _, _, e := c.Page(slow, 500, time.Now(), nil); !errors.Is(e, ErrExpired) {
		t.Fatal(e)
	}
}
