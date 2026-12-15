package fsutil

import (
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	"bkx/internal/berror"
	"bkx/internal/dirsnapshot"
)

// StreamSnapshotOpen enumerates the held directory in bounded batches. The
// callback receives the historical sort classification (including links to
// directories), but the payload itself is still based on lstat.
func StreamSnapshotOpen(f *os.File, path string, hidden bool, check func() error, emit func(Entry, bool) error) error {
	if f == nil || emit == nil {
		return berror.Validation("Invalid directory snapshot producer", nil)
	}
	held, e := f.Stat()
	if e != nil {
		return e
	}
	if !held.IsDir() {
		return berror.Validation("Path is not a directory", nil)
	}
	lookup := fmt.Sprintf("/proc/self/fd/%d", f.Fd())
	bound, e := os.Stat(lookup)
	if e != nil || !os.SameFile(held, bound) {
		return berror.Validation("Directory descriptor identity unavailable", nil)
	}
	raw := 0
	for {
		if check != nil {
			if e = check(); e != nil {
				return e
			}
		}
		names, readErr := f.Readdirnames(256)
		if len(names) > dirsnapshot.DiskMaxEntries-raw {
			return dirsnapshot.ErrCapacity
		}
		raw += len(names)
		for _, name := range names {
			if check != nil {
				if e = check(); e != nil {
					return e
				}
			}
			if !hidden && strings.HasPrefix(name, ".") {
				continue
			}
			child := filepath.Join(path, name)
			observed := filepath.Join(lookup, name)
			info, err := os.Lstat(observed)
			isDir := err == nil && info.IsDir()
			if err != nil || info.Mode()&os.ModeSymlink != 0 {
				if followed, followErr := os.Stat(observed); followErr == nil {
					isDir = followed.IsDir()
				}
			}
			entry := Entry{Path: child, Name: name, Kind: "unreadable"}
			if err == nil {
				entry = entryFromInfo(child, info)
			}
			if e = emit(entry, isDir); e != nil {
				return e
			}
		}
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			return directoryReadError(path, readErr)
		}
	}
	if check != nil {
		return check()
	}
	return nil
}
