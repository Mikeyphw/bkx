package fsutil

import (
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"bkx/internal/berror"
	"bkx/internal/listcancel"
)

type Entry struct {
	Path                  string `json:"path"`
	Name                  string `json:"name"`
	Kind                  string `json:"kind"`
	SizeBytes             int64  `json:"size_bytes"`
	ModifiedAtEpochMillis int64  `json:"modified_at_epoch_millis"`
	Mode                  uint32 `json:"mode"`
	UID                   uint32 `json:"uid"`
	GID                   uint32 `json:"gid"`
}

type ListResult struct {
	Path       string  `json:"path"`
	TotalCount int     `json:"total_count"`
	Offset     int     `json:"offset"`
	Limit      int     `json:"limit"`
	More       bool    `json:"more"`
	Entries    []Entry `json:"entries"`
}

func ExpandUser(path string) (string, error) {
	if path == "~" || strings.HasPrefix(path, "~/") {
		home, err := os.UserHomeDir()
		if err != nil {
			return "", berror.Validation("Cannot expand home directory", map[string]any{"path": path, "reason": err.Error()})
		}
		if path == "~" {
			return home, nil
		}
		return filepath.Join(home, strings.TrimPrefix(path, "~/")), nil
	}
	return path, nil
}

func Kind(mode os.FileMode) string {
	switch {
	case mode.IsDir():
		return "directory"
	case mode&os.ModeSymlink != 0:
		return "symlink"
	case mode.IsRegular():
		return "file"
	default:
		return "special"
	}
}

func Stat(path string) (Entry, error) {
	expanded, err := ExpandUser(path)
	if err != nil {
		return Entry{}, err
	}
	info, err := os.Lstat(expanded)
	if err != nil {
		if os.IsNotExist(err) {
			return Entry{}, berror.NotFound("Path not found: "+expanded, map[string]any{"path": expanded})
		}
		if os.IsPermission(err) {
			return Entry{}, berror.Permission("Permission denied while inspecting "+expanded, map[string]any{"path": expanded})
		}
		return Entry{}, berror.WrapExternal("inspecting filesystem path", expanded, "go-os", err)
	}
	return entryFromInfo(expanded, info), nil
}

func List(path string, showHidden bool, limit, offset int) (ListResult, error) {
	return ListWithCheck(path, showHidden, limit, offset, nil)
}

// ListWithCheck keeps the legacy listing order and metadata while permitting callers
// to interrupt enumeration. A cancelled listing never returns partial rows.
func ListWithCheck(path string, showHidden bool, limit, offset int, check func() error) (ListResult, error) {
	return listWithCheck(path, showHidden, limit, offset, 0, check)
}

// SnapshotWithCheck enumerates once, preserving the legacy ordering and metadata.
// Unlike a page, this operation has a hard raw-directory entry limit and fails
// rather than presenting an incomplete snapshot as a complete directory.
func SnapshotWithCheck(path string, showHidden bool, maxEntries int, check func() error) (ListResult, error) {
	if maxEntries < 1 || maxEntries > 100000 {
		return ListResult{}, berror.Validation("Invalid directory snapshot capacity", nil)
	}
	expanded, err := ExpandUser(path)
	if err != nil {
		return ListResult{}, err
	}
	f, err := os.Open(expanded)
	if err != nil {
		return ListResult{}, directoryReadError(expanded, err)
	}
	defer f.Close()
	return SnapshotOpenWithCheck(f, expanded, showHidden, maxEntries, check)
}

