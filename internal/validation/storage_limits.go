package validation

import (
	"fmt"
	"math"
	"os"
	"path/filepath"
	"strconv"
	"syscall"

	"bkx/internal/berror"
)

// FAT supports at most 2^32-1 bytes in one directory entry. Other filesystem
// types are not proof of a particular file limit (mounts, quotas, FUSE and
// filesystem configurations differ). A nil limit explicitly means unknown.
const FATMaxFileBytes int64 = 1<<32 - 1

type FilesystemObservation struct {
	Type         string `json:"filesystem_type"`
	FreeBytes    int64  `json:"free_bytes"`
	MaxFileBytes *int64 `json:"max_file_bytes,omitempty"`
	ReadOnly     bool   `json:"read_only"`
	// FAT cannot store independent POSIX permissions/ownership. All other
	// types still require actual metadata operations and readback.
	POSIXMetadataUnavailable bool `json:"posix_metadata_unavailable"`
}

func filesystemObservation(stat syscall.Statfs_t) (FilesystemObservation, error) {
	block := int64(stat.Frsize)
	if block <= 0 {
		block = int64(stat.Bsize)
	}
	if block <= 0 {
		return FilesystemObservation{}, fmt.Errorf("invalid filesystem allocation unit")
	}
	free := int64(math.MaxInt64)
	if uint64(stat.Bavail) <= uint64(math.MaxInt64)/uint64(block) {
		free = int64(stat.Bavail) * block
	}
	result := FilesystemObservation{Type: "unknown", FreeBytes: free, ReadOnly: stat.Flags&1 != 0}
	switch uint64(stat.Type) & 0xffffffff {
	case 0x4d44: // MSDOS_SUPER_MAGIC includes FAT12/16/32.
		limit := FATMaxFileBytes
		result.Type, result.MaxFileBytes, result.POSIXMetadataUnavailable = "fat", &limit, true
	case 0x2011bab0:
		result.Type, result.POSIXMetadataUnavailable = "exfat", true
	case 0xef53:
		result.Type = "ext"
	case 0xf2f52010:
		result.Type = "f2fs"
	case 0x65735546:
		result.Type = "fuse"
	case 0x794c7630:
		result.Type = "overlay"
	case 0x01021994:
		result.Type = "tmpfs"
	case 0x5346544e:
		result.Type = "ntfs"
	case 0x6969:
		result.Type = "nfs"
	case 0x9123683e:
		result.Type = "btrfs"
	case 0x58465342:
		result.Type = "xfs"
	}
	return result, nil
}

// ObserveFilesystem uses the actual route's namespace. Missing output paths
// are evaluated on their nearest existing directory, never by file extension.
// Permission failures and non-directory ancestors are not silently skipped.
func ObserveFilesystem(path string) (FilesystemObservation, error) {
	if IsRemoteLocation(path) || IsContentURI(path) {
		return FilesystemObservation{}, berror.Validation("Filesystem capabilities are unknown for this transport", nil)
	}
	clean, err := AbsoluteLocalPath(path)
	if err != nil {
		return FilesystemObservation{}, err
	}
	current := clean
	for {
		info, e := os.Stat(current)
		if e == nil {
			if current != clean && !info.IsDir() {
				return FilesystemObservation{}, berror.Validation("Destination ancestor is not a directory", map[string]any{"path": current})
			}
			var stat syscall.Statfs_t
			if e := syscall.Statfs(current, &stat); e != nil {
				return FilesystemObservation{}, berror.WrapExternal("observing filesystem capabilities", current, "go-os", e)
			}
			return filesystemObservation(stat)
		}
		if !os.IsNotExist(e) {
			return FilesystemObservation{}, berror.WrapExternal("observing destination ancestor", current, "go-os", e)
		}
		// Do not fall back to the parent of a dangling symlink.
		if _, linkErr := os.Lstat(current); linkErr == nil || !os.IsNotExist(linkErr) {
			return FilesystemObservation{}, berror.WrapExternal("observing destination ancestor", current, "go-os", e)
		}
		parent := filepath.Dir(current)
		if current == parent {
			return FilesystemObservation{}, berror.WrapExternal("observing filesystem capabilities", current, "go-os", e)
		}
		current = parent
	}
}

