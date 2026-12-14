// Package storageguard binds a live operation to an opened Linux/Android
// directory and its kernel mount identity. It is not a persistent volume ID.
package storageguard

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"unsafe"
)

var ErrChanged = errors.New("storage disconnected or directory/mount identity changed")

// Directory holds the original mount and directory inode open. The kernel
// cannot recycle their identities while this descriptor remains live.
type Directory struct {
	path             string
	file             *os.File
	info             os.FileInfo
	mount, namespace string
}

func mountID(f *os.File) (string, error) {
	b, err := os.ReadFile(fmt.Sprintf("/proc/self/fdinfo/%d", f.Fd()))
	if err != nil {
		return "", err
	}
	for _, line := range strings.Split(string(b), "\n") {
		if value, ok := strings.CutPrefix(line, "mnt_id:"); ok {
			value = strings.TrimSpace(value)
			n, e := strconv.ParseUint(value, 10, 64)
			if e == nil && n > 0 {
				return value, nil
			}
		}
	}
	return "", fmt.Errorf("kernel mount identity unavailable")
}

func openDirectory(path string) (*os.File, error) {
	fd, err := syscall.Open(path, syscall.O_RDONLY|syscall.O_DIRECTORY|syscall.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(fd), path), nil
}

func Open(path string) (*Directory, error) {
	path, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	f, err := openDirectory(path)
	if err != nil {
		return nil, err
	}
	good := false
	defer func() {
		if !good {
			_ = f.Close()
		}
	}()
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	mount, err := mountID(f)
	if err != nil {
		return nil, err
	}
	ns, err := os.Readlink("/proc/self/ns/mnt")
	if err != nil {
		return nil, err
	}
	d := &Directory{path: path, file: f, info: info, mount: mount, namespace: ns}
	if err = d.Check(); err != nil {
		return nil, err
	}
	good = true
	return d, nil
}

// OpenAncestor pins the nearest existing directory before any mkdir or write.
// Missing ancestors are allowed, but symlinks and inaccessible paths are not.
func OpenAncestor(path string) (*Directory, error) {
	path, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	for {
		d, err := Open(path)
		if err == nil {
			return d, nil
		}
		if !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		if _, e := os.Lstat(path); !errors.Is(e, os.ErrNotExist) {
			return nil, err
		}
		parent := filepath.Dir(path)
		if parent == path {
			return nil, err
		}
		path = parent
	}
}

