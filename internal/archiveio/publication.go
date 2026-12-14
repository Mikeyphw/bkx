package archiveio

import (
	"bkx/internal/storageguard"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

const publicationJournalSuffix = ".bkx-publish.json"

var ErrPublicationCancelled = errors.New("archive publication cancelled")
var ErrPublicationPending = errors.New("archive publication interrupted; inspect the retained transaction journal before retrying")

func publicationJournalPath(base string) string { return base + publicationJournalSuffix }
func requireNoPublicationJournal(base string) error {
	_, err := os.Lstat(publicationJournalPath(base))
	if err == nil {
		return fmt.Errorf("%w: %s", ErrPublicationPending, publicationJournalPath(base))
	}
	if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

type publicationMember struct {
	Stage  string `json:"stage"`
	Final  string `json:"final"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256"`
	Device uint64 `json:"device"`
	Inode  uint64 `json:"inode"`
}
type publicationJournal struct {
	Version int                           `json:"schema_version"`
	Base    string                        `json:"base"`
	Members []publicationMember           `json:"members"`
	Binding *storageguard.RecoveryBinding `json:"binding,omitempty"`
}

// publishBoundSet commits an already fsynced set using the held directory.
// The base is renamed last. A durable journal blocks discovery/retry until all
// parts have been read back and the directory entry changes have been synced.
// On disconnection or uncertain rollback the journal is deliberately retained.
func publishBoundSet(dir *storageguard.Directory, staged, finals []string, cancelled func() bool) (err error) {
	if len(staged) == 0 || len(staged) != len(finals) {
		return fmt.Errorf("invalid archive publication mapping")
	}
	if err = dir.Check(); err != nil {
		return err
	}
	fdPath := dir.FDPath()
	base := filepath.Base(finals[0])
	binding, _ := dir.RecoveryBinding() // No recovery authority if boot identity is unavailable.
	journal := publicationJournal{Version: 2, Base: base, Binding: binding}
	if err = RequireArchiveOutputSetAbsent(filepath.Join(fdPath, base)); err != nil {
		return err
	}
	seen := map[string]bool{}
	for i, stage := range staged {
		if filepath.Dir(stage) != fdPath || filepath.Dir(finals[i]) != dir.Path() {
			return fmt.Errorf("archive publication must remain in the bound directory")
		}
		name := filepath.Base(finals[i])
		if !ArchiveOutputMemberName(base, name) || name == base+publicationJournalSuffix || seen[name] {
			return fmt.Errorf("invalid archive publication name %s", name)
		}
		seen[name] = true
		if err = validateMultipartPart(stage); err != nil {
			return err
		}
		st, e := os.Lstat(stage)
		if e != nil {
			return e
		}
		digest, e := sha256File(stage)
		if e != nil {
			return e
		}
		identity, ok := st.Sys().(*syscall.Stat_t)
		if !ok {
			return fmt.Errorf("archive member identity unavailable")
		}
		journal.Members = append(journal.Members, publicationMember{filepath.Base(stage), name, st.Size(), digest, uint64(identity.Dev), uint64(identity.Ino)})
	}
	if cancelled != nil && cancelled() {
		return ErrPublicationCancelled
	}
	if err = dir.Check(); err != nil {
		return err
	}
	jpath := publicationJournalPath(filepath.Join(fdPath, base))
	j, e := os.OpenFile(jpath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if e != nil {
		return e
	}
	defer j.Close()
	if e = syscall.Flock(int(j.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); e != nil {
		return e
	}
	// Do not erase an incomplete journal: even an interrupted journal write must
	// fail closed. It cannot authorize automatic cleanup after a process death.
	payload, e := json.Marshal(journal)
	if e == nil {
		_, e = j.Write(payload)
	}
	if e == nil {
		e = j.Sync()
	}
	if e != nil {
		return e
	}
	if e = dir.Sync(); e != nil {
		return e
	}
	order := make([]int, 0, len(staged))
	for i := 1; i < len(staged); i++ {
		order = append(order, i)
	}
	order = append(order, 0)
	published := map[string]os.FileInfo{}
	committed := false
	defer func() {
		if committed || err == nil {
			return
		}
		rolledBack := false
		defer func() {
			if !rolledBack {
				err = fmt.Errorf("%w: %s (%w)", ErrPublicationPending, publicationJournalPath(finals[0]), err)
			}
		}()
		// Roll back only names proven to be ours, on the original live directory.
		// Never remove paths on a remounted replacement or delete uncertain data.
		if dir.Check() != nil {
			return
		}
		for name, info := range published {
			path := filepath.Join(fdPath, name)
			now, e := os.Lstat(path)
			if e != nil || !os.SameFile(info, now) {
				return
			}
			if e = os.Remove(path); e != nil {
				return
			}
		}
		if dir.Check() != nil || dir.Sync() != nil {
			return
		}
		if removeOwnedJournal(jpath, j) == nil && dir.Sync() == nil {
			rolledBack = true
		}
	}()
	for _, i := range order {
		if cancelled != nil && cancelled() {
			return ErrPublicationCancelled
		}
		m := journal.Members[i]
		info, e := os.Lstat(filepath.Join(fdPath, m.Stage))
		if e != nil {
			return e
		}
		if e = dir.RenameNoReplace(m.Stage, m.Final); e != nil {
			return e
		}
		published[m.Final] = info
		if e = dir.Sync(); e != nil {
			return e
		}
	}
	// The final bytes must match each staged member, even with --no-verify.
	// Archive semantic verification remains the caller's separate option.
	for _, m := range journal.Members {
		if e = dir.Check(); e != nil {
			return e
		}
		path := filepath.Join(fdPath, m.Final)
		st, e := os.Lstat(path)
		if e != nil {
			return e
		}
		if !st.Mode().IsRegular() || st.Size() != m.Size || !os.SameFile(published[m.Final], st) {
			return fmt.Errorf("published archive member identity/size mismatch: %s", m.Final)
		}
		digest, e := sha256File(path)
		if e != nil {
			return e
		}
		if digest != m.SHA256 {
			return fmt.Errorf("published archive member digest mismatch: %s", m.Final)
		}
	}
	if cancelled != nil && cancelled() {
		return ErrPublicationCancelled
	}
	if e = dir.Check(); e != nil {
		return e
	}
	if e = dir.Sync(); e != nil {
		return e
	}
	// Record the commit decision only after all readbacks, cancellation and
	// mount checks. Recovery may finalize this exact decision, never replay
	// an incomplete copy or an unrecorded cancellation.
	if _, e = j.Write(commitReadyMarker(payload)); e != nil {
		return e
	}
	if e = j.Sync(); e != nil {
		return e
	}
	committed = true
	if e = dir.Check(); e != nil {
		return e
	}
	if e = removeOwnedJournal(jpath, j); e != nil {
		return e
	}
	if e = dir.Sync(); e != nil {
		return e
	}
	// Commit already occurred: never delete an archive if its mount disappears
	// after the durable commit. Return failure rather than false success.
	return dir.Check()
}

// A complete durable commit record is distinct from an intent-only journal.
func commitReadyMarker(payload []byte) []byte {
	sum := sha256.Sum256(payload)
	return []byte("\nCOMMIT_READY " + hex.EncodeToString(sum[:]) + "\n")
}

func removeOwnedJournal(path string, file *os.File) error {
	info, err := file.Stat()
	if err != nil {
		return err
	}
	now, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if !os.SameFile(info, now) || !now.Mode().IsRegular() {
		return ErrPublicationPending
	}
	return os.Remove(path)
}

// ReconcileArchivePublication only finalizes a previously durable commit
// decision, with the exact original mount and member identities and bytes.
// It never completes a partial copy, removes member files or replays a rename.
// Legacy, torn, active, cancelled and remounted transactions remain pending.
func ReconcileArchivePublication(base string) error {
	return reconcileArchivePublication(base, true)
}

// InspectArchivePublication verifies a pending durable commit without mutation.
func InspectArchivePublication(base string) error {
	return reconcileArchivePublication(base, false)
}

func reconcileArchivePublication(base string, finalize bool) error {
	dir, err := storageguard.Open(filepath.Dir(base))
	if err != nil {
		return err
	}
	defer dir.Close()
	name := filepath.Base(base)
	path := publicationJournalPath(filepath.Join(dir.FDPath(), name))
	fd, err := syscall.Open(path, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if err != nil {
		return err
	}
	file := os.NewFile(uintptr(fd), path)
	defer file.Close()
	if err := syscall.Flock(fd, syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return err
	}
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return ErrPublicationPending
	}
	const maxJournal = 32 * 1024 * 1024
	raw, err := io.ReadAll(io.LimitReader(file, maxJournal+1))
	if err != nil || len(raw) > maxJournal {
		return ErrPublicationPending
	}
	payload, marker, ok := bytes.Cut(raw, []byte("\n"))
	if !ok || !bytes.Equal(append([]byte{'\n'}, marker...), commitReadyMarker(payload)) {
		return ErrPublicationPending
	}
	var journal publicationJournal
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if err = decoder.Decode(&journal); err != nil || journal.Version != 2 || journal.Base != name || journal.Binding == nil || len(journal.Members) < 1 || len(journal.Members) > maxArchiveEntries+1 {
		return ErrPublicationPending
	}
	var extra any
	if decoder.Decode(&extra) != io.EOF {
		return ErrPublicationPending
	}
	binding, err := dir.RecoveryBinding()
	if err != nil || *binding != *journal.Binding {
		return storageguard.ErrChanged
	}
	seen := map[string]bool{}
	for i, member := range journal.Members {
		expected := filepath.Base(multipartPartName(name, i+1))
		if member.Final != expected && !(i > 0 && i == len(journal.Members)-1 && member.Final == filepath.Base(multipartManifestPath(name))) {
			return ErrPublicationPending
		}
		if member.Size < 0 || seen[member.Final] || member.Stage == member.Final || filepath.Base(member.Stage) != member.Stage || !strings.HasPrefix(member.Stage, "."+name+".") {
			return ErrPublicationPending
		}
		seen[member.Final] = true
		if _, e := os.Lstat(filepath.Join(dir.FDPath(), member.Stage)); !os.IsNotExist(e) {
			return ErrPublicationPending
		}
		if err = verifyRecoveryMember(dir, member); err != nil {
			return err
		}
	}
	entries, err := os.ReadDir(dir.FDPath())
	if err != nil {
		return err
	}
	for _, entry := range entries {
		n := entry.Name()
		if ArchiveOutputMemberName(name, n) && n != name+publicationJournalSuffix && !seen[n] {
			return ErrPublicationPending
		}
	}
	if err = dir.Check(); err != nil {
		return err
	}
	if !finalize {
		return nil
	}
	if err = dir.Sync(); err != nil {
		return err
	}
	if err = removeOwnedJournal(path, file); err != nil {
		return err
	}
	if err = dir.Sync(); err != nil {
		return err
	}
	return dir.Check()
}

func verifyRecoveryMember(dir *storageguard.Directory, member publicationMember) error {
	if err := dir.Check(); err != nil {
		return err
	}
	path := filepath.Join(dir.FDPath(), member.Final)
	fd, err := syscall.Open(path, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if err != nil {
		return err
	}
	f := os.NewFile(uintptr(fd), path)
	defer f.Close()
	st, err := f.Stat()
	if err != nil || !st.Mode().IsRegular() || st.Size() != member.Size {
		return ErrPublicationPending
	}
	id, ok := st.Sys().(*syscall.Stat_t)
	if !ok || uint64(id.Dev) != member.Device || uint64(id.Ino) != member.Inode {
		return ErrPublicationPending
	}
	h := sha256.New()
	n, err := io.Copy(h, io.LimitReader(f, member.Size))
	if err != nil || n != member.Size || hex.EncodeToString(h.Sum(nil)) != member.SHA256 {
		return ErrPublicationPending
	}
	var b [1]byte
	n2, e := f.Read(b[:])
	if n2 != 0 || e != io.EOF {
		return ErrPublicationPending
	}
	now, err := os.Lstat(path)
	if err != nil || !os.SameFile(st, now) || now.Size() != member.Size || !now.ModTime().Equal(st.ModTime()) {
		return ErrPublicationPending
	}
	return dir.Check()
}

// PublishArchiveSet stages an archive set from a different filesystem into
// hidden files in the already-bound destination, then atomically publishes each
// complete part. It does not consume or modify the original staged inputs.
func PublishArchiveSet(dir *storageguard.Directory, sources, finals []string, cancelled func() bool, progress func(int64)) (int64, error) {
	if len(sources) == 0 || len(sources) != len(finals) {
		return 0, fmt.Errorf("invalid archive publication mapping")
	}
	staged := []string{}
	defer func() {
		if dir.Check() == nil && requireNoPublicationJournal(filepath.Join(dir.FDPath(), filepath.Base(finals[0]))) == nil {
			removeAll(staged)
		}
	}()
	var total int64
	for i, source := range sources {
		if err := dir.Check(); err != nil {
			return 0, err
		}
		if filepath.Dir(finals[i]) != dir.Path() {
			return 0, fmt.Errorf("archive destination changed")
		}
		in, e := os.Open(source)
		if e != nil {
			return 0, e
		}
		info, e := in.Stat()
		if e != nil || !info.Mode().IsRegular() {
			in.Close()
			return 0, fmt.Errorf("invalid staged archive input")
		}
		out, e := os.CreateTemp(dir.FDPath(), "."+filepath.Base(finals[0])+".bkx-stage-*")
		if e != nil {
			in.Close()
			return 0, e
		}
		staged = append(staged, out.Name())
		h := sha256.New()
		buf := make([]byte, 64*1024)
		var copied int64
		for {
			if cancelled != nil && cancelled() {
				e = ErrPublicationCancelled
				break
			}
			n, re := in.Read(buf)
			if n > 0 {
				if int64(n) > info.Size()-copied {
					e = fmt.Errorf("staged archive grew")
					break
				}
				wn, we := io.MultiWriter(out, h).Write(buf[:n])
				if we != nil {
					e = we
					break
				}
				if wn != n {
					e = io.ErrShortWrite
					break
				}
				copied += int64(n)
				if progress != nil {
					progress(total + copied)
				}
			}
			if errors.Is(re, io.EOF) {
				break
			}
			if re != nil {
				e = re
				break
			}
		}
		if e == nil && copied != info.Size() {
			e = fmt.Errorf("staged archive shrank")
		}
		if e == nil {
			e = out.Sync()
		}
		ce := out.Close()
		_ = in.Close()
		if e != nil {
			return 0, e
		}
		if ce != nil {
			return 0, ce
		}
		digest, e := sha256File(out.Name())
		if e != nil {
			return 0, e
		}
		if digest != hex.EncodeToString(h.Sum(nil)) {
			return 0, fmt.Errorf("archive staging readback mismatch")
		}
		total += copied
	}
	if err := publishBoundSet(dir, staged, finals, cancelled); err != nil {
		return 0, err
	}
	return total, nil
}