// Descriptor-bound discovery for privileged mount browsing avoids following a
// second path after a mount has been verified by the root engine.
func ObserveFilesystemFD(fd int) (FilesystemObservation, error) {
	var stat syscall.Statfs_t
	if err := syscall.Fstatfs(fd, &stat); err != nil {
		return FilesystemObservation{}, err
	}
	return filesystemObservation(stat)
}

func (f FilesystemObservation) Metadata() map[string]string {
	m := map[string]string{"filesystem_type": f.Type, "free_bytes": strconv.FormatInt(f.FreeBytes, 10), "read_only_mount": strconv.FormatBool(f.ReadOnly), "max_file_bytes_state": "unknown", "preserve_posix_metadata": "unknown"}
	if f.MaxFileBytes != nil {
		m["max_file_bytes_state"] = "observed_limit"
		m["max_file_bytes"] = strconv.FormatInt(*f.MaxFileBytes, 10)
	}
	if f.POSIXMetadataUnavailable {
		m["preserve_posix_metadata"] = "unavailable"
	}
	return m
}

func (f FilesystemObservation) CheckFileSize(path string, size int64) error {
	if f.ReadOnly {
		return berror.Validation("Destination filesystem is read-only", map[string]any{"path": path})
	}
	if size < 0 {
		return berror.Validation("Invalid destination file size", map[string]any{"path": path, "size_bytes": size})
	}
	if f.MaxFileBytes != nil && size > *f.MaxFileBytes {
		return berror.Validation("File exceeds destination filesystem size limit; choose another filesystem or a split archive", map[string]any{"path": path, "size_bytes": size, "max_file_bytes": *f.MaxFileBytes, "filesystem_type": f.Type})
	}
	return nil
}

func (f FilesystemObservation) CheckCapacity(path string, estimated int64) error {
	if err := f.CheckFileSize(path, 0); err != nil {
		return err
	}
	if estimated < 0 || estimated > math.MaxInt64-writeHeadroomBytes {
		return berror.Validation("Storage estimate exceeds supported byte range", map[string]any{"path": path, "estimated_bytes": estimated})
	}
	if estimated == 0 {
		return nil
	}
	required := estimated + writeHeadroomBytes
	if f.FreeBytes < required {
		return berror.Validation("Insufficient free space for local BKX output", map[string]any{"path": path, "required_bytes": required, "available_bytes": f.FreeBytes})
	}
	return nil
}

// ResolveArchiveSplit always enforces a confirmed file-size limit, including
// compression expansion that cannot be predicted in advance. FUSE is not
// identified as FAT: a conservative portable part size is a separate policy.
// No arbitrary size ceiling is applied to other native filesystems.
func (f FilesystemObservation) ResolveArchiveSplit(requested *int64) (*int64, []string, error) {
	if _, err := ValidateSplitSize(requested); err != nil {
		return nil, nil, err
	}
	if f.ReadOnly {
		return nil, nil, berror.Validation("Destination filesystem is read-only", nil)
	}
	limit := f.MaxFileBytes
	reason := "Destination filesystem file-size limit"
	if limit == nil && f.Type == "fuse" {
		portable := FATMaxFileBytes
		limit = &portable
		reason = "FUSE backing filesystem limit is unknown; using portable archive part sizing"
	}
	if limit == nil || (requested != nil && *requested <= *limit) {
		return requested, nil, nil
	}
	if *limit < MinSplitSizeBytes {
		return nil, nil, berror.Validation("Destination file limit is too small for supported archive parts", nil)
	}
	effective := *limit
	return &effective, []string{fmt.Sprintf("%s: archive parts limited to %d bytes; all parts are required for restore.", reason, effective)}, nil
}

func CheckDestinationFileSize(path string, size int64) error {
	if _, err := RequireSafeLocalWriteDestination(path); err != nil {
		return err
	}
	f, err := ObserveFilesystem(path)
	if err != nil {
		return err
	}
	return f.CheckFileSize(path, size)
}
