package storageguard

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// Sources holds source root identities for the duration of an operation. It
// detects a disconnected/replaced selected root even if the replacement has
// identical file names, size and modification time. It does not represent a
// saved-job identity or a snapshot of changing file contents.
type Sources struct{ roots []*sourceRoot }
type sourceRoot struct {
	path, original   string
	file             *os.File
	info             os.FileInfo
	mount, namespace string
}

const openPathOnly = 0x200000 // Linux O_PATH; do not read a device or FIFO.
func openSource(path string) (*os.File, error) {
	fd, e := syscall.Open(path, openPathOnly|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0)
	if e != nil {
		return nil, e
	}
	return os.NewFile(uintptr(fd), path), nil
}
func BindSources(paths []string) (*Sources, error) {
	s := &Sources{}
	keep := false
	defer func() {
		if !keep {
			s.Close()
		}
	}()
	seen := map[string]bool{}
	for _, path := range paths {
		original, e := filepath.Abs(path)
		if e != nil {
			return nil, e
		}
		p, e := filepath.EvalSymlinks(original)
		if e != nil {
			return nil, e
		}
		p, e = filepath.Abs(p)
		if e != nil {
			return nil, e
		}
		if seen[original] {
			continue
		}
		seen[original] = true
		f, e := openSource(p)
		if e != nil {
			return nil, e
		}
		r := &sourceRoot{path: p, original: original, file: f}
		s.roots = append(s.roots, r)
		r.info, e = f.Stat()
		if e != nil {
			return nil, e
		}
		if !r.info.IsDir() && !r.info.Mode().IsRegular() {
			return nil, fmt.Errorf("unsupported source root type: %s", p)
		}
		r.mount, e = mountID(f)
		if e != nil {
			return nil, e
		}
		r.namespace, e = os.Readlink("/proc/self/ns/mnt")
		if e != nil {
			return nil, e
		}
	}
	if e := s.Check(); e != nil {
		return nil, e
	}
	keep = true
	return s, nil
}
func (s *Sources) Close() {
	for _, r := range s.roots {
		_ = r.file.Close()
	}
}
func (s *Sources) Check() error {
	ns, e := os.Readlink("/proc/self/ns/mnt")
	if e != nil {
		return fmt.Errorf("%w: mount namespace", ErrChanged)
	}
	for _, r := range s.roots {
		if ns != r.namespace {
			return ErrChanged
		}
		resolved, e := filepath.EvalSymlinks(r.original)
		if e != nil || resolved != r.path {
			return fmt.Errorf("%w: %s", ErrChanged, r.original)
		}
		f, e := openSource(r.path)
		if e != nil {
			return fmt.Errorf("%w: %s: %v", ErrChanged, r.path, e)
		}
		info, e := f.Stat()
		m, me := mountID(f)
		_ = f.Close()
		if e != nil || me != nil || !os.SameFile(info, r.info) || m != r.mount {
			return fmt.Errorf("%w: %s", ErrChanged, r.path)
		}
	}
	return nil
}

// MatchFile verifies that a read descriptor still denotes an admitted source.
func (s *Sources) MatchFile(f *os.File) error {
	if err := s.Check(); err != nil {
		return err
	}
	st, err := f.Stat()
	if err != nil {
		return err
	}
	m, err := mountID(f)
	if err != nil {
		return err
	}
	for _, root := range s.roots {
		if os.SameFile(st, root.info) && m == root.mount {
			return nil
		}
	}
	return ErrChanged
}

// SavedPathProof binds a freshly resolved endpoint to the current mount and inode.
// A public removable root must itself be a mount, never an abandoned directory.
func SavedPathProof(root, path string, requireMounted bool) (string, error) {
	canonical, err := filepath.EvalSymlinks(root)
	if err != nil || canonical != root {
		return "", ErrChanged
	}
	rootDir, err := Open(root)
	if err != nil {
		return "", err
	}
	defer rootDir.Close()
	if requireMounted {
		parent, e := Open(filepath.Dir(root))
		if e != nil {
			return "", e
		}
		defer parent.Close()
		if parent.mount == rootDir.mount {
			return "", ErrChanged
		}
	}
	relative, err := filepath.Rel(root, path)
	if err != nil || relative == ".." || strings.HasPrefix(relative, "../") {
		return "", ErrChanged
	}
	source, err := BindSources([]string{path})
	if err != nil {
		return "", err
	}
	defer source.Close()
	r := source.roots[0]
	if r.original != r.path || r.mount != rootDir.mount || r.namespace != rootDir.namespace {
		return "", ErrChanged
	}
	stat, ok := r.info.Sys().(*syscall.Stat_t)
	rootStat, rootOK := rootDir.info.Sys().(*syscall.Stat_t)
	if !ok || !rootOK {
		return "", ErrChanged
	}
	if err = rootDir.Check(); err != nil {
		return "", err
	}
	if err = source.Check(); err != nil {
		return "", err
	}
	return fmt.Sprintf("%s:%s:%d:%d:%d:%d", r.namespace, r.mount, rootStat.Dev, rootStat.Ino, stat.Dev, stat.Ino), nil
}
