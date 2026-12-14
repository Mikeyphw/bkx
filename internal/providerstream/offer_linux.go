//go:build linux

package providerstream

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

const socketPrefix = "bkx-provider-"

// Offer is a short-lived, process-owned one-use endpoint, not a serializable
// saved-job identity. The abstract socket has no filesystem entry to clean up.
type Offer struct {
	listener  *net.UnixListener
	name      string
	nonce     [NonceSize]byte
	uid       uint32
	maxBytes  int64
	used      atomic.Bool
	expires   time.Time
	closeOnce sync.Once
	timer     *time.Timer
	closeErr  error
}

// NewOffer derives the expected peer UID from the Go process itself. Never
// take this identity from the command payload.
func NewOffer(maxBytes int64) (*Offer, error) {
	uid := uint32(os.Getuid())
	if maxBytes < 0 {
		return nil, errors.New("invalid provider descriptor budget")
	}
	var nameBytes [16]byte
	var nonce [NonceSize]byte
	if _, err := rand.Read(nameBytes[:]); err != nil {
		return nil, err
	}
	if _, err := rand.Read(nonce[:]); err != nil {
		return nil, err
	}
	name := socketPrefix + hex.EncodeToString(nameBytes[:])
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: "@" + name, Net: "unix"})
	if err != nil {
		return nil, err
	}
	offer := &Offer{listener: listener, name: name, nonce: nonce, uid: uid, maxBytes: maxBytes, expires: time.Now().Add(HandshakeTimeout)}
	offer.timer = time.AfterFunc(HandshakeTimeout, func() { _ = listener.Close() })
	return offer, nil
}

// Name is the Android LocalSocket abstract namespace name, without '@'.
func (o *Offer) Name() string   { return o.name }
func (o *Offer) String() string { return "provider-descriptor-offer(<redacted>)" }
func (o *Offer) Nonce() string  { return hex.EncodeToString(o.nonce[:]) }
func (o *Offer) Close() error {
	o.closeOnce.Do(func() {
		if o.timer != nil {
			o.timer.Stop()
		}
		o.closeErr = o.listener.Close()
	})
	return o.closeErr
}

// Accept consumes the offer even on authentication failure. No replay or
// retry against a stale session is permitted; a new offer must be created.
func (o *Offer) Accept(ctx context.Context) (*Document, error) {
	if !o.used.CompareAndSwap(false, true) {
		return nil, errors.New("provider descriptor offer already consumed")
	}
	defer o.Close()
	ctx, cancel := context.WithDeadline(ctx, o.expires)
	defer cancel()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	deadline, _ := ctx.Deadline()
	if err := o.listener.SetDeadline(deadline); err != nil {
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() { _ = o.Close() })
	defer stop()
	conn, err := o.listener.AcceptUnix()
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	return receiveDocument(ctx, conn, o.uid, o.nonce, o.maxBytes)
}
