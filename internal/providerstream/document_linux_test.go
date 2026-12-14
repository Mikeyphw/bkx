//go:build linux

package providerstream

import (
	"bytes"
	"context"
	"io"
	"net"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"
)

func socketPair(t *testing.T) (*net.UnixConn, *net.UnixConn) {
	t.Helper()
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM|syscall.SOCK_CLOEXEC, 0)
	if err != nil {
		t.Fatal(err)
	}
	wrap := func(fd int) *net.UnixConn {
		f := os.NewFile(uintptr(fd), "test-socket")
		c, err := net.FileConn(f)
		_ = f.Close()
		if err != nil {
			t.Fatal(err)
		}
		u := c.(*net.UnixConn)
		t.Cleanup(func() { _ = u.Close() })
		_ = u.SetDeadline(time.Now().Add(3 * time.Second))
		return u
	}
	return wrap(fds[0]), wrap(fds[1])
}

func testNonce() [NonceSize]byte { var n [NonceSize]byte; n[0] = 42; n[31] = 99; return n }

func send(t *testing.T, c *net.UnixConn, nonce [NonceSize]byte, version byte, fds ...int) {
	t.Helper()
	var rights []byte
	if len(fds) > 0 {
		rights = syscall.UnixRights(fds...)
	}
	if _, _, err := c.WriteMsgUnix([]byte{version}, rights, nil); err != nil {
		t.Fatal(err)
	}
	// Explicit fragmentation exercises stream framing.
	if _, err := c.Write(nonce[:7]); err != nil {
		t.Fatal(err)
	}
	if _, err := c.Write(nonce[7:]); err != nil {
		t.Fatal(err)
	}
}

func openTestFile(t *testing.T, flag int) *os.File {
	t.Helper()
	path := filepath.Join(t.TempDir(), "source")
	if err := os.WriteFile(path, []byte("0123456789"), 0600); err != nil {
		t.Fatal(err)
	}
	f, err := os.OpenFile(path, flag, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = f.Close() })
	return f
}

func TestDocumentTransferBoundedAndIndependentOffsets(t *testing.T) {
	a, b := socketPair(t)
	f := openTestFile(t, os.O_RDONLY)
	nonce := testNonce()
	if _, err := f.Seek(5, io.SeekStart); err != nil {
		t.Fatal(err)
	}
	send(t, b, nonce, ProtocolVersion, int(f.Fd()))
	d, err := receiveDocument(context.Background(), a, uint32(os.Getuid()), nonce, 10)
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	ack := make([]byte, 1)
	if _, err := io.ReadFull(b, ack); err != nil || ack[0] != ProtocolVersion {
		t.Fatalf("bad ack: %v %v", ack, err)
	}
	got, err := io.ReadAll(d.Reader())
	if err != nil || !bytes.Equal(got, []byte("0123456789")) {
		t.Fatalf("bad content %q %v", got, err)
	}
	if offset, err := f.Seek(0, io.SeekCurrent); err != nil || offset != 5 {
		t.Fatalf("shared offset changed: %d %v", offset, err)
	}
	if d.Size() != 10 || d.CheckSize() != nil {
		t.Fatal("bad size")
	}
	if err := os.Truncate(f.Name(), 4); err != nil {
		t.Fatal(err)
	}
	if d.CheckSize() == nil {
		t.Fatal("size change accepted")
	}
}

func TestDocumentRefusals(t *testing.T) {
	for _, name := range []string{"wrong-nonce", "wrong-uid", "wrong-version", "multiple-fds", "truncated-control", "missing-fd", "too-large", "writable", "pipe", "directory", "cancelled"} {
		t.Run(name, func(t *testing.T) {
			a, b := socketPair(t)
			f := openTestFile(t, os.O_RDONLY)
			nonce := testNonce()
			supplied := nonce
			uid := uint32(os.Getuid())
			version := ProtocolVersion
			max := int64(10)
			fds := []int{int(f.Fd())}
			ctx := context.Background()
			switch name {
			case "wrong-nonce":
				supplied[1] = 1
			case "wrong-uid":
				uid++
			case "wrong-version":
				version++
			case "multiple-fds":
				fds = append(fds, int(f.Fd()))
			case "truncated-control":
				for i := 0; i < 12; i++ {
					fds = append(fds, int(f.Fd()))
				}
			case "missing-fd":
				fds = nil
			case "too-large":
				max = 9
			case "writable":
				fds = []int{int(openTestFile(t, os.O_RDWR).Fd())}
			case "pipe":
				r, w, err := os.Pipe()
				if err != nil {
					t.Fatal(err)
				}
				defer r.Close()
				defer w.Close()
				fds = []int{int(r.Fd())}
			case "directory":
				dir, err := os.Open(t.TempDir())
				if err != nil {
					t.Fatal(err)
				}
				defer dir.Close()
				fds = []int{int(dir.Fd())}
			case "cancelled":
				c, cancel := context.WithCancel(ctx)
				cancel()
				ctx = c
			}
			send(t, b, supplied, version, fds...)
			if doc, err := receiveDocument(ctx, a, uid, nonce, max); err == nil {
				_ = doc.Close()
				t.Fatal("invalid descriptor accepted")
			}
		})
	}
}

func TestIncompleteHandshakeCancellation(t *testing.T) {
	a, b := socketPair(t)
	f := openTestFile(t, os.O_RDONLY)
	nonce := testNonce()
	if _, _, err := b.WriteMsgUnix([]byte{ProtocolVersion}, syscall.UnixRights(int(f.Fd())), nil); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if d, err := receiveDocument(ctx, a, uint32(os.Getuid()), nonce, 10); err == nil {
		_ = d.Close()
		t.Fatal("incomplete frame accepted")
	}
}

func TestCopyToExactSizeAndCancellation(t *testing.T) {
	a, b := socketPair(t)
	f := openTestFile(t, os.O_RDONLY)
	nonce := testNonce()
	data := bytes.Repeat([]byte("abcd"), 50000)
	if err := os.WriteFile(f.Name(), data, 0600); err != nil {
		t.Fatal(err)
	}
	send(t, b, nonce, ProtocolVersion, int(f.Fd()))
	d, err := receiveDocument(context.Background(), a, uint32(os.Getuid()), nonce, int64(len(data)))
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	var out bytes.Buffer
	n, err := d.CopyTo(context.Background(), &out)
	if err != nil || n != int64(len(data)) || !bytes.Equal(out.Bytes(), data) {
		t.Fatalf("copy failed %d %v", n, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if n, err := d.CopyTo(ctx, io.Discard); err == nil || n != 0 {
		t.Fatalf("cancelled copy %d %v", n, err)
	}
	if n, err := d.CopyTo(context.Background(), shortWriter{}); err == nil || n != 1 {
		t.Fatalf("short sink accepted %d %v", n, err)
	}
	if err := os.Truncate(f.Name(), 1); err != nil {
		t.Fatal(err)
	}
	if n, err := d.CopyTo(context.Background(), io.Discard); err == nil || n != 0 {
		t.Fatalf("changed input accepted %d %v", n, err)
	}
}

type shortWriter struct{}

func (shortWriter) Write([]byte) (int, error) { return 1, nil }
