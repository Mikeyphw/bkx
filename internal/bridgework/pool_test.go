package bridgework

import (
	"sync/atomic"
	"testing"
	"time"
)

func TestSaturationDoesNotStarveControlAndPreservesOtherWork(t *testing.T) {
	p := New(2, 1)
	entered := make(chan struct{}, 2)
	cancel, backupRelease := make(chan struct{}), make(chan struct{})
	var backupDone, queuedRan atomic.Bool
	if !p.TrySubmit(func() { entered <- struct{}{}; <-cancel }) {
		t.Fatal("first submit")
	}
	<-entered
	if !p.TrySubmit(func() { entered <- struct{}{}; <-backupRelease; backupDone.Store(true) }) {
		close(cancel)
		p.Close()
		t.Fatal("second submit")
	}
	select {
	case <-entered:
	case <-time.After(time.Second):
		close(cancel)
		close(backupRelease)
		p.Close()
		t.Fatal("second worker not started")
	}
	if !p.TrySubmit(func() { queuedRan.Store(true) }) {
		close(cancel)
		close(backupRelease)
		p.Close()
		t.Fatal("queue unavailable")
	}
	if p.TrySubmit(func() { panic("refused task executed") }) {
		close(cancel)
		close(backupRelease)
		p.Close()
		t.Fatal("unbounded queue")
	}
	// The reader is still able to service cancellation while both workers and
	// the queue are saturated; only the listing receives that signal.
	close(cancel)
	deadline := time.Now().Add(time.Second)
	for !queuedRan.Load() && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if !queuedRan.Load() || backupDone.Load() {
		close(backupRelease)
		p.Close()
		t.Fatal("control did not release only the intended task")
	}
	close(backupRelease)
	p.Close()
	if !backupDone.Load() {
		t.Fatal("backup not completed")
	}
}
