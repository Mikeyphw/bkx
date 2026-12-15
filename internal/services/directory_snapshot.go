package services

import (
	"errors"
	"fmt"
	"os"
	"strings"
	"syscall"
	"time"

	"bkx/internal/berror"
	"bkx/internal/dirpage"
	"bkx/internal/dirsnapshot"
	"bkx/internal/fsutil"
	"bkx/internal/listcancel"
	"bkx/internal/rcloneops"
	"bkx/internal/validation"
)

const directorySnapshotField = "directory_snapshot_id"

type directorySnapshotCache struct{ dirsnapshot.Cache[Artifact] }

func snapshotID(ctx OperationContext, p map[string]any) (string, error) {
	raw, exists := p[directorySnapshotField]
	if !exists {
		return "", nil
	}
	id, ok := raw.(string)
	if ctx.Owner != "android" || !ok || len(id) != 36 || strings.IndexFunc(id, func(r rune) bool { return !(r >= '0' && r <= '9' || r >= 'a' && r <= 'f' || r == '-') }) >= 0 {
		return "", berror.Validation("Invalid directory snapshot request", nil)
	}
	return id, nil
}

// Open a directory, not an arbitrary FIFO/device. Validate the actual opened
// path again against the read policy; do not enter privileged media through
// the native snapshot adapter after a pathname race.
func openNativeSnapshotDirectory(path string) (*os.File, error) {
	fd, e := syscall.Open(path, syscall.O_RDONLY|syscall.O_DIRECTORY|syscall.O_CLOEXEC, 0)
	if e != nil {
		return nil, e
	}
	f := os.NewFile(uintptr(fd), path)
	resolved, e := os.Readlink(fmt.Sprintf("/proc/self/fd/%d", fd))
	if e != nil || strings.HasSuffix(resolved, " (deleted)") {
		f.Close()
		return nil, dirsnapshot.ErrExpired
	}
	actual, e := validation.RequireSafeLocalReadPath(resolved)
	if e != nil || privilegedMediaPath(actual) {
		f.Close()
		return nil, dirsnapshot.ErrExpired
	}
	info, e := os.Stat(actual)
	held, he := f.Stat()
	if e != nil || he != nil || !os.SameFile(info, held) {
		f.Close()
		return nil, dirsnapshot.ErrExpired
	}
	return f, nil
}

