package services

import (
	"bufio"
	"crypto/sha256"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"unicode"

	"bkx/internal/berror"
	"bkx/internal/fsutil"
	"bkx/internal/listcancel"
	"bkx/internal/validation"
)

const privilegedMediaRoot = "/mnt/media_rw"
const privilegedMountBinding = "privileged_mount_identity"

type mountRecord struct {
	id, parent, device, root, path, filesystem, source string
	readOnly                                           bool
}

// mountinfo uses octal escaping, not shell quoting. Reject malformed fields,
// ambiguous mount stacks and unsafe paths rather than guessing device identity.
func decodeMountField(s string) (string, error) {
	var out strings.Builder
	for i := 0; i < len(s); i++ {
		if s[i] != '\\' {
			out.WriteByte(s[i])
			continue
		}
		if i+3 >= len(s) {
			return "", fmt.Errorf("invalid mountinfo escape")
		}
		switch s[i+1 : i+4] {
		case "040":
			out.WriteByte(' ')
		case "011":
			out.WriteByte('\t')
		case "012":
			out.WriteByte('\n')
		case "134":
			out.WriteByte('\\')
		default:
			return "", fmt.Errorf("invalid mountinfo escape")
		}
		i += 3
	}
	return out.String(), nil
}
func mountOption(options, wanted string) bool {
	for _, option := range strings.Split(options, ",") {
		if option == wanted {
			return true
		}
	}
	return false
}
func positiveMountNumber(value string) bool {
	n, err := strconv.ParseUint(value, 10, 64)
	return err == nil && n > 0
}
func parseMountInfo(r io.Reader) ([]mountRecord, error) {
	scanner := bufio.NewScanner(io.LimitReader(r, 16*1024*1024+1))
	scanner.Buffer(make([]byte, 4096), 1024*1024)
	var rows []mountRecord
	seen := map[string]bool{}
	consumed := 0
	for scanner.Scan() {
		consumed += len(scanner.Bytes()) + 1
		if consumed > 16*1024*1024 {
			return nil, fmt.Errorf("mount table exceeds limit")
		}
		f := strings.Split(scanner.Text(), " ")
		sep := -1
		for i := 6; i < len(f); i++ {
			if f[i] == "-" {
				sep = i
				break
			}
		}
		if len(f) < 10 || sep < 6 || len(f) != sep+4 || !positiveMountNumber(f[0]) || !positiveMountNumber(f[1]) || seen[f[0]] {
			return nil, fmt.Errorf("invalid mountinfo record")
		}
		dev := strings.Split(f[2], ":")
		if len(dev) != 2 {
			return nil, fmt.Errorf("invalid mount device")
		}
		for _, n := range dev {
			if _, e := strconv.ParseUint(n, 10, 32); e != nil {
				return nil, fmt.Errorf("invalid mount device")
			}
		}
		root, e := decodeMountField(f[3])
		if e != nil {
			return nil, e
		}
		path, e := decodeMountField(f[4])
		if e != nil {
			return nil, e
		}
		source, e := decodeMountField(f[sep+2])
		if e != nil {
			return nil, e
		}
		if !filepath.IsAbs(path) || filepath.Clean(path) != path || !filepath.IsAbs(root) || filepath.Clean(root) != root {
			return nil, fmt.Errorf("invalid mount path")
		}
		if mountOption(f[5], "ro") == mountOption(f[5], "rw") || mountOption(f[sep+3], "ro") == mountOption(f[sep+3], "rw") {
			return nil, fmt.Errorf("invalid mount access options")
		}
		seen[f[0]] = true
		rows = append(rows, mountRecord{f[0], f[1], f[2], root, path, f[sep+1], source, mountOption(f[5], "ro") || mountOption(f[sep+3], "ro")})
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	if len(rows) == 0 {
		return nil, fmt.Errorf("empty mount table")
	}
	return rows, nil
}
func underMount(path, root string) bool    { return path == root || strings.HasPrefix(path, root+"/") }
func privilegedMediaPath(path string) bool { return underMount(path, privilegedMediaRoot) }
func supportedMediaMount(m mountRecord) bool {
	if filepath.Dir(m.path) != privilegedMediaRoot || m.root != "/" || !strings.HasPrefix(m.source, "/dev/block/") {
		return false
	}
	if strings.TrimSpace(m.path) != m.path || strings.Contains(m.path, "\\") || strings.IndexFunc(m.path, unicode.IsControl) >= 0 {
		return false
	}
	switch m.filesystem {
	case "vfat", "exfat", "ntfs", "ntfs3", "fuseblk", "ext2", "ext3", "ext4", "f2fs", "iso9660", "udf":
		return true
	}
	return false
}
func mediaMounts(rows []mountRecord) []mountRecord {
	counts := map[string]int{}
	for _, m := range rows {
		counts[m.path]++
	}
	var result []mountRecord
	for _, m := range rows {
		if counts[m.path] == 1 && supportedMediaMount(m) {
			result = append(result, m)
		}
	}
	sort.Slice(result, func(i, j int) bool { return result[i].path < result[j].path })
	return result
}
func mountIdentity(namespace string, m mountRecord) string {
	return fmt.Sprintf("%x", sha256.Sum256([]byte(strings.Join([]string{namespace, m.id, m.parent, m.device, m.root, m.path, m.filesystem, m.source, strconv.FormatBool(m.readOnly)}, "\x00"))))
}
func observedMediaMount(rows []mountRecord, path string) (mountRecord, error) {
	for _, m := range mediaMounts(rows) {
		if !underMount(path, m.path) {
			continue
		}
		for _, other := range rows {
			if other.path != m.path && underMount(other.path, m.path) && underMount(path, other.path) {
				return mountRecord{}, berror.Validation("Nested mount is outside the selected removable volume", nil)
			}
		}
		return m, nil
	}
	return mountRecord{}, berror.NotFound("No verified privileged removable mount at selected path", nil)
}
func readPrivilegedMountTable() (string, []mountRecord, error) {
	if os.Geteuid() != 0 {
		return "", nil, berror.Permission("Privileged mount discovery requires the authorized root engine", nil)
	}
	namespace, err := os.Readlink("/proc/self/ns/mnt")
	if err != nil {
		return "", nil, err
	}
	f, err := os.Open("/proc/self/mountinfo")
	if err != nil {
		return "", nil, err
	}
	defer f.Close()
	rows, err := parseMountInfo(f)
	if err != nil {
		return "", nil, err
	}
	after, err := os.Readlink("/proc/self/ns/mnt")
	if err != nil || after != namespace {
		return "", nil, berror.Validation("Mount namespace changed during discovery", nil)
	}
	return namespace, rows, nil
}

// Linux O_PATH acquires a reference without opening a device/FIFO or following a symlink.
const mediaOPath = 0x200000

func descriptorMountID(fd int) (string, error) {
	info, err := os.ReadFile(fmt.Sprintf("/proc/self/fdinfo/%d", fd))
	if err != nil {
		return "", err
	}
	for _, line := range strings.Split(string(info), "\n") {
		if value, ok := strings.CutPrefix(line, "mnt_id:"); ok {
			value = strings.TrimSpace(value)
			if positiveMountNumber(value) {
				return value, nil
			}
		}
	}
	return "", fmt.Errorf("descriptor mount identity unavailable")
}
func checkMountDescriptor(fd int, m mountRecord) error {
	id, err := descriptorMountID(fd)
	if err != nil {
		return err
	}
	var st syscall.Stat_t
	if err = syscall.Fstat(fd, &st); err != nil {
		return err
	}
	dev := uint64(st.Dev)
	major := (dev>>8)&0xfff | (dev>>32)&0xfffff000
	minor := dev&0xff | (dev>>12)&0xffffff00
	if id != m.id || fmt.Sprintf("%d:%d", major, minor) != m.device || st.Mode&syscall.S_IFMT == syscall.S_IFLNK {
		return berror.Validation("Selected path is outside the observed mount or is a symlink", nil)
	}
	return nil
}

// Open each component without following symlinks. Verify the actual kernel mount
// ID, not just st_dev (bind mounts can share the same device number).
func openMediaPath(path string, m mountRecord, directory bool) (*os.File, error) {
	if !underMount(path, m.path) || filepath.Clean(path) != path {
		return nil, berror.Validation("Invalid mount-relative path", nil)
	}
	fd, err := syscall.Open("/", mediaOPath|syscall.O_DIRECTORY|syscall.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	defer func() {
		if fd >= 0 {
			syscall.Close(fd)
		}
	}()
	parts := strings.Split(strings.TrimPrefix(path, "/"), "/")
	prefix := ""
	for i, part := range parts {
		prefix += "/" + part
		flags := mediaOPath | syscall.O_NOFOLLOW | syscall.O_CLOEXEC
		if i < len(parts)-1 || directory {
			flags |= syscall.O_DIRECTORY
		}
		if i == len(parts)-1 && directory {
			flags = syscall.O_RDONLY | syscall.O_DIRECTORY | syscall.O_NOFOLLOW | syscall.O_CLOEXEC
		}
		next, e := syscall.Openat(fd, part, flags, 0)
		if e != nil {
			return nil, e
		}
		syscall.Close(fd)
		fd = next
		if underMount(prefix, m.path) {
			if e = checkMountDescriptor(fd, m); e != nil {
				return nil, e
			}
		}
	}
	f := os.NewFile(uintptr(fd), path)
	fd = -1
	return f, nil
}
func verifyMediaPath(path string, m mountRecord) error {
	f, err := openMediaPath(path, m, path == m.path)
	if err != nil {
		return err
	}
	return f.Close()
}
func descriptorEntry(f *os.File, path string) (fsutil.Entry, error) {
	info, err := f.Stat()
	if err != nil {
		return fsutil.Entry{}, err
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return fsutil.Entry{}, fmt.Errorf("missing stat identity")
	}
	return fsutil.Entry{Path: path, Name: filepath.Base(path), Kind: fsutil.Kind(info.Mode()), SizeBytes: info.Size(), ModifiedAtEpochMillis: info.ModTime().UnixMilli(), Mode: uint32(st.Mode) & 07777, UID: st.Uid, GID: st.Gid}, nil
}
func listPrivilegedMedia(ctx OperationContext, path string, m mountRecord, rows []mountRecord, hidden bool, limit, offset int) (fsutil.ListResult, error) {
	f, err := openMediaPath(path, m, true)
	if err != nil {
		return fsutil.ListResult{}, err
	}
	defer f.Close()
	entries, err := readPrivilegedDirectory(ctx, f, path, m, rows, hidden, 0)
	if err != nil {
		return fsutil.ListResult{}, err
	}
	if limit > 1000 {
		limit = 1000
	}
	total := len(entries)
	start := min(offset, total)
	end := min(start+limit, total)
	return fsutil.ListResult{Path: path, TotalCount: total, Offset: offset, Limit: limit, More: end < total, Entries: entries[start:end]}, nil
}

// The caller owns the verified descriptor for the entire capture. maxRaw
// counts hidden, inaccessible and excluded mount entries too.
func readPrivilegedDirectory(ctx OperationContext, f *os.File, path string, m mountRecord, rows []mountRecord, hidden bool, maxRaw int) ([]fsutil.Entry, error) {
	entries := []fsutil.Entry{}
	if err := streamPrivilegedDirectory(ctx, f, path, m, rows, hidden, maxRaw, func(entry fsutil.Entry) error { entries = append(entries, entry); return nil }); err != nil {
		return nil, err
	}

	if err := listcancel.StableSort(entries, func(a, b fsutil.Entry) bool {
		if (a.Kind == "directory") != (b.Kind == "directory") {
			return a.Kind == "directory"
		}
		x, y := strings.ToLower(a.Name), strings.ToLower(b.Name)
		if x != y {
			return x < y
		}
		return a.Name < b.Name
	}, func() error { return checkCancelled(ctx, "sorting privileged directory") }); err != nil {
		return nil, err
	}

	if err := checkCancelled(ctx, "publishing privileged listing"); err != nil {
		return nil, err
	}
	return entries, nil
}

// streamPrivilegedDirectory retains the same descriptor and nested-mount checks
// without accumulating a complete in-memory listing.
func streamPrivilegedDirectory(ctx OperationContext, f *os.File, path string, m mountRecord, rows []mountRecord, hidden bool, maxRaw int, emit func(fsutil.Entry) error) error {
	var err error
	raw := 0
	for {
		if err = checkCancelled(ctx, "listing privileged mount"); err != nil {
			return err
		}
		names, readErr := f.Readdirnames(256)
		if maxRaw > 0 && len(names) > maxRaw-raw {
			return berror.Validation("Directory exceeds snapshot capacity; choose a smaller folder", nil)
		}
		raw += len(names)
		for i, name := range names {
			if i%32 == 0 {
				if err = checkCancelled(ctx, "listing privileged mount"); err != nil {
					return err
				}
			}
			if !hidden && strings.HasPrefix(name, ".") {
				continue
			}
			child := filepath.Join(path, name)
			if _, e := observedMediaMount(rows, child); e != nil {
				continue
			}
			fd, e := syscall.Openat(int(f.Fd()), name, mediaOPath|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0)
			if e != nil {
				continue
			}
			item := os.NewFile(uintptr(fd), child)
			if checkMountDescriptor(fd, m) == nil {
				entry, e := descriptorEntry(item, child)
				if e == nil && (entry.Kind == "file" || entry.Kind == "directory") {
					if e = emit(entry); e != nil {
						item.Close()
						return e
					}
				}
			}
			item.Close()
		}
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			return readErr
		}
	}
	return checkCancelled(ctx, "publishing privileged listing")
}

func verifyPrivilegedPath(path, identity string, write bool) (mountRecord, []mountRecord, error) {
	namespace, rows, err := readPrivilegedMountTable()
	if err != nil {
		return mountRecord{}, nil, err
	}
	m, err := observedMediaMount(rows, path)
	if err != nil {
		return mountRecord{}, nil, err
	}
	if identity != "" && mountIdentity(namespace, m) != identity {
		return mountRecord{}, nil, berror.Validation("Privileged removable mount changed; refresh and reopen", nil)
	}
	if write && m.readOnly {
		return mountRecord{}, nil, berror.Validation("Privileged removable mount is read-only", nil)
	}
	if err = verifyMediaPath(m.path, m); err != nil {
		return mountRecord{}, nil, err
	}
	return m, rows, nil
}
func (d *Dispatcher) privilegedMounts(ctx OperationContext, p map[string]any) (Result, error) {
	if len(p) != 0 {
		return Result{}, berror.Validation("Privileged mount discovery accepts no parameters", nil)
	}
	namespace, rows, err := readPrivilegedMountTable()
	if err != nil {
		return Result{}, err
	}
	arts := []Artifact{}
	for _, m := range mediaMounts(rows) {
		if err = checkCancelled(ctx, "discovering privileged storage"); err != nil {
			return Result{}, err
		}
		if verifyMediaPath(m.path, m) != nil || syscall.Access(m.path, routeRead|routeSearch) != nil {
			continue
		}
		state := "rw"
		if m.readOnly {
			state = "ro"
		}
		metadata := map[string]string{"identity": mountIdentity(namespace, m), "access": state, "filesystem": m.filesystem, "max_file_bytes_state": "unknown", "preserve_posix_metadata": "unknown"}
		f, e := openMediaPath(m.path, m, true)
		if e != nil {
			continue
		}
		fs, e := validation.ObserveFilesystemFD(int(f.Fd()))
		f.Close()
		if e == nil {
			for k, v := range fs.Metadata() {
				metadata[k] = v
			}
			if fs.ReadOnly {
				metadata["access"] = "ro"
			}
		}
		if verifyMediaPath(m.path, m) != nil {
			continue
		}
		arts = append(arts, Artifact{Label: "privileged_removable_mount", Path: m.path, Metadata: metadata})
	}
	return success(fmt.Sprintf("Discovered %d privileged removable mounts.", len(arts)), nil, arts), nil
}
