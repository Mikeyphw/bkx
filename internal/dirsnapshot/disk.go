package dirsnapshot

import (
	"bufio"
	"container/heap"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"sync"
	"time"
	"unicode/utf8"

	"bkx/internal/dirtext"
	"bkx/internal/listcancel"
)

// Disk snapshots have explicit per-capture and aggregate bounds. Each capture
// uses at most two sort spools plus the finished index, each <=128 MiB (plus
// the fixed-width offset table). At most two captures and four retained views.
// The files are anonymous after creation, so even a killed runtime leaves no
// directory contents on disk. TMPDIR must support unlinking open files.
const (
	diskMaxLifetime       = 2 * time.Hour
	DiskMaxEntries        = 500000
	DiskMaxBytes    int64 = 128 << 20
	diskMaxRecord         = 64 << 10
	diskChunkBytes        = 2 << 20
	diskChunkRows         = 2048
	diskCaptures          = 2
	// v2 can cross a privileged Binder String result as UTF-16. Keep substantial
	// headroom for envelope/escaping and the shared transaction buffer.
	adaptivePageBytes = 256 << 10
)

// Order specifies the historical directory-first, case-folded name ordering.
// Identity remains separate, so duplicates are rejected even if their order differs.
type Order struct {
	Directory      bool
	Name           string
	Kind           string `json:",omitempty"`
	Size, Modified *int64 `json:",omitempty"`
}
type diskRecord struct {
	ID    string
	Order Order
	Value json.RawMessage
}
type diskRun struct{ start, size int64 }
type spool struct {
	f          *os.File
	size       int64
	runs       []diskRun
	chunk      []diskRecord
	chunkBytes int
	less       func(diskRecord, diskRecord) bool
	check      func() error
}

func anonymousFile() (*os.File, error) {
	f, e := os.CreateTemp("", "bkx-directory-index-*")
	if e != nil {
		return nil, e
	}
	if e = os.Remove(f.Name()); e != nil {
		f.Close()
		return nil, e
	}
	return f, nil
}
func checkNow(check func() error) error {
	if check != nil {
		return check()
	}
	return nil
}
func newSpool(less func(diskRecord, diskRecord) bool, check func() error) (*spool, error) {
	f, e := anonymousFile()
	if e != nil {
		return nil, e
	}
	return &spool{f: f, less: less, check: check}, nil
}
func (s *spool) close() { s.f.Close() }
func encodeRecord(r diskRecord) ([]byte, error) {
	b, e := json.Marshal(r)
	if e != nil {
		return nil, e
	}
	if len(b) > diskMaxRecord {
		return nil, ErrCapacity
	}
	return b, nil
}
func writeRecord(w io.Writer, b []byte) error {
	var n [4]byte
	binary.LittleEndian.PutUint32(n[:], uint32(len(b)))
	if _, e := w.Write(n[:]); e != nil {
		return e
	}
	_, e := w.Write(b)
	return e
}
func readRecord(r io.Reader) (diskRecord, error) {
	var n [4]byte
	var row diskRecord
	if _, e := io.ReadFull(r, n[:]); e != nil {
		return row, e
	}
	size := binary.LittleEndian.Uint32(n[:])
	if size == 0 || size > diskMaxRecord {
		return row, fmt.Errorf("invalid directory index record")
	}
	b := make([]byte, int(size))
	if _, e := io.ReadFull(r, b); e != nil {
		return row, e
	}
	e := json.Unmarshal(b, &row)
	return row, e
}
func (s *spool) add(r diskRecord) error {
	if e := checkNow(s.check); e != nil {
		return e
	}
	b, e := encodeRecord(r)
	if e != nil {
		return e
	}
	n := len(b) + 4
	if s.chunkBytes+n > diskChunkBytes || len(s.chunk) >= diskChunkRows {
		if e = s.flush(); e != nil {
			return e
		}
	}
	if int64(s.chunkBytes+n) > DiskMaxBytes-s.size {
		return ErrCapacity
	}
	s.chunk = append(s.chunk, r)
	s.chunkBytes += n
	return nil
}
func (s *spool) flush() error {
	if len(s.chunk) == 0 {
		return nil
	}
	if e := listcancel.StableSort(s.chunk, s.less, s.check); e != nil {
		return e
	}
	start := s.size
	w := bufio.NewWriterSize(s.f, 64<<10)
	for _, r := range s.chunk {
		if e := checkNow(s.check); e != nil {
			return e
		}
		b, e := encodeRecord(r)
		if e != nil {
			return e
		}
		n := int64(len(b) + 4)
		if n > DiskMaxBytes-s.size {
			return ErrCapacity
		}
		if e = writeRecord(w, b); e != nil {
			return e
		}
		s.size += n
	}
	if e := w.Flush(); e != nil {
		return e
	}
	s.runs = append(s.runs, diskRun{start, s.size - start})
	s.chunk = nil
	s.chunkBytes = 0
	return nil
}

