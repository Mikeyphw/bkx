package services

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"sort"
	"strings"
	"time"

	"bkx/internal/berror"
	"bkx/internal/dirpage"
	"bkx/internal/dirsnapshot"
)

// The verified mount identity includes its namespace. Bind every nested mount
// under the volume as well, including mounts outside this directory, so a
// topology change cannot silently change the admitted rows on later pages.
func privilegedTopology(identity string, m mountRecord, rows []mountRecord) string {
	var bindings []string
	for _, r := range rows {
		if underMount(r.path, m.path) {
			bindings = append(bindings, mountIdentity(identity, r))
		}
	}
	sort.Strings(bindings)
	return fmt.Sprintf("%x", sha256.Sum256([]byte(strings.Join(bindings, "\x00"))))
}

func openPrivilegedSnapshotDirectory(path, identity string) (*os.File, mountRecord, []mountRecord, string, error) {
	m, rows, e := verifyPrivilegedPath(path, identity, false)
	if e != nil {
		return nil, m, nil, "", e
	}
	f, e := openMediaPath(path, m, true)
	if e != nil {
		return nil, m, nil, "", e
	}
	descriptor, e := nativeDescriptorBinding(f)
	if e != nil {
		f.Close()
		return nil, m, nil, "", e
	}
	return f, m, rows, "privileged:" + identity + ":" + privilegedTopology(identity, m, rows) + ":" + descriptor, nil
}

func (d *Dispatcher) privilegedSnapshotList(ctx OperationContext, path, identity string, hidden bool, limit, offset int, id string, request dirpage.Request) (Result, error) {
	check := func() error { return checkCancelled(ctx, "listing privileged directory snapshot") }
	if e := check(); e != nil {
		return Result{}, e
	}
	key := dirsnapshot.Key{ID: id, Owner: ctx.Owner, Path: path, RequestedPath: request.Path, Hidden: hidden, Limit: min(limit, 1000), RequestedLimit: limit}
	binding := func() (string, error) {
		f, _, _, value, e := openPrivilegedSnapshotDirectory(path, identity)
		if f != nil {
			f.Close()
		}
		return value, e
	}
	var e error
	key.Identity, e = binding()
	if e != nil {
		return Result{}, e
	}
	capture := func() ([]dirsnapshot.Item[Artifact], error) {
		f, m, rows, value, e := openPrivilegedSnapshotDirectory(path, identity)
		if e != nil {
			return nil, e
		}
		defer f.Close()
		if value != key.Identity {
			return nil, dirsnapshot.ErrExpired
		}
		entries, e := readPrivilegedDirectory(ctx, f, path, m, rows, hidden, dirsnapshot.MaxEntries)
		if e != nil {
			return nil, e
		}
		items := make([]dirsnapshot.Item[Artifact], 0, len(entries))
		for i, entry := range entries {
			if i%32 == 0 {
				if e = check(); e != nil {
					return nil, e
				}
			}
			size, modified := entry.SizeBytes, entry.ModifiedAtEpochMillis
			a := Artifact{Label: entry.Kind, Path: entry.Path, SizeBytes: &size, ModifiedAtEpochMillis: &modified}
			items = append(items, dirsnapshot.Item[Artifact]{Identity: entry.Path, Value: a, Bytes: 256 + len(a.Path) + len(a.Label)})
		}
		if after, e := binding(); e != nil || after != key.Identity {
			return nil, dirsnapshot.ErrExpired
		}
		return items, nil
	}
	page, total, e := d.directorySnapshots.PageWithCheck(key, offset, time.Now(), check, capture)
	if e != nil {
		if errors.Is(e, dirsnapshot.ErrExpired) || errors.Is(e, dirsnapshot.ErrCapacity) || errors.Is(e, dirsnapshot.ErrDuplicate) {
			return Result{}, berror.Validation(e.Error(), nil)
		}
		return Result{}, e
	}
	// Never serve a cached privileged page on the authority of its old mount table.
	f, _, rows, after, e := openPrivilegedSnapshotDirectory(path, identity)
	if f != nil {
		f.Close()
	}
	if e != nil || after != key.Identity {
		d.directorySnapshots.Invalidate(key)
		return Result{}, berror.Validation("Privileged directory or mount topology changed; refresh", nil)
	}
	for _, a := range page {
		if _, e = observedMediaMount(rows, a.Path); e != nil {
			d.directorySnapshots.Invalidate(key)
			return Result{}, berror.Validation("Nested mount changed during browsing; refresh", nil)
		}
	}
	if e = check(); e != nil {
		if offset == 0 {
			d.directorySnapshots.Invalidate(key)
		}
		return Result{}, e
	}
	more := offset+len(page) < total
	suffix := ""
	if more {
		suffix = " More entries are available."
	}
	return directoryListResult(request, path, "privileged", key.Limit, total, more, fmt.Sprintf("Listed %d of %d entries in %s.%s", len(page), total, path, suffix), page)
}
