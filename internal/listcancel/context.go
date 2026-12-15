// Package listcancel connects the existing request-scoped cancellation signal to
// context-aware directory enumeration (including the rclone child process).
package listcancel

import (
	"context"
	"time"
)

// Context observes only the supplied request. Calling stop releases the watcher
// and waits for it to exit; neither cancellation nor timeout affects other work.
func Context(cancelled func() bool, timeout time.Duration) (context.Context, func()) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	if cancelled == nil {
		return ctx, cancel
	}
	if cancelled() {
		cancel()
		return ctx, cancel
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		ticker := time.NewTicker(25 * time.Millisecond)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				if cancelled() {
					cancel()
					return
				}
			}
		}
	}()
	return ctx, func() { cancel(); <-done }
}