type runCursor struct {
	row     diskRecord
	reader  *bufio.Reader
	ordinal int
}
type mergeHeap struct {
	rows []*runCursor
	less func(diskRecord, diskRecord) bool
}

func (h mergeHeap) Len() int { return len(h.rows) }
func (h mergeHeap) Less(i, j int) bool {
	a, b := h.rows[i], h.rows[j]
	if h.less(a.row, b.row) {
		return true
	}
	if h.less(b.row, a.row) {
		return false
	}
	return a.ordinal < b.ordinal
}
func (h mergeHeap) Swap(i, j int) { h.rows[i], h.rows[j] = h.rows[j], h.rows[i] }
func (h *mergeHeap) Push(v any)   { h.rows = append(h.rows, v.(*runCursor)) }
func (h *mergeHeap) Pop() any {
	n := len(h.rows) - 1
	v := h.rows[n]
	h.rows[n] = nil
	h.rows = h.rows[:n]
	return v
}
func (s *spool) merge(emit func(diskRecord) error) error {
	if e := s.flush(); e != nil {
		return e
	}
	h := &mergeHeap{less: s.less}
	// All runs share a single descriptor. Each cursor has a bounded read buffer.
	for i, r := range s.runs {
		if e := checkNow(s.check); e != nil {
			return e
		}
		reader := bufio.NewReaderSize(io.NewSectionReader(s.f, r.start, r.size), 4096)
		row, e := readRecord(reader)
		if e != nil {
			return e
		}
		heap.Push(h, &runCursor{row, reader, i})
	}
	for h.Len() > 0 {
		if e := checkNow(s.check); e != nil {
			return e
		}
		c := heap.Pop(h).(*runCursor)
		if e := emit(c.row); e != nil {
			return e
		}
		row, e := readRecord(c.reader)
		if e == io.EOF {
			continue
		}
		if e != nil {
			return e
		}
		c.row = row
		heap.Push(h, c)
	}
	return checkNow(s.check)
}
func orderLess(a, b diskRecord) bool {
	if a.Order.Directory != b.Order.Directory {
		return a.Order.Directory
	}
	x, y := dirtext.Fold(a.Order.Name), dirtext.Fold(b.Order.Name)
	if x != y {
		return x < y
	}
	if a.Order.Name != b.Order.Name {
		return a.Order.Name < b.Order.Name
	}
	return a.ID < b.ID
}

type diskIndex struct {
	data, offsets *os.File
	total         int
	size          int64
}

func (i *diskIndex) close() { i.data.Close(); i.offsets.Close() }
func (i *diskIndex) add(r diskRecord) error {
	b, e := encodeRecord(r)
	if e != nil {
		return e
	}
	n := int64(len(b) + 4)
	if n > DiskMaxBytes-i.size {
		return ErrCapacity
	}
	var offset [8]byte
	binary.LittleEndian.PutUint64(offset[:], uint64(i.size))
	if _, e = i.offsets.Write(offset[:]); e != nil {
		return e
	}
	if e = writeRecord(i.data, b); e != nil {
		return e
	}
	i.size += n
	i.total++
	return nil
}
func readDiskPage[T any](i *diskIndex, offset, limit int, adaptive bool, check func() error) ([]T, error) {
	if offset < 0 || offset > i.total {
		return nil, ErrExpired
	}
	end := min(offset+limit, i.total)
	out := make([]T, 0, end-offset)
	if end == offset {
		return out, nil
	}
	var pos [8]byte
	if _, e := i.offsets.ReadAt(pos[:], int64(offset)*8); e != nil {
		return nil, e
	}
	start := int64(binary.LittleEndian.Uint64(pos[:]))
	if start < 0 || start >= i.size {
		return nil, fmt.Errorf("invalid directory index offset")
	}
	r := bufio.NewReaderSize(io.NewSectionReader(i.data, start, i.size-start), 64<<10)
	// Leave room for bridge envelope and metadata beneath its 4 MiB limit.
	payloadBytes := 0
	payloadLimit := 3 << 20
	if adaptive {
		payloadLimit = adaptivePageBytes
	}
	for n := offset; n < end; n++ {
		if e := checkNow(check); e != nil {
			return nil, e
		}
		row, e := readRecord(r)
		if e != nil {
			return nil, e
		}
		payloadBytes += len(row.Value) + 1
		if payloadBytes > payloadLimit {
			if adaptive && len(out) > 0 {
				break
			}
			return nil, ErrPageCapacity
		}
		var v T
		if e = json.Unmarshal(row.Value, &v); e != nil {
			return nil, e
		}
		out = append(out, v)
	}
	return out, checkNow(check)
}