func nativeSnapshotBinding(path string) (string, error) {
	f, err := openNativeSnapshotDirectory(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	return nativeDescriptorBinding(f)
}

func nativeDescriptorBinding(f *os.File) (string, error) {
	info, err := f.Stat()
	if err != nil {
		return "", err
	}
	if !info.IsDir() {
		return "", fmt.Errorf("not a directory")
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return "", fmt.Errorf("directory identity unavailable")
	}
	return fmt.Sprintf("%d:%d:%d:%d:%d", st.Dev, st.Ino, st.Uid, st.Gid, info.Mode()), nil
}

func (d *Dispatcher) filesystemSnapshotList(ctx OperationContext, location string, hidden bool, limit, offset int, id string, remote bool, pageRequest dirpage.Request) (Result, error) {
	if err := checkCancelled(ctx, "listing directory snapshot"); err != nil {
		return Result{}, err
	}
	key := dirsnapshot.Key{ID: id, Owner: ctx.Owner, Path: location, RequestedPath: pageRequest.Path, Hidden: hidden, Limit: limit, RequestedLimit: limit}
	if !remote && key.Limit > 1000 {
		key.Limit = 1000
	}
	var binding func() (string, error)
	var runtime rcloneops.Runtime
	if remote {
		var err error
		runtime, err = rcloneops.RuntimeFromEnvironment()
		if err != nil {
			return Result{}, berror.Validation("Remote browser is unavailable", nil)
		}
		binding = func() (string, error) {
			return runtime.SnapshotBindingWithCheck(location, func() error { return checkCancelled(ctx, "binding remote snapshot") })
		}
	} else {
		binding = func() (string, error) { return nativeSnapshotBinding(location) }
	}
	var err error
	key.Identity, err = binding()
	if cancelled := checkCancelled(ctx, "binding directory snapshot"); cancelled != nil {
		return Result{}, cancelled
	}
	if err != nil {
		return Result{}, berror.Validation("Directory access or identity changed; refresh the folder", nil)
	}
	capture := func() ([]dirsnapshot.Item[Artifact], error) {
		if err := checkCancelled(ctx, "capturing directory snapshot"); err != nil {
			return nil, err
		}
		items := make([]dirsnapshot.Item[Artifact], 0)
		appendRow := func(a Artifact) {
			items = append(items, dirsnapshot.Item[Artifact]{Identity: a.Path, Value: a, Bytes: 256 + len(a.Path) + len(a.Label)})
		}
		if remote {
			commandCtx, cancel := listcancel.Context(ctx.Cancelled, 2*time.Minute)
			defer cancel()
			rows, e := runtime.ListSnapshot(commandCtx, location, dirsnapshot.MaxEntries)
			if cancelled := checkCancelled(ctx, "listing remote snapshot"); cancelled != nil {
				return nil, cancelled
			}
			if e != nil {
				return nil, berror.WrapExternal("listing rclone remote snapshot", location, "rclone", e)
			}
			for i, entry := range rows {
				if i%32 == 0 {
					if err := checkCancelled(ctx, "capturing remote snapshot"); err != nil {
						return nil, err
					}
				}
				if !hidden && strings.HasPrefix(entry.Name, ".") {
					continue
				}
				uri, e := rcloneops.JoinURI(location, entry.Path)
				if e != nil {
					return nil, berror.WrapExternal("normalizing rclone entry", location, "rclone", e)
				}
				kind := "file"
				if entry.IsDir {
					kind = "directory"
				}
				size := entry.Size
				var modified *int64
				if !entry.ModTime.IsZero() {
					value := entry.ModTime.UnixMilli()
					modified = &value
				}
				appendRow(Artifact{Label: kind, Path: uri, SizeBytes: &size, ModifiedAtEpochMillis: modified})
			}
		} else {
			f, e := openNativeSnapshotDirectory(location)
			if e != nil {
				return nil, e
			}
			defer f.Close()
			if actual, e := nativeDescriptorBinding(f); e != nil || actual != key.Identity {
				return nil, dirsnapshot.ErrExpired
			}
			result, e := fsutil.SnapshotOpenWithCheck(f, location, hidden, dirsnapshot.MaxEntries, func() error { return checkCancelled(ctx, "capturing directory snapshot") })
			if e != nil {
				return nil, e
			}
			for i, entry := range result.Entries {
				if i%32 == 0 {
					if err := checkCancelled(ctx, "capturing native snapshot"); err != nil {
						return nil, err
					}
				}
				size, modified := entry.SizeBytes, entry.ModifiedAtEpochMillis
				appendRow(Artifact{Label: entry.Kind, Path: entry.Path, SizeBytes: &size, ModifiedAtEpochMillis: &modified})
			}
		}
		if err := checkCancelled(ctx, "capturing directory snapshot"); err != nil {
			return nil, err
		}
		identity, e := binding()
		if cancelled := checkCancelled(ctx, "binding directory snapshot"); cancelled != nil {
			return nil, cancelled
		}
		if e != nil || identity != key.Identity {
			return nil, dirsnapshot.ErrExpired
		}
		return items, nil
	}
	page, total, err := d.directorySnapshots.PageWithCheck(key, offset, time.Now(), func() error { return checkCancelled(ctx, "waiting for directory snapshot") }, capture)
	if err != nil {
		if errors.Is(err, dirsnapshot.ErrExpired) || errors.Is(err, dirsnapshot.ErrCapacity) || errors.Is(err, dirsnapshot.ErrDuplicate) {
			return Result{}, berror.Validation(err.Error(), nil)
		}
		return Result{}, err
	}
	identity, e := binding()
	if cancelled := checkCancelled(ctx, "binding directory snapshot"); cancelled != nil {
		if offset == 0 {
			d.directorySnapshots.Invalidate(key)
		}
		return Result{}, cancelled
	}
	if e != nil || identity != key.Identity {
		d.directorySnapshots.Invalidate(key)
		return Result{}, berror.Validation("Directory access or identity changed; refresh the folder", nil)
	}
	if err := checkCancelled(ctx, "listing directory snapshot"); err != nil {
		if offset == 0 {
			d.directorySnapshots.Invalidate(key)
		}
		return Result{}, err
	}
	suffix := ""
	if offset+len(page) < total {
		suffix = " More entries are available."
	}
	if remote {
		return directoryListResult(pageRequest, location, "remote", key.Limit, total, offset+len(page) < total, fmt.Sprintf("Listed %d of %d remote entries.%s", len(page), total, suffix), page)
	}
	return directoryListResult(pageRequest, location, "native", key.Limit, total, offset+len(page) < total, fmt.Sprintf("Listed %d of %d entries in %s.%s", len(page), total, location, suffix), page)
}

// Keep legacy summaries unchanged and emit structured metadata only after a
// successful producer has supplied its actual counts and effective page limit.
func directoryListResult(request dirpage.Request, resolved, route string, limit, total int, more bool, summary string, artifacts []Artifact) (Result, error) {
	page, err := request.Build(resolved, route, limit, len(artifacts), total, more)
	if err != nil {
		return Result{}, berror.Validation(err.Error(), nil)
	}
	result := success(summary, nil, artifacts)
	result.DirectoryPage = page
	return result, nil
}
