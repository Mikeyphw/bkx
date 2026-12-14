//go:build linux

package providerstream

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

func TestOfferOneUse(t *testing.T) {
	o, err := NewOffer(10)
	if err != nil {
		t.Fatal(err)
	}
	defer o.Close()
	f := openTestFile(t, os.O_RDONLY)
	c, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + o.Name(), Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	decoded, err := hex.DecodeString(o.Nonce())
	if err != nil {
		t.Fatal(err)
	}
	var n [NonceSize]byte
	copy(n[:], decoded)
	send(t, c, n, ProtocolVersion, int(f.Fd()))
	d, err := o.Accept(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	var ack [1]byte
	if _, err := io.ReadFull(c, ack[:]); err != nil || ack[0] != ProtocolVersion {
		t.Fatalf("bad ack %v %v", ack, err)
	}
	if d, err := o.Accept(context.Background()); err == nil {
		_ = d.Close()
		t.Fatal("offer replay accepted")
	}
	if other, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + o.Name(), Net: "unix"}); err == nil {
		_ = other.Close()
		t.Fatal("consumed listener still open")
	}
}

func TestOfferCancelledBeforeConnection(t *testing.T) {
	o, err := NewOffer(0)
	if err != nil {
		t.Fatal(err)
	}
	defer o.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if d, err := o.Accept(ctx); err == nil {
		_ = d.Close()
		t.Fatal("cancelled offer accepted")
	}
	if other, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + o.Name(), Net: "unix"}); err == nil {
		_ = other.Close()
		t.Fatal("cancelled listener still open")
	}
}

// Exercise real SCM_RIGHTS delivery to a distinct Go process, not just an
// in-process imitation. The receiver reports only the digest of streamed bytes.
func TestOfferCrossProcess(t *testing.T) {
	if os.Getenv("BKX_TEST_PROVIDER_DESCRIPTOR_CHILD") == "1" {
		offer, err := NewOffer(10)
		if err != nil {
			t.Fatal(err)
		}
		defer offer.Close()
		fmt.Printf("%s %s\n", offer.Name(), offer.Nonce())
		doc, err := offer.Accept(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		defer doc.Close()
		h := sha256.New()
		n, err := doc.CopyTo(context.Background(), h)
		if err != nil {
			t.Fatal(err)
		}
		fmt.Printf("%d %x\n", n, h.Sum(nil))
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestOfferCrossProcess$")
	cmd.Env = append(os.Environ(), "BKX_TEST_PROVIDER_DESCRIPTOR_CHILD=1")
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		if cmd.ProcessState == nil {
			_ = cmd.Process.Kill()
			_ = cmd.Wait()
		}
	}()
	scanner := bufio.NewScanner(stdout)
	if !scanner.Scan() {
		t.Fatal("child offer unavailable")
	}
	fields := strings.Fields(scanner.Text())
	if len(fields) != 2 {
		t.Fatal("invalid child offer")
	}
	raw, err := hex.DecodeString(fields[1])
	if err != nil || len(raw) != NonceSize {
		t.Fatal("invalid child nonce")
	}
	var nonce [NonceSize]byte
	copy(nonce[:], raw)
	conn, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + fields[0], Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
	f := openTestFile(t, os.O_RDONLY)
	send(t, conn, nonce, ProtocolVersion, int(f.Fd()))
	var ack [1]byte
	if _, err := io.ReadFull(conn, ack[:]); err != nil || ack[0] != ProtocolVersion {
		t.Fatal("child did not acknowledge")
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
	if !scanner.Scan() {
		t.Fatal("child stream digest unavailable")
	}
	want := fmt.Sprintf("10 %x", sha256.Sum256([]byte("0123456789")))
	if scanner.Text() != want {
		t.Fatal("cross-process content mismatch")
	}
	for scanner.Scan() {
	} // drain the Go test runner's final line
	if err := scanner.Err(); err != nil {
		t.Fatal(err)
	}
	if err := cmd.Wait(); err != nil {
		t.Fatal(err)
	}
}