type Emit[T any] func(identity string, order Order, value T) error
type Capture[T any] func(Emit[T]) error

func buildDiskIndex[T any](capture Capture[T], check func() error, projection *Projection) (*diskIndex, error) {
	ids, e := newSpool(func(a, b diskRecord) bool { return a.ID < b.ID }, check)
	if e != nil {
		return nil, e
	}
	defer ids.close()
	count := 0
	e = capture(func(id string, order Order, v T) error {
		if id == "" || !utf8.ValidString(id) || !utf8.ValidString(order.Name) {
			return ErrDuplicate
		}
		if count >= DiskMaxEntries {
			return ErrCapacity
		}
		count++
		b, e := json.Marshal(v)
		if e != nil {
			return e
		}
		return ids.add(diskRecord{id, order, b})
	})
	if e != nil {
		return nil, e
	}
	less := orderLess
	if projection != nil {
		less = projection.less
	}
	ordered, e := newSpool(less, check)
	if e != nil {
		return nil, e
	}
	defer ordered.close()
	last := ""
	if e = ids.merge(func(row diskRecord) error {
		if last == row.ID {
			return ErrDuplicate
		}
		last = row.ID
		if projection != nil && !projection.matches(row) {
			return nil
		}
		return ordered.add(row)
	}); e != nil {
		return nil, e
	}
	data, e := anonymousFile()
	if e != nil {
		return nil, e
	}
	offsets, e := anonymousFile()
	if e != nil {
		data.Close()
		return nil, e
	}
	index := &diskIndex{data: data, offsets: offsets}
	if e = ordered.merge(index.add); e != nil {
		index.close()
		return nil, e
	}
	if projection == nil && index.total != count {
		index.close()
		return nil, fmt.Errorf("inconsistent directory index count")
	}
	return index, nil
}

type diskSnapshot struct {
	key               Key
	index             *diskIndex
	created, accessed time.Time
	// Only previously issued page boundaries are replayable for adaptive pages.
	boundaries map[int]bool
}
type pendingDisk struct {
	key     Key
	invalid bool
}

// DiskCache is scoped to one dispatcher; it never reuses a nonzero-offset capture.
// All cache reads/evictions synchronize descriptor lifetime; captures do not hold
// the cache mutex while enumerating or sorting. Invalidation prevents publishing
// a pending capture even if the producer has not yet observed cancellation.
type DiskCache[T any] struct {
	mu      sync.Mutex
	pending map[string]*pendingDisk
	views   []diskSnapshot
	slots   chan struct{}
}

func (c *DiskCache[T]) remove(i int) {
	c.views[i].index.close()
	copy(c.views[i:], c.views[i+1:])
	c.views[len(c.views)-1] = diskSnapshot{}
	c.views = c.views[:len(c.views)-1]
}
func (c *DiskCache[T]) lookup(k Key, offset int, replay bool, now time.Time, check func() error) ([]T, int, bool, error) {
	for i := len(c.views) - 1; i >= 0; i-- {
		if now.Sub(c.views[i].accessed) >= lifetime || now.Sub(c.views[i].created) >= diskMaxLifetime {
			c.remove(i)
		}
	}
	for i, s := range c.views {
		if s.key.ID != k.ID {
			continue
		}
		if s.key != k || (offset == 0 && !replay) || offset >= s.index.total || (k.Adaptive && !s.boundaries[offset]) {
			return nil, 0, true, ErrExpired
		}
		p, e := readDiskPage[T](s.index, offset, k.Limit, k.Adaptive, check)
		if e != nil {
			return nil, 0, true, e
		}
		if k.Adaptive {
			s.accessed = now
			if offset+len(p) < s.index.total {
				s.boundaries[offset+len(p)] = true
			}
		}
		copy(c.views[i:], c.views[i+1:])
		c.views[len(c.views)-1] = s
		return p, s.index.total, true, nil
	}
	return nil, 0, false, nil
}
func (c *DiskCache[T]) Page(k Key, offset int, now time.Time, check func() error, capture Capture[T]) ([]T, int, error) {
	return c.PageWithReplay(k, offset, false, now, check, capture)
}

