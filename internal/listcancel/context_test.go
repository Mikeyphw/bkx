package listcancel

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"sync/atomic"
	"testing"
	"time"
)

func TestRequestIsolationAndPromptCancellation(t *testing.T) {
	var flag atomic.Bool
	first, stopFirst := Context(flag.Load, time.Minute)
	defer stopFirst()
	second, stopSecond := Context(nil, time.Minute)
	defer stopSecond()
	flag.Store(true)
	select {
	case <-first.Done():
	case <-time.After(time.Second):
		t.Fatal("request cancellation not propagated")
	}
	if !errors.Is(first.Err(), context.Canceled) || second.Err() != nil {
		t.Fatal("cancellation leaked across requests")
	}
}
func TestAlreadyCancelledAndTimeout(t *testing.T) {
	ctx, stop := Context(func() bool { return true }, time.Minute)
	defer stop()
	if !errors.Is(ctx.Err(), context.Canceled) {
		t.Fatal(ctx.Err())
	}
	ctx2, stop2 := Context(func() bool { return false }, 10*time.Millisecond)
	defer stop2()
	<-ctx2.Done()
	if !errors.Is(ctx2.Err(), context.DeadlineExceeded) {
		t.Fatal(ctx2.Err())
	}
}
func TestStopsChildProcess(t *testing.T) {
	if os.Getenv("BKX_CANCEL_TEST_CHILD") == "1" {
		time.Sleep(time.Minute)
		return
	}
	var flag atomic.Bool
	ctx, stop := Context(flag.Load, time.Minute)
	defer stop()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestStopsChildProcess$")
	cmd.Env = append(os.Environ(), "BKX_CANCEL_TEST_CHILD=1")
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	flag.Store(true)
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	select {
	case err := <-done:
		if err == nil || !errors.Is(ctx.Err(), context.Canceled) {
			t.Fatalf("child not cancelled: %v", err)
		}
	case <-time.After(2 * time.Second):
		_ = cmd.Process.Kill()
		t.Fatal("child did not terminate")
	}
}