// SnapshotOpenWithCheck enumerates and observes children relative to the same
// directory descriptor that the caller bound to its storage identity. The
// supplied path is a display/selection path, not a second metadata lookup.
func SnapshotOpenWithCheck(f *os.File, path string, showHidden bool, maxEntries int, check func() error) (ListResult, error) {
	if f == nil || maxEntries < 1 || maxEntries > 100000 {
		return ListResult{}, berror.Validation("Invalid directory snapshot capacity", nil)
	}
	return listOpenWithCheck(path, showHidden, maxEntries, 0, maxEntries, check, f)
}
func listWithCheck(path string, showHidden bool, limit, offset, snapshotLimit int, check func() error) (ListResult, error) {
	return listOpenWithCheck(path, showHidden, limit, offset, snapshotLimit, check, nil)
}
func listOpenWithCheck(path string, showHidden bool, limit, offset, snapshotLimit int, check func() error, f *os.File) (ListResult, error) {
	if check != nil {
		if err := check(); err != nil {
			return ListResult{}, err
		}
	}
	expanded, err := ExpandUser(path)
	if err != nil {
		return ListResult{}, err
	}
	if limit < 1 {
		limit = 1
	}
	if snapshotLimit == 0 && limit > 1000 {
		limit = 1000
	}
	if offset < 0 {
		offset = 0
	}
	var info os.FileInfo
	if f != nil {
		info, err = f.Stat()
	} else {
		info, err = os.Stat(expanded)
	}
	if err != nil {
		if os.IsNotExist(err) {
			return ListResult{}, berror.NotFound("Path not found: "+expanded, map[string]any{"path": expanded})
		}
		if os.IsPermission(err) {
			return ListResult{}, berror.Permission("Permission denied while listing "+expanded, map[string]any{"path": expanded})
		}
		return ListResult{}, berror.WrapExternal("listing filesystem path", expanded, "go-os", err)
	}
	if !info.IsDir() {
		return ListResult{}, berror.Validation("Path is not a directory: "+expanded, map[string]any{"path": expanded})
	}
	var names []string
	lookup := expanded
	if f != nil {
		lookup = fmt.Sprintf("/proc/self/fd/%d", f.Fd())
		// Fail closed if procfs descriptor access is unavailable. Never fall back
		// to a pathname that could resolve to a different directory.
		bound, e := os.Stat(lookup)
		if e != nil || !os.SameFile(info, bound) {
			return ListResult{}, berror.Validation("Directory descriptor identity unavailable", nil)
		}
		for {
			if check != nil {
				if e := check(); e != nil {
					return ListResult{}, e
				}
			}
			batch, e := f.Readdirnames(256)
			if len(batch) > snapshotLimit-len(names) {
				return ListResult{}, berror.Validation("Directory exceeds snapshot capacity; use a smaller folder", nil)
			}
			names = append(names, batch...)
			if e == io.EOF {
				break
			}
			if e != nil {
				return ListResult{}, directoryReadError(expanded, e)
			}
		}
	} else {
		dirEntries, e := readDirectoryWithCheck(expanded, snapshotLimit, check)
		if e != nil {
			return ListResult{}, e
		}
		for _, de := range dirEntries {
			names = append(names, de.Name())
		}
	}
	type candidate struct {
		name, folded string
		isDir        bool
		entry        Entry
	}
	candidates := make([]candidate, 0, len(names))
	for i, name := range names {
		if check != nil && i%32 == 0 {
			if err := check(); err != nil {
				return ListResult{}, err
			}
		}
		if !showHidden && strings.HasPrefix(name, ".") {
			continue
		}
		child := filepath.Join(expanded, name)
		// Ordinary entries need only one lstat. Preserve the historical directory-first
		// sorting of symlinks to directories without following links for the payload.
		observed := filepath.Join(lookup, name)
		linfo, lerr := os.Lstat(observed)
		folded := strings.ToLower(name)
		isDir := lerr == nil && linfo.IsDir()
		if lerr != nil || linfo.Mode()&os.ModeSymlink != 0 {
			if followed, statErr := os.Stat(observed); statErr == nil {
				isDir = followed.IsDir()
			}
		}
		if lerr != nil {
			candidates = append(candidates, candidate{name: name, folded: folded, isDir: isDir, entry: Entry{Path: child, Name: name, Kind: "unreadable"}})
			continue
		}
		candidates = append(candidates, candidate{name: name, folded: folded, isDir: isDir, entry: entryFromInfo(child, linfo)})
	}
	if err := listcancel.StableSort(candidates, func(a, b candidate) bool {
		if a.isDir != b.isDir {
			return a.isDir
		}
		if a.folded != b.folded {
			return a.folded < b.folded
		}
		return a.name < b.name
	}, check); err != nil {
		return ListResult{}, err
	}

	if check != nil {
		if err := check(); err != nil {
			return ListResult{}, err
		}
	}
	total := len(candidates)
	start := offset
	if start > total {
		start = total
	}
	end := start + limit
	if end > total {
		end = total
	}
	entries := make([]Entry, 0, end-start)
	for _, item := range candidates[start:end] {
		entries = append(entries, item.entry)
	}
	return ListResult{Path: expanded, TotalCount: total, Offset: offset, Limit: limit, More: offset+len(entries) < total, Entries: entries}, nil
}

