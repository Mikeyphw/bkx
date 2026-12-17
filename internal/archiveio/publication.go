package archiveio

import (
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

	"bkx/internal/storageguard"
	"bkx/internal/validation"
)

const publicationJournalSuffix = ".bkx-publish.json"
const maxPublicationJournalBytes = 32 * 1024 * 1024

var ErrPublicationCancelled = errors.New("archive publication cancelled")
var ErrPublicationPending = errors.New("archive publication interrupted; inspect the retained transaction journal before retrying")
var ErrAtomicPublicationUnsupported = errors.New("destination filesystem does not support atomic no-overwrite archive publication")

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
// The base is published last. A durable journal blocks discovery/retry until
// every member has been independently read back and directory entries synced.
// On disconnection or uncertain rollback the journal is deliberately retained.
func publishBoundSet(dir *storageguard.Directory, staged, finals []string, cancelled func() bool) error {
	// Observe the held directory, not a mutable user path. Only portable
	// filesystems get the exclusive-copy fallback; other filesystems fail closed.
	observed, err := validation.ObserveFilesystem(dir.FDPath())
	if err != nil {
		return err
	}
	return publishBoundSetWithRename(dir, staged, finals, cancelled, dir.RenameNoReplace, portableCopyAllowed(observed.Type))
}

func portableCopyAllowed(filesystem string) bool {
	return filesystem == "fuse" || filesystem == "fat" || filesystem == "exfat"
}

// The rename/policy seam permits testing RENAME_NOREPLACE refusal on a host
// without modifying any process-wide syscall behavior.
func publishBoundSetWithRename(dir *storageguard.Directory, staged, finals []string, cancelled func() bool, rename func(string, string) error, allowCopy bool) error {
	return publishBoundSetWithLock(dir, staged, finals, cancelled, rename, allowCopy, syscall.Flock)
}

