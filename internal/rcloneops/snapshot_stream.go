package rcloneops

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"strings"
	"time"

	"bkx/internal/dirsnapshot"
)

// Decode a single bounded object at a time. json.Decoder.Decode by itself can
// allocate the entire size of a hostile JSON value; the scanner below frames
// objects with a per-value cap before unmarshalling. Whitespace and escaped
// quotes are handled explicitly; json.Unmarshal validates the framed object.
func streamEntries(ctx context.Context, input io.Reader, emit func(Entry) error) error {
	const maxObject = 64 << 10
	const maxOutput = int64(256 << 20)
	limited := &io.LimitedReader{R: input, N: maxOutput + 1}
	r := bufio.NewReaderSize(limited, 32<<10)
	// Poll cancellation at a bounded byte interval and immediately before
	// publishing each row. A blocked child read is independently interrupted
	// by StreamSnapshot's pipe-close watcher. Avoid a context lock per byte.
	var scanned uint64
	next := func() (byte, error) {
		if scanned%256 == 0 {
			if e := ctx.Err(); e != nil {
				return 0, e
			}
		}
		scanned++
		b, e := r.ReadByte()
		if limited.N == 0 {
			return 0, dirsnapshot.ErrCapacity
		}
		return b, e
	}
	nonspace := func() (byte, error) {
		for {
			b, e := next()
			if e != nil {
				return 0, e
			}
			if b != ' ' && b != '\n' && b != '\r' && b != '\t' {
				return b, nil
			}
		}
	}
	b, e := nonspace()
	if e != nil {
		return e
	}
	if b != '[' {
		return fmt.Errorf("invalid remote snapshot array")
	}
	b, e = nonspace()
	if e != nil {
		return e
	}
	count := 0
	// Reuse the bounded frame across rows. Scan contiguous buffered chunks
	// instead of performing a Reader and cancellation call for every byte.
	// The pipe-close watcher still interrupts a blocked Peek on cancellation.
	raw := make([]byte, 0, 1024)
	if b != ']' {
		for {
			if b != '{' {
				return fmt.Errorf("invalid remote snapshot object")
			}
			if count >= dirsnapshot.DiskMaxEntries {
				return dirsnapshot.ErrCapacity
			}
			count++
			raw = append(raw[:0], b)
			depth := 1
			quoted, escaped := false, false
			for depth > 0 {
				if e = ctx.Err(); e != nil {
					return e
				}
				if len(raw) >= maxObject {
					return dirsnapshot.ErrCapacity
				}
				if _, e = r.Peek(1); e != nil {
					return e
				}
				if limited.N == 0 {
					return dirsnapshot.ErrCapacity
				}
				chunk, e := r.Peek(min(r.Buffered(), maxObject-len(raw)))
				if e != nil {
					return e
				}
				used := 0
				for _, c := range chunk {
					used++
					if quoted {
						if escaped {
							escaped = false
						} else if c == '\\' {
							escaped = true
						} else if c == '"' {
							quoted = false
						}
						continue
					}
					switch c {
					case '"':
						quoted = true
					case '{', '[':
						depth++
					case '}', ']':
						depth--
					}
					if depth == 0 {
						break
					}
				}
				raw = append(raw, chunk[:used]...)
				if _, e = r.Discard(used); e != nil {
					return e
				}
			}
			var entry Entry
			// The framed object is already bounded; invoke its validating decoder
			// directly to avoid a redundant outer JSON syntax scan.
			if e = entry.UnmarshalJSON(raw); e != nil {
				return fmt.Errorf("decode remote snapshot: %w", e)
			}
			if strings.TrimSpace(entry.Name) == "" || entry.Path != entry.Name || entry.Path == "." || entry.Path == ".." || strings.ContainsAny(entry.Path, "/\\\x00") {
				return fmt.Errorf("rclone returned an invalid remote entry")
			}
			if e = ctx.Err(); e != nil {
				return e
			}
			if e = emit(entry); e != nil {
				return e
			}
			b, e = nonspace()
			if e != nil {
				return e
			}
			if b == ']' {
				break
			}
			if b != ',' {
				return fmt.Errorf("invalid remote snapshot separator")
			}
			b, e = nonspace()
			if e != nil {
				return e
			}
		}
	}
	if _, e = nonspace(); e != io.EOF {
		if e != nil {
			return e
		}
		return fmt.Errorf("unexpected trailing remote snapshot data")
	}
	return ctx.Err()
}

// StreamSnapshot owns and reaps the child on every return, including producer
// rejection, cancellation and malformed output. It does not accumulate stdout.
func (r Runtime) StreamSnapshot(ctx context.Context, location string, emit func(Entry) error) error {
	if e := ctx.Err(); e != nil {
		return e
	}
	if !IsLocation(location) {
		return fmt.Errorf("rclone list requires an rclone:// remote location")
	}
	if e := r.requireConfigForRemote(location); e != nil {
		return e
	}
	resolved, e := commandLocation(location)
	if e != nil {
		return e
	}
	child, cancel := context.WithCancel(ctx)
	defer cancel()
	args := append([]string{"lsjson", resolved, "--max-depth", "1", "--no-mimetype"}, r.baseArgs()...)
	cmd := execCommandContext(child, r.Executable, args...)
	cmd.WaitDelay = 2 * time.Second
	stdout, e := cmd.StdoutPipe()
	if e != nil {
		return e
	}
	diagnostic := snapshotBuffer{limit: 64 << 10}
	cmd.Stderr = &diagnostic
	if e = cmd.Start(); e != nil {
		stdout.Close()
		return e
	}
	// Cancellation must also release a blocked reader if a subprocess descendant
	// keeps stdout open. Closing the pipe does not affect other requests.
	done := make(chan struct{})
	watchDone := make(chan struct{})
	go func() {
		defer close(watchDone)
		select {
		case <-child.Done():
			stdout.Close()
		case <-done:
		}
	}()
	e = streamEntries(child, stdout, emit)
	if e != nil {
		cancel()
		stdout.Close()
	}
	waitErr := cmd.Wait()
	close(done)
	<-watchDone
	if err := ctx.Err(); err != nil {
		return err
	}
	if e != nil {
		return e
	}
	if diagnostic.overflow {
		return fmt.Errorf("remote snapshot diagnostic exceeds capacity")
	}
	if waitErr != nil {
		return commandError("rclone", waitErr)
	}
	return nil
}
