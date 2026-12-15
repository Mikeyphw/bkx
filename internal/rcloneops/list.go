package rcloneops

import (
	"bkx/internal/dirtext"
	"bkx/internal/listcancel"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

type Entry struct {
	Name    string    `json:"Name"`
	Path    string    `json:"Path"`
	Size    int64     `json:"Size"`
	ModTime time.Time `json:"ModTime"`
	IsDir   bool      `json:"IsDir"`
}

// Decode unknown sizes distinctly from a genuine zero-byte file. Existing
// non-browser operations retain their historical nonnegative size contract.
func (e *Entry) UnmarshalJSON(raw []byte) error {
	if !dirtext.ValidJSONScalars(string(raw)) {
		return fmt.Errorf("invalid Unicode in rclone entry")
	}
	type wireEntry Entry
	decoded := wireEntry{Size: -1}
	if err := json.Unmarshal(raw, &decoded); err != nil {
		return err
	}
	*e = Entry(decoded)
	return nil
}

func (r Runtime) List(ctx context.Context, location string) ([]Entry, error) {
	return r.list(ctx, location, 0, false)
}

// ListDirectory retains unavailable size information for browser admission and
// sorting. It must not silently turn missing, null or negative sizes into zero.
func (r Runtime) ListDirectory(ctx context.Context, location string) ([]Entry, error) {
	return r.list(ctx, location, 0, true)
}

// ListSnapshot bounds the one-time remote capture independently of the page size.
func (r Runtime) ListSnapshot(ctx context.Context, location string, maxEntries int) ([]Entry, error) {
	if maxEntries < 1 || maxEntries > 100000 {
		return nil, fmt.Errorf("invalid remote snapshot capacity")
	}
	return r.list(ctx, location, maxEntries, false)
}

func (r Runtime) list(ctx context.Context, location string, maxEntries int, preserveUnknown bool) ([]Entry, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if !IsLocation(location) {
		return nil, fmt.Errorf("rclone list requires an rclone:// remote location")
	}
	if err := r.requireConfigForRemote(location); err != nil {
		return nil, err
	}
	resolved, err := commandLocation(location)
	if err != nil {
		return nil, err
	}
	args := append([]string{"lsjson", resolved, "--max-depth", "1", "--no-mimetype"}, r.baseArgs()...)
	var out []byte
	if maxEntries > 0 {
		out, err = r.snapshotOutput(ctx, args)
	} else {
		out, err = r.commandOutput(ctx, args)
	}
	if err != nil {
		return nil, err
	}
	var entries []Entry
	if maxEntries == 0 {
		if err := json.Unmarshal(out, &entries); err != nil {
			return nil, fmt.Errorf("decode rclone lsjson output: %w", err)
		}
	} else {
		decoder := json.NewDecoder(bytes.NewReader(out))
		token, e := decoder.Token()
		if e != nil || token != json.Delim('[') {
			return nil, fmt.Errorf("invalid remote snapshot array")
		}
		for decoder.More() {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			if len(entries) >= maxEntries {
				return nil, fmt.Errorf("remote directory exceeds snapshot capacity; choose a smaller folder")
			}
			var entry Entry
			if e = decoder.Decode(&entry); e != nil {
				return nil, fmt.Errorf("decode remote snapshot: %w", e)
			}
			entries = append(entries, entry)
		}
		if token, e = decoder.Token(); e != nil || token != json.Delim(']') {
			return nil, fmt.Errorf("invalid remote snapshot end")
		}
		if _, e = decoder.Token(); e != io.EOF {
			return nil, fmt.Errorf("unexpected trailing remote snapshot data")
		}
	}
	for index := range entries {
		if index%32 == 0 {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
		}
		if strings.TrimSpace(entries[index].Name) == "" || strings.ContainsRune(entries[index].Path, '\x00') {
			return nil, fmt.Errorf("rclone returned an invalid remote entry")
		}
		if !preserveUnknown && entries[index].Size < 0 {
			entries[index].Size = 0
		}
	}
	if err := listcancel.StableSort(entries, func(left, right Entry) bool {
		if left.IsDir != right.IsDir {
			return left.IsDir
		}
		x, y := strings.ToLower(left.Name), strings.ToLower(right.Name)
		if x != y {
			return x < y
		}
		if left.Name != right.Name {
			return left.Name < right.Name
		}
		return left.Path < right.Path
	}, ctx.Err); err != nil {
		return nil, err
	}

	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return entries, nil
}

func (r Runtime) Stat(ctx context.Context, value string) (Entry, error) {
	if !IsLocation(value) {
		absolute, err := filepath.Abs(value)
		if err != nil {
			return Entry{}, err
		}
		info, err := os.Stat(absolute)
		if err != nil {
			return Entry{}, err
		}
		return Entry{Name: info.Name(), Path: absolute, Size: max64(info.Size(), 0), ModTime: info.ModTime(), IsDir: info.IsDir()}, nil
	}
	if err := r.requireConfigForRemote(value); err != nil {
		return Entry{}, err
	}
	resolved, err := commandLocation(value)
	if err != nil {
		return Entry{}, err
	}
	args := append([]string{"lsjson", resolved, "--stat", "--no-mimetype"}, r.baseArgs()...)
	out, err := r.commandOutput(ctx, args)
	if err != nil {
		return Entry{}, err
	}
	var entry Entry
	if err := json.Unmarshal(out, &entry); err != nil {
		return Entry{}, fmt.Errorf("decode rclone stat output: %w", err)
	}
	if entry.Name == "" {
		entry.Name = BaseName(value)
	}
	if entry.Size < 0 {
		entry.Size = 0
	}
	return entry, nil
}

func (r Runtime) commandOutput(ctx context.Context, args []string) ([]byte, error) {
	command := execCommandContext(ctx, r.Executable, args...)
	command.WaitDelay = 2 * time.Second
	var stderr bytes.Buffer
	command.Stderr = &stderr
	out, err := command.Output()
	if cancelled := ctx.Err(); cancelled != nil {
		return nil, cancelled
	}
	if err != nil {
		diagnostic := r.sanitizeDiagnostic(stderr.String())
		if diagnostic != "" {
			return nil, fmt.Errorf("%w: %s", commandError("rclone", err), diagnostic)
		}
		return nil, commandError("rclone", err)
	}
	return out, nil
}

// SnapshotBinding verifies configured-remote membership on every page. The digest
// is in memory only and is never serialized or used as an authorization grant.
func (r Runtime) SnapshotBinding(location string) (string, error) {
	return r.SnapshotBindingWithCheck(location, nil)
}
func (r Runtime) SnapshotBindingWithCheck(location string, check func() error) (string, error) {
	if check != nil {
		if e := check(); e != nil {
			return "", e
		}
	}

	if r.Config == "" {
		return "", fmt.Errorf("remote snapshot requires an explicit rclone configuration")
	}
	data, err := readBoundedConfig(r.Config)
	if err != nil {
		return "", err
	}
	configured := remoteNamesInConfig(string(data))
	for name := range remoteNamesUsedBy(location) {
		if !configured[name] {
			return "", fmt.Errorf("remote not configured")
		}
	}
	f, err := os.OpenFile(r.Executable, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		return "", err
	}
	defer f.Close()
	before, err := f.Stat()
	const maxExecutableBytes = 256 << 20
	if err != nil || !before.Mode().IsRegular() || before.Size() < 1 || before.Size() > maxExecutableBytes {
		return "", fmt.Errorf("rclone executable unavailable or exceeds capacity")
	}
	// Hash the actual executable bytes, not only its pathname and timestamp.
	h := sha256.New()
	reader := io.LimitReader(f, maxExecutableBytes+1)
	buf := make([]byte, 64<<10)
	var n int64
	for {
		if check != nil {
			if e := check(); e != nil {
				return "", e
			}
		}
		read, e := reader.Read(buf)
		if read > 0 {
			n += int64(read)
			_, _ = h.Write(buf[:read])
		}
		if e == io.EOF {
			break
		}
		if e != nil {
			return "", e
		}
	}
	if n != before.Size() {
		return "", fmt.Errorf("rclone executable changed during read")
	}
	after, err := os.Stat(r.Executable)
	if err != nil || !os.SameFile(before, after) || before.Size() != after.Size() || !before.ModTime().Equal(after.ModTime()) {
		return "", fmt.Errorf("rclone executable changed during read")
	}
	return fmt.Sprintf("%s:%s:%x:%x", r.Executable, r.Config, h.Sum(nil), sha256.Sum256(data)), nil
}

type snapshotBuffer struct {
	buffer   bytes.Buffer
	limit    int
	overflow bool
}

func (b *snapshotBuffer) Write(p []byte) (int, error) {
	if len(p) > b.limit-b.buffer.Len() {
		b.overflow = true
		return 0, fmt.Errorf("remote snapshot output exceeds capacity")
	}
	return b.buffer.Write(p)
}
func (r Runtime) snapshotOutput(ctx context.Context, args []string) ([]byte, error) {
	command := execCommandContext(ctx, r.Executable, args...)
	command.WaitDelay = 2 * time.Second
	out := snapshotBuffer{limit: 32 << 20}
	diagnostic := snapshotBuffer{limit: 64 << 10}
	command.Stdout = &out
	command.Stderr = &diagnostic
	err := command.Run()
	if cancelled := ctx.Err(); cancelled != nil {
		return nil, cancelled
	}
	if out.overflow || diagnostic.overflow {
		return nil, fmt.Errorf("remote snapshot output exceeds capacity; choose a smaller folder")
	}
	if err != nil {
		return nil, commandError("rclone", err)
	}
	return out.buffer.Bytes(), nil
}