// Replay is explicit: returning to offset zero never recaptures an expired index.
func (c *DiskCache[T]) PageWithReplay(k Key, offset int, replay bool, now time.Time, check func() error, capture Capture[T]) ([]T, int, error) {
	if (replay && !k.Adaptive) || k.ID == "" || k.Limit < 1 || k.Limit > 2000 || offset < 0 || (!k.Adaptive && offset%k.Limit != 0) {
		return nil, 0, ErrExpired
	}
	if e := checkNow(check); e != nil {
		return nil, 0, e
	}
	started := time.Now()
	c.mu.Lock()
	p, n, found, e := c.lookup(k, offset, replay, now, check)
	if found {
		c.mu.Unlock()
		return p, n, e
	}
	if replay || offset != 0 || capture == nil {
		c.mu.Unlock()
		return nil, 0, ErrExpired
	}
	if c.pending == nil {
		c.pending = make(map[string]*pendingDisk)
		c.slots = make(chan struct{}, diskCaptures)
	}
	if _, ok := c.pending[k.ID]; ok {
		c.mu.Unlock()
		return nil, 0, ErrExpired
	}
	if len(c.pending) >= 32 {
		c.mu.Unlock()
		return nil, 0, ErrCapacity
	}
	ticket := &pendingDisk{key: k}
	c.pending[k.ID] = ticket
	slots := c.slots
	c.mu.Unlock()
	defer func() { c.mu.Lock(); delete(c.pending, k.ID); c.mu.Unlock() }()
	live := func() error {
		if e := checkNow(check); e != nil {
			return e
		}
		c.mu.Lock()
		invalid := ticket.invalid
		c.mu.Unlock()
		if invalid {
			return ErrExpired
		}
		return nil
	}
	ticker := time.NewTicker(25 * time.Millisecond)
	defer ticker.Stop()
	for {
		if e = live(); e != nil {
			return nil, 0, e
		}
		select {
		case slots <- struct{}{}:
			goto acquired
		case <-ticker.C:
		}
	}
acquired:
	defer func() { <-slots }()
	if e = live(); e != nil {
		return nil, 0, e
	}
	projection, e := ParseProjection(k.Projection)
	if e != nil {
		return nil, 0, e
	}
	index, e := buildDiskIndex(capture, live, projection)
	if e != nil {
		return nil, 0, e
	}
	keep := false
	defer func() {
		if !keep {
			index.close()
		}
	}()
	p, e = readDiskPage[T](index, 0, k.Limit, k.Adaptive, live)
	if e != nil {
		return nil, 0, e
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if ticket.invalid {
		return nil, 0, ErrExpired
	}
	if e = checkNow(check); e != nil {
		return nil, 0, e
	}
	if len(p) < index.total {
		for len(c.views) >= maxSnapshots {
			c.remove(0)
		}
		finished := now.Add(time.Since(started))
		c.views = append(c.views, diskSnapshot{key: k, index: index, created: finished, accessed: finished, boundaries: map[int]bool{0: true, len(p): true}})
		keep = true
	}
	return p, index.total, nil
}
func (c *DiskCache[T]) Invalidate(k Key) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if p := c.pending[k.ID]; p != nil && p.key == k {
		p.invalid = true
	}
	for i, s := range c.views {
		if s.key == k {
			c.remove(i)
			return
		}
	}
}

// Close drops every retained descriptor and invalidates all outstanding work.
func (c *DiskCache[T]) Close() {
	c.mu.Lock()
	defer c.mu.Unlock()
	for _, p := range c.pending {
		p.invalid = true
	}
	for len(c.views) > 0 {
		c.remove(0)
	}
}
