package services

import (
	"errors"
	"fmt"
	"os"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"bkx/internal/berror"
	"bkx/internal/dirpage"
	"bkx/internal/dirsnapshot"
	"bkx/internal/fsutil"
	"bkx/internal/listcancel"
	"bkx/internal/rcloneops"
	"bkx/internal/validation"
)

const directorySnapshotField = "directory_snapshot_id"

type directorySnapshotCache struct {
	dirsnapshot.DiskCache[Artifact]
}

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
	key := dirsnapshot.Key{ID: id, Owner: ctx.Owner, Path: location, RequestedPath: pageRequest.Path, Hidden: hidden, Limit: limit, RequestedLimit: limit, Adaptive: pageRequest.Adaptive, Projection: pageRequest.Projection}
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
	capture := func(emit dirsnapshot.Emit[Artifact]) error {
		check := func() error { return checkCancelled(ctx, "capturing directory snapshot") }
		if err := check(); err != nil {
			return err
		}
		if remote {
			commandCtx, cancel := listcancel.Context(ctx.Cancelled, 2*time.Minute)
			defer cancel()
			observed := false
			e := runtime.StreamSnapshot(commandCtx, location, func(entry rcloneops.Entry) error {
				// A preparing event is not evidence that the remote subprocess has
				// emitted anything. Report the first decoded row, without its name
				// or location. Terminal completion still waits for the child reap.
				if !observed {
					observed = true
					if ctx.Progress != nil {
						ctx.Progress(Progress{Phase: "remote-listing", Message: "Reading remote directory entries."})
					}
				}
				if err := check(); err != nil {
					return err
				}
				if !hidden && strings.HasPrefix(entry.Name, ".") {
					return nil
				}
				uri, e := rcloneops.JoinListingChildURI(location, entry.Path, entry.Name)
				if e != nil {
					return berror.WrapExternal("normalizing rclone entry", location, "rclone", e)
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
				return emit(uri, dirsnapshot.Order{Directory: entry.IsDir, Name: entry.Name, Kind: kind, Size: &size, Modified: modified}, Artifact{Label: kind, Path: uri, SizeBytes: &size, ModifiedAtEpochMillis: modified})
			})
			if cancelled := check(); cancelled != nil {
				return cancelled
			}
			if e != nil {
				if errors.Is(e, dirsnapshot.ErrCapacity) || errors.Is(e, dirsnapshot.ErrDuplicate) || errors.Is(e, dirsnapshot.ErrPageCapacity) {
					return e
				}
				return berror.WrapExternal("listing rclone remote snapshot", location, "rclone", e)
			}
		} else {
			f, e := openNativeSnapshotDirectory(location)
			if e != nil {
				return e
			}
			defer f.Close()
			if actual, e := nativeDescriptorBinding(f); e != nil || actual != key.Identity {
				return dirsnapshot.ErrExpired
			}
			e = fsutil.StreamSnapshotOpen(f, location, hidden, check, func(entry fsutil.Entry, sortDirectory bool) error {
				size, modified := entry.SizeBytes, entry.ModifiedAtEpochMillis
				return emit(entry.Path, dirsnapshot.Order{Directory: sortDirectory, Name: entry.Name, Kind: entry.Kind, Size: &size, Modified: &modified}, Artifact{Label: entry.Kind, Path: entry.Path, SizeBytes: &size, ModifiedAtEpochMillis: &modified})
			})
			if e != nil {
				return e
			}
		}
		if err := check(); err != nil {
			return err
		}
		identity, e := binding()
		if cancelled := check(); cancelled != nil {
			return cancelled
		}
		if e != nil || identity != key.Identity {
			return dirsnapshot.ErrExpired
		}
		return nil
	}
	page, total, err := d.directorySnapshots.PageWithReplay(key, offset, pageRequest.Replay, time.Now(), func() error { return checkCancelled(ctx, "waiting for directory snapshot") }, capture)
	if err != nil {
		if errors.Is(err, dirsnapshot.ErrExpired) || errors.Is(err, dirsnapshot.ErrCapacity) || errors.Is(err, dirsnapshot.ErrDuplicate) || errors.Is(err, dirsnapshot.ErrPageCapacity) {
			return Result{}, berror.Validation(err.Error(), nil)
		}
		return Result{}, err
	}
	identity, e := binding()
	if cancelled := checkCancelled(ctx, "binding directory snapshot"); cancelled != nil {
		if offset == 0 && !pageRequest.Replay {
			d.directorySnapshots.Invalidate(key)
		}
		return Result{}, cancelled
	}
	if e != nil || identity != key.Identity {
		d.directorySnapshots.Invalidate(key)
		return Result{}, berror.Validation("Directory access or identity changed; refresh the folder", nil)
	}
	if err := checkCancelled(ctx, "listing directory snapshot"); err != nil {
		if offset == 0 && !pageRequest.Replay {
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
	// JSON encoders replace malformed UTF-8 with U+FFFD. On fixed native and
	// privileged pages, reject identities before that irreversible conversion.
	if !utf8.ValidString(request.Path) || !utf8.ValidString(resolved) {
		return Result{}, berror.Validation("Directory path contains invalid Unicode", nil)
	}
	for _, entry := range artifacts {
		if !utf8.ValidString(entry.Path) {
			return Result{}, berror.Validation("Directory entry contains invalid Unicode", nil)
		}
	}
	page, err := request.Build(resolved, route, limit, len(artifacts), total, more)
	if err != nil {
		return Result{}, berror.Validation(err.Error(), nil)
	}
	// Do not mutate the immutable snapshot's backing slice. Negative metadata is
	// unknown to the Android bridge and must be omitted from the wire response.
	artifacts = append([]Artifact(nil), artifacts...)
	for i := range artifacts {
		artifacts[i].SizeBytes = dirpage.KnownMetadata(artifacts[i].SizeBytes)
		artifacts[i].ModifiedAtEpochMillis = dirpage.KnownMetadata(artifacts[i].ModifiedAtEpochMillis)
	}
	result := success(summary, nil, artifacts)
	result.DirectoryPage = page
	return result, nil
}