// An exclusive journal name is the writer reservation. On portable mounts
// which cannot flock it, schema V4 additionally forbids automated recovery:
// another process must never remove a live writer's journal.
func publishBoundSetWithLock(dir *storageguard.Directory, staged, finals []string, cancelled func() bool, rename func(string, string) error, allowCopy bool, lock func(int, int) error) (err error) {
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
	if allowCopy {
		// V3 retains the original intent and appends an exact final-inode
		// roster before its durable commit marker. V2 readers fail closed.
		journal.Version = 3
	}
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
	payload, e := json.Marshal(journal)
	if e != nil {
		return e
	}
	// Keep both V3 records and their marker within the recovery reader's
	// bound. The final device/inode fields may each grow to 20 digits.
	journalBytes := len(payload) + 128
	if journal.Version == 3 {
		journalBytes += len(payload) + 40*len(journal.Members)
	}
	if journalBytes > maxPublicationJournalBytes {
		return fmt.Errorf("archive publication journal exceeds recovery size limit")
	}
	jpath := publicationJournalPath(filepath.Join(fdPath, base))
	j, e := os.OpenFile(jpath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if e != nil {
		return e
	}
	defer j.Close()
	if e = lock(int(j.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); e != nil && allowCopy && publicationLockUnsupported(e) {
		// Exclusive creation still prevents cooperating writers from entering.
		// V4 is deliberately not accepted by decodeCommittedPublication, even
		// if a later recovery process happens to be able to acquire a flock.
		journal.Version = 4
		payload, e = json.Marshal(journal)
	}
	if e != nil {
		// No intent or final member was written. Remove only our journal on
		// the still-bound mount, or leave it pending when identity is uncertain.
		if dir.Check() == nil && removeOwnedJournal(jpath, j) == nil && dir.Sync() == nil {
			return fmt.Errorf("locking archive publication journal: %w", e)
		}
		return fmt.Errorf("%w: locking archive publication journal: %w", ErrPublicationPending, e)
	}
	// Do not erase an incomplete journal: even an interrupted journal write must
	// fail closed. It cannot authorize automatic cleanup after a process death.
	_, e = j.Write(payload)
	if e == nil {
		e = j.Sync()
	}
	if e != nil {
		return fmt.Errorf("%w: writing/syncing publication journal: %w", ErrPublicationPending, e)
	}
	if e = dir.Sync(); e != nil {
		return fmt.Errorf("%w: syncing publication intent: %w", ErrPublicationPending, e)
	}
	order := make([]int, 0, len(staged))
	for i := 1; i < len(staged); i++ {
		order = append(order, i)
	}
	order = append(order, 0)
	published := map[string]os.FileInfo{}
	// Keep copied output descriptors open until rollback/commit has finished.
	// An unlinked/recreated name cannot recycle an inode still held open.
	var copyHandles []*os.File
	defer func() {
		for _, handle := range copyHandles {
			_ = handle.Close()
		}
	}()
	uncertainCreation := false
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
		if uncertainCreation || dir.Check() != nil {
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
		if !memberIdentityMatches(info, m) {
			return fmt.Errorf("staged archive member changed before publication: %s", m.Stage)
		}
		if e = rename(m.Stage, m.Final); e != nil {
			if !atomicRenameUnsupported(e) {
				return fmt.Errorf("publishing archive member %s: %w", m.Final, e)
			}
			if !allowCopy {
				return fmt.Errorf("%w: %s: %w", ErrAtomicPublicationUnsupported, m.Final, e)
			}
			// The journal is durable before we create any visible final name.
			// A copy cannot overwrite an existing name and is never considered
			// committed until its independent readback and final identity record.
			if e = copyPublicationMember(dir, jpath, j, m, info, cancelled, published, &copyHandles, &uncertainCreation); e != nil {
				return fmt.Errorf("publishing archive member %s by exclusive copy: %w", m.Final, e)
			}
		} else {
			published[m.Final] = info
		}
		if e = dir.Sync(); e != nil {
			return fmt.Errorf("syncing directory after publishing archive member %s: %w", m.Final, e)
		}
	}
	// The final bytes must match each staged member, even with --no-verify.
	// Archive semantic verification remains the caller's separate option.
	finalJournal := journal
	finalJournal.Members = append([]publicationMember(nil), journal.Members...)
	for i, m := range journal.Members {
		if e = dir.Check(); e != nil {
			return e
		}
		if !ownedJournalMatches(jpath, j) {
			return ErrPublicationPending
		}
		path := filepath.Join(fdPath, m.Final)
		st, e := os.Lstat(path)
		if e != nil {
			return e
		}
		if !st.Mode().IsRegular() || st.Size() != m.Size || !os.SameFile(published[m.Final], st) {
			return fmt.Errorf("published archive member identity/size mismatch: %s", m.Final)
		}
		id, ok := st.Sys().(*syscall.Stat_t)
		if !ok {
			return fmt.Errorf("published archive member identity unavailable: %s", m.Final)
		}
		finalJournal.Members[i].Device, finalJournal.Members[i].Inode = uint64(id.Dev), uint64(id.Ino)
		if e = verifyPublicationMember(dir, finalJournal.Members[i], cancelled); e != nil {
			return fmt.Errorf("published archive member readback failed: %s: %w", m.Final, e)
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
	if !ownedJournalMatches(jpath, j) {
		return ErrPublicationPending
	}
	if journal.Version == 3 || journal.Version == 4 {
		finalPayload, encodeErr := json.Marshal(finalJournal)
		if encodeErr != nil {
			return encodeErr
		}
		record := append([]byte{'\n'}, finalPayload...)
		if len(payload)+len(record)+len(commitReadyMarker(nil)) > maxPublicationJournalBytes {
			return fmt.Errorf("final archive publication journal exceeds recovery size limit")
		}
		if _, e = j.Write(record); e != nil {
			return fmt.Errorf("writing final archive member identities: %w", e)
		}
		payload = append(payload, record...)
	}
	if _, e = j.Write(commitReadyMarker(payload)); e != nil {
		return fmt.Errorf("writing archive publication commit decision: %w", e)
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

// Only explicit unsupported-lock errors permit the exclusive-journal mode.
func publicationLockUnsupported(err error) bool {
	return errors.Is(err, syscall.ENOSYS) || errors.Is(err, syscall.EOPNOTSUPP)
}

// ENOSYS is common on filesystems which do not implement RENAME_NOREPLACE.
// Do not retry a collision, disconnect, I/O error or a context cancellation.
func atomicRenameUnsupported(err error) bool {
	return errors.Is(err, syscall.ENOSYS) || errors.Is(err, syscall.EOPNOTSUPP) ||
		errors.Is(err, syscall.EINVAL) || errors.Is(err, syscall.EPERM)
}

// memberIdentityMatches checks the original staged inode and expected bytes.
func memberIdentityMatches(info os.FileInfo, member publicationMember) bool {
	id, ok := info.Sys().(*syscall.Stat_t)
	return ok && info.Mode().IsRegular() && info.Size() == member.Size &&
		uint64(id.Dev) == member.Device && uint64(id.Ino) == member.Inode
}

func ownedJournalMatches(path string, file *os.File) bool {
	info, err := file.Stat()
	if err != nil {
		return false
	}
	now, err := os.Lstat(path)
	return err == nil && now.Mode().IsRegular() && os.SameFile(info, now)
}

// copyPublicationMember is a portable-filesystem fallback after an unsupported
// no-replace rename. Other file managers can see the incomplete name during
// copying; BKX's durable journal keeps it out of the usable archive set.
func copyPublicationMember(dir *storageguard.Directory, jpath string, journal *os.File, member publicationMember, stageInfo os.FileInfo,
	cancelled func() bool, published map[string]os.FileInfo, handles *[]*os.File, uncertain *bool) error {
	check := func() error {
		if cancelled != nil && cancelled() {
			return ErrPublicationCancelled
		}
		if err := dir.Check(); err != nil {
			return err
		}
		if !ownedJournalMatches(jpath, journal) {
			return ErrPublicationPending
		}
		return nil
	}
	if err := check(); err != nil {
		return err
	}
	stage := filepath.Join(dir.FDPath(), member.Stage)
	final := filepath.Join(dir.FDPath(), member.Final)
	fs, err := validation.ObserveFilesystem(dir.FDPath())
	if err != nil {
		return err
	}
	if err = fs.CheckFileSize(final, member.Size); err != nil {
		return err
	}
	if err = fs.CheckCapacity(final, member.Size); err != nil {
		return err
	}
	fd, err := syscall.Open(stage, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if err != nil {
		return err
	}
	in := os.NewFile(uintptr(fd), stage)
	defer in.Close()
	st, err := in.Stat()
	if err != nil || !os.SameFile(stageInfo, st) || !memberIdentityMatches(st, member) {
		return fmt.Errorf("staged archive member identity changed: %s", member.Stage)
	}
	// O_EXCL is the no-overwrite authority, including a concurrent symlink
	// or file appearing after our initial output-set check.
	out, err := os.OpenFile(final, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	*handles = append(*handles, out)
	outInfo, err := out.Stat()
	if err != nil || !outInfo.Mode().IsRegular() {
		*uncertain = true
		return fmt.Errorf("new archive member identity unavailable: %s", member.Final)
	}
	published[member.Final] = outInfo
	h := sha256.New()
	buf := make([]byte, 1024*1024)
	var copied int64
	for {
		if err = check(); err != nil {
			return err
		}
		n, readErr := in.Read(buf)
		if n > 0 {
			if int64(n) > member.Size-copied {
				return fmt.Errorf("staged archive member grew: %s", member.Stage)
			}
			written, writeErr := io.MultiWriter(out, h).Write(buf[:n])
			if writeErr != nil {
				return writeErr
			}
			if written != n {
				return io.ErrShortWrite
			}
			copied += int64(n)
		}
		if errors.Is(readErr, io.EOF) {
			break
		}
		if readErr != nil {
			return readErr
		}
	}
	if copied != member.Size || hex.EncodeToString(h.Sum(nil)) != member.SHA256 {
		return fmt.Errorf("staged archive bytes changed during copy: %s", member.Stage)
	}
	if err = out.Sync(); err != nil {
		return fmt.Errorf("syncing copied archive member: %w", err)
	}
	if err = check(); err != nil {
		return err
	}
	// Keep an independently opened read-only descriptor pinned while
	// closing the writer, so late close errors still fail before commit.
	readFD, err := syscall.Open(final, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if err != nil {
		return err
	}
	readHandle := os.NewFile(uintptr(readFD), final)
	*handles = append(*handles, readHandle)
	readInfo, err := readHandle.Stat()
	if err != nil || !readInfo.Mode().IsRegular() || !os.SameFile(outInfo, readInfo) {
		return fmt.Errorf("copied archive member replaced before closing writer: %s", member.Final)
	}
	if err = out.Close(); err != nil {
		return fmt.Errorf("closing copied archive member: %w", err)
	}
	// Independently reopen and verify exact identity and bytes before removing
	// the hidden stage; the final roster is verified again at commit.
	id, ok := outInfo.Sys().(*syscall.Stat_t)
	if !ok {
		*uncertain = true
		return fmt.Errorf("copied archive member identity unavailable: %s", member.Final)
	}
	finalMember := member
	finalMember.Device, finalMember.Inode = uint64(id.Dev), uint64(id.Ino)
	if err = verifyPublicationMember(dir, finalMember, cancelled); err != nil {
		return err
	}
	now, err := os.Lstat(stage)
	if err != nil || !os.SameFile(stageInfo, now) || !memberIdentityMatches(now, member) {
		return fmt.Errorf("staged archive member changed before cleanup: %s", member.Stage)
	}
	if err = check(); err != nil {
		return err
	}
	if err = os.Remove(stage); err != nil {
		return fmt.Errorf("retiring copied archive staging member: %w", err)
	}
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
		return fmt.Errorf("%w: locking archive publication journal: %w", ErrPublicationPending, err)
	}
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return ErrPublicationPending
	}
	raw, err := io.ReadAll(io.LimitReader(file, maxPublicationJournalBytes+1))
	if err != nil || len(raw) > maxPublicationJournalBytes {
		return ErrPublicationPending
	}
	journal, err := decodeCommittedPublication(raw)
	if err != nil || journal.Base != name || journal.Binding == nil || len(journal.Members) < 1 || len(journal.Members) > maxArchiveEntries+1 {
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

// A V3 record keeps the original staging intent and the final identities in
// separate JSON lines, followed by a commit marker over both exact lines.
// V2 records that used atomic rename retain their original on-disk format.
func decodeCommittedPublication(raw []byte) (publicationJournal, error) {
	var empty publicationJournal
	intent, remainder, ok := bytes.Cut(raw, []byte("\n"))
	if !ok {
		return empty, ErrPublicationPending
	}
	decode := func(payload []byte) (publicationJournal, error) {
		var journal publicationJournal
		d := json.NewDecoder(bytes.NewReader(payload))
		d.DisallowUnknownFields()
		if err := d.Decode(&journal); err != nil {
			return empty, ErrPublicationPending
		}
		var extra any
		if d.Decode(&extra) != io.EOF {
			return empty, ErrPublicationPending
		}
		return journal, nil
	}
	journal, err := decode(intent)
	if err != nil {
		return empty, err
	}
	switch journal.Version {
	case 2:
		if !bytes.Equal(append([]byte{'\n'}, remainder...), commitReadyMarker(intent)) {
			return empty, ErrPublicationPending
		}
		return journal, nil
	case 3:
		finalPayload, marker, ok := bytes.Cut(remainder, []byte("\n"))
		if !ok {
			return empty, ErrPublicationPending
		}
		combined := append(append(append([]byte(nil), intent...), '\n'), finalPayload...)
		if !bytes.Equal(append([]byte{'\n'}, marker...), commitReadyMarker(combined)) {
			return empty, ErrPublicationPending
		}
		final, err := decode(finalPayload)
		if err != nil || final.Version != 3 || final.Base != journal.Base || final.Binding == nil || journal.Binding == nil ||
			*final.Binding != *journal.Binding || len(final.Members) != len(journal.Members) {
			return empty, ErrPublicationPending
		}
		for i, original := range journal.Members {
			member := final.Members[i]
			// Only the newly created inode's identity may change at commit.
			if member.Stage != original.Stage || member.Final != original.Final || member.Size != original.Size ||
				member.SHA256 != original.SHA256 {
				return empty, ErrPublicationPending
			}
		}
		return final, nil
	default:
		return empty, ErrPublicationPending
	}
}

func verifyRecoveryMember(dir *storageguard.Directory, member publicationMember) error {
	if err := verifyPublicationMember(dir, member, nil); err != nil {
		return fmt.Errorf("%w: %w", ErrPublicationPending, err)
	}
	return nil
}

func verifyPublicationMember(dir *storageguard.Directory, member publicationMember, cancelled func() bool) error {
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
		return fmt.Errorf("archive member size or type changed: %s", member.Final)
	}
	id, ok := st.Sys().(*syscall.Stat_t)
	if !ok || uint64(id.Dev) != member.Device || uint64(id.Ino) != member.Inode {
		return fmt.Errorf("archive member identity changed: %s", member.Final)
	}
	h := sha256.New()
	n, err := io.Copy(cancellationWriter{h, cancelled}, io.LimitReader(f, member.Size))
	if errors.Is(err, ErrPublicationCancelled) {
		return err
	}
	if err != nil || n != member.Size || hex.EncodeToString(h.Sum(nil)) != member.SHA256 {
		return fmt.Errorf("archive member SHA-256 readback mismatch: %s", member.Final)
	}
	var b [1]byte
	n2, e := f.Read(b[:])
	if n2 != 0 || e != io.EOF {
		return fmt.Errorf("archive member grew during readback: %s", member.Final)
	}
	now, err := os.Lstat(path)
	if err != nil || !os.SameFile(st, now) || now.Size() != member.Size || !now.ModTime().Equal(st.ModTime()) {
		return fmt.Errorf("archive member changed during readback: %s", member.Final)
	}
	return dir.Check()
}

// PublishArchiveSet stages an archive set from a different filesystem into
// hidden files in the already-bound destination, then publishes each part
// under the journal with atomic rename or verified exclusive copy on portable
// filesystems. It does not consume or modify the original staged inputs.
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
