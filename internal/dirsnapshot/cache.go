// Package dirsnapshot holds bounded, request-bound immutable directory views.
package dirsnapshot

import (
	"errors"
	"sync"
	"time"
)

const (
	MaxEntries   = 50000
	MaxBytes     = 16 << 20
	maxSnapshots = 4
	lifetime     = 5 * time.Minute
)

var (
	ErrExpired   = errors.New("directory snapshot expired or changed; refresh the folder")
	ErrCapacity  = errors.New("directory exceeds snapshot capacity; choose a smaller folder")
	ErrDuplicate = errors.New("directory snapshot contains duplicate entry identities")
)

// Key is bound to one browse generation, route and current storage identity.
// Identity is not an authorization grant: callers must revalidate the route.
type Key struct {
	ID, Owner, Path, Identity string
	RequestedPath             string
	Hidden                    bool
	Limit, RequestedLimit     int
}
type Item[T any] struct {
	Identity string
	Value    T
	Bytes    int
}
type snapshot[T any] struct {
	key     Key
	rows    []T
	created time.Time
	bytes   int
}
type Cache[T any] struct {
	mu        sync.Mutex
	snapshots []snapshot[T]
	bytes     int
}

// Page returns a copy of the row slice. The row payloads themselves must be immutable.
// Capture is serialized to prevent unbounded concurrent directory allocations.
// The caller validates the storage identity before and after capture/page retrieval.
func (c *Cache[T]) Page(key Key, offset int, now time.Time, capture func() ([]Item[T], error)) ([]T, int, error) {
	return c.PageWithCheck(key, offset, now, nil, capture)
}

// PageWithCheck lets a queued listing withdraw without waiting for another
// request's capture to finish; the capture budget remains serialized.
func (c *Cache[T]) PageWithCheck(key Key, offset int, now time.Time, check func() error, capture func() ([]Item[T], error)) ([]T, int, error) {
	if key.ID == "" || key.Limit < 1 || offset < 0 || offset%key.Limit != 0 {
		return nil, 0, ErrExpired
	}
	if check == nil {
		c.mu.Lock()
	} else {
		ticker := time.NewTicker(25 * time.Millisecond)
		defer ticker.Stop()
		for {
			if err := check(); err != nil {
				return nil, 0, err
			}
			if c.mu.TryLock() {
				break
			}
			<-ticker.C
		}
	}
	defer c.mu.Unlock()
	if check != nil {
		if err := check(); err != nil {
			return nil, 0, err
		}
	}
	for i := len(c.snapshots) - 1; i >= 0; i-- {
		if now.Sub(c.snapshots[i].created) >= lifetime {
			c.remove(i)
		}
	}
	for i, s := range c.snapshots {
		if s.key.ID != key.ID {
			continue
		}
		if s.key != key || offset == 0 || offset >= len(s.rows) {
			return nil, 0, ErrExpired
		}
		end := offset + key.Limit
		if end > len(s.rows) {
			end = len(s.rows)
		}
		// LRU eviction; absolute expiry remains anchored to initial capture.
		copy(c.snapshots[i:], c.snapshots[i+1:])
		c.snapshots[len(c.snapshots)-1] = s
		return append([]T{}, s.rows[offset:end]...), len(s.rows), nil
	}
	if offset != 0 {
		return nil, 0, ErrExpired
	}
	items, err := capture()
	if err != nil {
		return nil, 0, err
	}
	if len(items) > MaxEntries {
		return nil, 0, ErrCapacity
	}
	seen := make(map[string]struct{}, len(items))
	rows := make([]T, 0, len(items))
	cost := 0
	for i, item := range items {
		if check != nil && i%32 == 0 {
			if err := check(); err != nil {
				return nil, 0, err
			}
		}
		if item.Identity == "" {
			return nil, 0, ErrDuplicate
		}
		if _, ok := seen[item.Identity]; ok {
			return nil, 0, ErrDuplicate
		}
		seen[item.Identity] = struct{}{}
		if item.Bytes < 1 || item.Bytes > MaxBytes-cost {
			return nil, 0, ErrCapacity
		}
		cost += item.Bytes
		rows = append(rows, item.Value)
	}
	if check != nil {
		if err := check(); err != nil {
			return nil, 0, err
		}
	}
	end := key.Limit
	if end > len(rows) {
		end = len(rows)
	}
	if end < len(rows) {
		for len(c.snapshots) >= maxSnapshots || c.bytes+cost > MaxBytes {
			c.remove(0)
		}
		c.snapshots = append(c.snapshots, snapshot[T]{key: key, rows: rows, created: now, bytes: cost})
		c.bytes += cost
	}
	return append([]T{}, rows[:end]...), len(rows), nil
}
func (c *Cache[T]) remove(i int) {
	c.bytes -= c.snapshots[i].bytes
	copy(c.snapshots[i:], c.snapshots[i+1:])
	c.snapshots[len(c.snapshots)-1] = snapshot[T]{}
	c.snapshots = c.snapshots[:len(c.snapshots)-1]
}

// Invalidate removes a failed or superseded snapshot without affecting other routes.
func (c *Cache[T]) Invalidate(key Key) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for i, s := range c.snapshots {
		if s.key == key {
			c.remove(i)
			return
		}
	}
}
