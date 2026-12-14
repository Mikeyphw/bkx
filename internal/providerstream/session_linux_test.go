//go:build linux

package providerstream

import (
	"bytes"
	"encoding/hex"
	"io"
	"net"
	"os"
	"testing"
)

func admit(t *testing.T, r *Registry, id, op string, ref Ref, file *os.File) {
	t.Helper()
	offer, e := r.Offer(id, op, ref)
	if e != nil {
		t.Fatal(e)
	}
	c, e := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + offer.SocketName, Net: "unix"})
	if e != nil {
		t.Fatal(e)
	}
	defer c.Close()
	nonce, e := hex.DecodeString(offer.Nonce)
	if e != nil {
		t.Fatal(e)
	}
	var n [NonceSize]byte
	copy(n[:], nonce)
	send(t, c, n, ProtocolVersion, int(file.Fd()))
	ack := make([]byte, 1)
	if _, e = io.ReadFull(c, ack); e != nil || ack[0] != 1 {
		t.Fatalf("bad ack: %v %v", ack, e)
	}
}
func TestOperationScopedProviderRosterAndContentSeal(t *testing.T) {
	r := NewRegistry()
	defer r.Close()
	ref := Ref{ID: "0123456789abcdef0123456789abcdef", Name: "item.txt", Size: 10}
	f := openTestFile(t, os.O_RDONLY)
	admit(t, r, "test-op", "backup.plan", ref, f)
	if _, e := r.Take("test-op", "backup.create", []Ref{ref}, nil); e == nil {
		t.Fatal("cross-operation reuse")
	}
	docs, e := r.Take("test-op", "backup.plan", []Ref{ref}, nil)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = r.Take("test-op", "backup.plan", []Ref{ref}, nil); e == nil {
		t.Fatal("active replay")
	}
	source := docs[ref.ID]
	if e = source.Seal(); e != nil {
		t.Fatal(e)
	}
	var out bytes.Buffer
	if _, e = source.Copy(&out); e != nil || out.String() != "0123456789" {
		t.Fatalf("copy %s %v", out.String(), e)
	}
	if e = os.WriteFile(f.Name(), []byte("ABCDEFGHIJ"), 0600); e != nil {
		t.Fatal(e)
	}
	if _, e = source.Copy(io.Discard); e == nil {
		t.Fatal("same-size mutation accepted")
	}
	r.Release("test-op") // cannot close an executing batch
	if e = source.Validate(); e != nil {
		t.Fatal(e)
	}
	r.Finish("test-op")
	if e = source.Validate(); e == nil {
		t.Fatal("descriptor not closed")
	}
	if _, e = r.Take("test-op", "backup.plan", []Ref{ref}, nil); e == nil {
		t.Fatal("completed replay")
	}
}
func TestProviderBatchRefusals(t *testing.T) {
	r := NewRegistry()
	defer r.Close()
	ref := Ref{ID: "0123456789abcdef0123456789abcdef", Name: "item.txt", Size: 10}
	f := openTestFile(t, os.O_RDONLY)
	if _, e := r.Offer("bad", "restore.extract", ref); e == nil {
		t.Fatal("unsupported operation offered")
	}
	admit(t, r, "pending", "archive.verify", ref, f)
	other := ref
	other.Name = "other.txt"
	if _, e := r.Take("pending", "archive.verify", []Ref{other}, nil); e == nil {
		t.Fatal("changed selection admitted")
	}
	if _, e := r.Offer("pending", "archive.verify", ref); e == nil {
		t.Fatal("duplicate offer")
	}
	r.Release("pending")
	if _, e := r.Take("pending", "archive.verify", []Ref{ref}, nil); e == nil {
		t.Fatal("released descriptor admitted")
	}
	// Sender ACK can precede batch validation: undersized fd must still fail Take.
	small := ref
	small.Size = 11
	admit(t, r, "small", "archive.info", small, f)
	if _, e := r.Take("small", "archive.info", []Ref{small}, nil); e == nil {
		t.Fatal("size mismatch admitted")
	}
	if r.count != 0 || r.bytes != 0 {
		t.Fatal("failed admission leaked reserved budget")
	}
}

func TestFailedTakeDoesNotRetireSuccessorBatch(t *testing.T) {
	r := NewRegistry()
	defer r.Close()
	ref := Ref{ID: "0123456789abcdef0123456789abcdef", Name: "item.txt", Size: 10}
	f := openTestFile(t, os.O_RDONLY)
	admit(t, r, "rebound", "backup.plan", ref, f)
	if _, err := r.Take("rebound", "backup.plan", []Ref{ref}, func() bool {
		r.Finish("rebound")
		admit(t, r, "rebound", "backup.create", ref, f)
		return true
	}); err == nil {
		t.Fatal("cancelled old batch was admitted")
	}
	got, err := r.Take("rebound", "backup.create", []Ref{ref}, nil)
	if err != nil || got[ref.ID] == nil {
		t.Fatalf("successor batch was retired by old cleanup: %v", err)
	}
	r.Finish("rebound")
	if r.count != 0 || r.bytes != 0 {
		t.Fatal("successor leaked reserved budget")
	}
}
