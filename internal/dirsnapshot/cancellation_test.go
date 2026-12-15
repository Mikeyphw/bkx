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
