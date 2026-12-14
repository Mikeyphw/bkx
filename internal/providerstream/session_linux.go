//go:build linux

package providerstream

import (
	"context"
	"errors"
	"os"
	"runtime"
	"sync"
	"time"
)

// Registry belongs to one persistent Go bridge process. It never persists
// descriptors, nonces, selection URIs or request state. The entire pending
// batch is bounded and is consumed by exactly one matching execution.
type Registry struct {
	mu      sync.Mutex
	batches map[string]*batch
	count   int
	bytes   int64
	closed  bool
}
type batch struct {
	operation string
	slots     map[string]*slot
	timer     *time.Timer
	active    bool
	cancelled bool
}
type slot struct {
	ref   Ref
	offer *Offer
	done  chan struct{}
	doc   *Document
	err   error
}
type OfferReply struct {
	SocketName string `json:"socket_name"`
	Nonce      string `json:"nonce"`
}

func NewRegistry() *Registry { return &Registry{batches: make(map[string]*batch)} }
func allowedOperation(op string) bool {
	switch op {
	case "backup.plan", "backup.create", "archive.info", "archive.browse", "archive.verify":
		return true
	}
	return false
}
func (r *Registry) Offer(requestID, op string, ref Ref) (OfferReply, error) {
	if requestID == "" || len(requestID) > 120 || !allowedOperation(op) {
		return OfferReply{}, errors.New("invalid provider descriptor operation")
	}
	if runtime.GOOS == "android" && os.Geteuid() == 0 {
		return OfferReply{}, errors.New("provider descriptors require app-owned runtime")
	}
	if err := ref.Validate(); err != nil {
		return OfferReply{}, err
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed || r.count >= MaxDocuments || r.bytes > MaxBytes-ref.Size {
		return OfferReply{}, errors.New("provider descriptor session budget exceeded")
	}
	b := r.batches[requestID]
	if b != nil && (b.active || b.cancelled || b.operation != op || b.slots[ref.ID] != nil) {
		return OfferReply{}, errors.New("provider descriptor request already bound")
	}
	offer, err := NewOffer(ref.Size)
	if err != nil {
		return OfferReply{}, err
	}
	if b == nil {
		b = &batch{operation: op, slots: make(map[string]*slot)}
		r.batches[requestID] = b
		b.timer = time.AfterFunc(2*time.Minute, func() { r.expire(requestID, b) })
	}
	s := &slot{ref: ref, offer: offer, done: make(chan struct{})}
	b.slots[ref.ID] = s
	r.count++
	r.bytes += ref.Size
	go func() {
		doc, err := offer.Accept(context.Background())
		r.mu.Lock()
		defer r.mu.Unlock()
		defer close(s.done)
		if r.batches[requestID] != b || b.cancelled {
			if doc != nil {
				_ = doc.Close()
			}
			s.err = errors.New("provider descriptor batch expired")
			return
		}
		if err == nil && doc.Size() != ref.Size {
			_ = doc.Close()
			doc = nil
			err = errors.New("provider document size changed; select it again")
		}
		s.doc, s.err = doc, err
	}()
	return OfferReply{offer.Name(), offer.Nonce()}, nil
}
func (r *Registry) expire(id string, b *batch) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.batches[id] == b && !b.active {
		r.drop(id, b)
	}
}
func (r *Registry) drop(id string, b *batch) {
	delete(r.batches, id)
	b.cancelled = true
	b.timer.Stop()
	for _, s := range b.slots {
		r.count--
		r.bytes -= s.ref.Size
		_ = s.offer.Close()
		if s.doc != nil {
			_ = s.doc.Close()
		}
	}
}

// Take freezes the exact roster before waiting for the already-admitted
// descriptors. No added slots or different operation can reuse a batch.
func (r *Registry) Take(id, op string, refs []Ref, cancelled func() bool) (map[string]*Source, error) {
	r.mu.Lock()
	b := r.batches[id]
	if b == nil || b.active || b.cancelled || b.operation != op || len(b.slots) != len(refs) {
		r.mu.Unlock()
		return nil, errors.New("provider descriptor batch does not match operation")
	}
	seen := map[string]bool{}
	slots := make([]*slot, 0, len(refs))
	for _, ref := range refs {
		s := b.slots[ref.ID]
		if s == nil || s.ref != ref || seen[ref.ID] {
			r.mu.Unlock()
			return nil, errors.New("provider descriptor identity mismatch")
		}
		seen[ref.ID] = true
		slots = append(slots, s)
	}
	b.active = true
	b.timer.Stop()
	r.mu.Unlock()
	acquired := false
	defer func() {
		if !acquired {
			// A concurrent Finish followed by a new Offer may have rebound this
			// ID. Failed acquisition only owns the exact frozen batch.
			r.mu.Lock()
			defer r.mu.Unlock()
			if r.batches[id] == b {
				r.drop(id, b)
			}
		}
	}()
	result := map[string]*Source{}
	for _, s := range slots {
		// ACK is sent before Execute is requested. Bound the scheduling race as
		// well as an incomplete handshake; never wait indefinitely for an offer.
		select {
		case <-s.done:
		case <-time.After(HandshakeTimeout):
			return nil, errors.New("provider descriptor handshake timed out")
		}
		r.mu.Lock()
		if b.cancelled || s.err != nil || s.doc == nil {
			r.mu.Unlock()
			return nil, errors.New("provider descriptor was not admitted")
		}
		doc := s.doc
		r.mu.Unlock()
		if cancelled != nil && cancelled() {
			return nil, context.Canceled
		}
		result[s.ref.ID] = &Source{Ref: s.ref, Input: doc, Cancelled: cancelled}
	}
	acquired = true
	return result, nil
}
func (r *Registry) Release(id string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if b := r.batches[id]; b != nil && !b.active {
		r.drop(id, b)
	}
}
func (r *Registry) Finish(id string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if b := r.batches[id]; b != nil {
		r.drop(id, b)
	}
}
func (r *Registry) Close() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.closed = true
	for id, b := range r.batches {
		r.drop(id, b)
	}
}