// Read bounded batches rather than materializing the entire directory before
// observing cancellation. A kernel read already in progress is not interruptible.
func readDirectoryWithCheck(path string, maxEntries int, check func() error) ([]os.DirEntry, error) {
	directory, err := os.Open(path)
	if err != nil {
		return nil, directoryReadError(path, err)
	}
	defer directory.Close()
	var entries []os.DirEntry
	for {
		if check != nil {
			if err := check(); err != nil {
				return nil, err
			}
		}
		batch, readErr := directory.ReadDir(256)
		if maxEntries > 0 && len(batch) > maxEntries-len(entries) {
			return nil, berror.Validation("Directory exceeds snapshot capacity; use a smaller folder", nil)
		}
		entries = append(entries, batch...)
		if readErr == io.EOF {
			return entries, nil
		}
		if readErr != nil {
			return nil, directoryReadError(path, readErr)
		}
	}
}

func directoryReadError(path string, err error) error {
	if os.IsPermission(err) {
		return berror.Permission("Permission denied while listing "+path, map[string]any{"path": path})
	}
	return berror.WrapExternal("listing filesystem path", path, "go-os", err)
}

func entryFromInfo(path string, info os.FileInfo) Entry {
	uid, gid := uint32(0), uint32(0)
	if st, ok := info.Sys().(*syscall.Stat_t); ok {
		uid = st.Uid
		gid = st.Gid
	}
	mode := uint32(info.Mode().Perm())
	if info.Mode()&os.ModeSetuid != 0 {
		mode |= 0o4000
	}
	if info.Mode()&os.ModeSetgid != 0 {
		mode |= 0o2000
	}
	if info.Mode()&os.ModeSticky != 0 {
		mode |= 0o1000
	}
	return Entry{
		Path:                  path,
		Name:                  filepath.Base(path),
		Kind:                  Kind(info.Mode()),
		SizeBytes:             max64(0, info.Size()),
		ModifiedAtEpochMillis: max64(0, info.ModTime().UnixNano()/1_000_000),
		Mode:                  mode,
		UID:                   uid,
		GID:                   gid,
	}
}

func RequireRegularNonSymlink(path string) (string, os.FileInfo, error) {
	expanded, err := ExpandUser(path)
	if err != nil {
		return "", nil, err
	}
	info, err := os.Lstat(expanded)
	if err != nil {
		if os.IsNotExist(err) {
			return "", nil, berror.NotFound(fmt.Sprintf("File not found for hashing: %s", expanded), map[string]any{"path": expanded})
		}
		return "", nil, berror.WrapExternal("inspecting hash source", expanded, "go-os", err)
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return "", nil, berror.Validation("Hash source must be a regular non-symlink file", map[string]any{"path": expanded})
	}
	abs, err := filepath.Abs(expanded)
	if err != nil {
		return "", nil, berror.Validation("Cannot normalize path: "+expanded, map[string]any{"path": expanded, "reason": err.Error()})
	}
	return filepath.Clean(abs), info, nil
}

func max64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}