func (d *Directory) Close() error { return d.file.Close() }
func (d *Directory) Check() error {
	ns, err := os.Readlink("/proc/self/ns/mnt")
	if err != nil || ns != d.namespace {
		return fmt.Errorf("%w: mount namespace", ErrChanged)
	}
	f, err := openDirectory(d.path)
	if err != nil {
		return fmt.Errorf("%w: %s: %v", ErrChanged, d.path, err)
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !os.SameFile(d.info, info) {
		return fmt.Errorf("%w: %s", ErrChanged, d.path)
	}
	m, err := mountID(f)
	if err != nil || m != d.mount {
		return fmt.Errorf("%w: %s", ErrChanged, d.path)
	}
	return nil
}

// ContainsSameMount rejects a nested/replacement mount after the initial probe.
func (d *Directory) ContainsSameMount(other *Directory) error {
	if err := d.Check(); err != nil {
		return err
	}
	if err := other.Check(); err != nil {
		return err
	}
	if d.mount != other.mount || d.namespace != other.namespace {
		return ErrChanged
	}
	return nil
}

// FDPath uses the held directory rather than resolving a possibly replaced
// mount path. Call Check at operation boundaries. Never expose this as a user
// filesystem selection or persist the descriptor number in a receipt.
func (d *Directory) FDPath() string { return fmt.Sprintf("/proc/self/fd/%d", d.file.Fd()) }
func (d *Directory) Path() string   { return d.path }

// RecoveryBinding is deliberately valid only for the same boot and mounted
// directory. Reinserted media needs a separately reviewed persistent identity.
type RecoveryBinding struct {
	Boot      string `json:"boot"`
	Namespace string `json:"namespace"`
	Mount     string `json:"mount"`
	Device    uint64 `json:"device"`
	Inode     uint64 `json:"inode"`
}

func (d *Directory) RecoveryBinding() (*RecoveryBinding, error) {
	if err := d.Check(); err != nil {
		return nil, err
	}
	boot, err := os.ReadFile("/proc/sys/kernel/random/boot_id")
	if err != nil {
		return nil, err
	}
	id := strings.TrimSpace(string(boot))
	if len(id) != 36 {
		return nil, fmt.Errorf("invalid boot identity")
	}
	st, ok := d.info.Sys().(*syscall.Stat_t)
	if !ok {
		return nil, fmt.Errorf("directory identity unavailable")
	}
	return &RecoveryBinding{id, d.namespace, d.mount, uint64(st.Dev), uint64(st.Ino)}, nil
}

func (d *Directory) Sync() error { return d.file.Sync() }

// RenameNoReplace publishes an already complete file in the pinned directory.
// Refuse unsupported atomic primitives instead of copying to a visible name.
func (d *Directory) RenameNoReplace(oldName, newName string) error {
	return d.RenameFromNoReplace(d, oldName, newName)
}

// RenameFromNoReplace binds both source and destination parent directories.
func (d *Directory) RenameFromNoReplace(source *Directory, oldName, newName string) error {
	if oldName == "." || oldName == ".." || newName == "." || newName == ".." || oldName == "" || newName == "" || filepath.Base(oldName) != oldName || filepath.Base(newName) != newName {
		return fmt.Errorf("invalid publication member name")
	}
	if err := d.ContainsSameMount(source); err != nil {
		return err
	}
	old, err := syscall.BytePtrFromString(oldName)
	if err != nil {
		return err
	}
	newp, err := syscall.BytePtrFromString(newName)
	if err != nil {
		return err
	}
	var num uintptr
	switch runtime.GOARCH {
	case "amd64":
		num = 316
	case "arm64", "riscv64":
		num = 276
	case "386":
		num = 353
	case "arm":
		num = 382
	default:
		return syscall.ENOSYS
	}
	fd := d.file.Fd()
	_, _, errno := syscall.Syscall6(num, source.file.Fd(), uintptr(unsafe.Pointer(old)), fd, uintptr(unsafe.Pointer(newp)), 1, 0)
	runtime.KeepAlive(source.file)
	runtime.KeepAlive(d.file)
	if errno != 0 {
		return errno
	}
	return nil
}

// CreateDirectory makes missing descendants via the held descriptor, never by
// following a newly inserted symlink or crossing a nested mount.
func (d *Directory) CreateDirectory(path string) (*Directory, error) {
	return d.descendant(path, true)
}

// OpenDirectory opens only existing descendants with no symlinks or nested mounts.
func (d *Directory) OpenDirectory(path string) (*Directory, error) {
	return d.descendant(path, false)
}

func (d *Directory) descendant(path string, create bool) (*Directory, error) {
	path, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	rel, err := filepath.Rel(d.path, path)
	if err != nil || rel == ".." || strings.HasPrefix(rel, "../") {
		return nil, fmt.Errorf("destination is outside bound ancestor")
	}
	if err = d.Check(); err != nil {
		return nil, err
	}
	fd, err := syscall.Dup(int(d.file.Fd()))
	if err != nil {
		return nil, err
	}
	syscall.CloseOnExec(fd)
	defer func() { _ = syscall.Close(fd) }()
	if rel != "." {
		for _, name := range strings.Split(rel, string(filepath.Separator)) {
			next, e := syscall.Openat(fd, name, syscall.O_DIRECTORY|syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0)
			if create && errors.Is(e, os.ErrNotExist) {
				if e = d.Check(); e != nil {
					return nil, e
				}
				if e = syscall.Mkdirat(fd, name, 0755); e != nil && !errors.Is(e, os.ErrExist) {
					return nil, e
				}
				next, e = syscall.Openat(fd, name, syscall.O_DIRECTORY|syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0)
			}
			if e != nil {
				return nil, e
			}
			_ = syscall.Close(fd)
			fd = next
			// Read the identity using a temporary duplicate; do not take ownership of fd.
			dup, e := syscall.Dup(fd)
			if e != nil {
				return nil, e
			}
			syscall.CloseOnExec(dup)
			f := os.NewFile(uintptr(dup), name)
			m, e := mountID(f)
			_ = f.Close()
			if e != nil {
				return nil, e
			}
			if m != d.mount {
				return nil, ErrChanged
			}
		}
	}
	result, err := Open(path)
	if err != nil {
		return nil, err
	}
	if err = d.ContainsSameMount(result); err != nil {
		result.Close()
		return nil, err
	}
	var stat syscall.Stat_t
	if err = syscall.Fstat(fd, &stat); err != nil {
		result.Close()
		return nil, err
	}
	actual, ok := result.info.Sys().(*syscall.Stat_t)
	if !ok || actual.Ino != stat.Ino || actual.Dev != stat.Dev {
		result.Close()
		return nil, ErrChanged
	}
	return result, nil
}
