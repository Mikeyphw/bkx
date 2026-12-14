package archiveio

import (
	"archive/tar"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"time"

	"bkx/internal/berror"
	"bkx/internal/models"
	"bkx/internal/storageguard"
	"bkx/internal/validation"
)

type RestoreFileInfo struct {
	ArchivePath string `json:"archive_path"`
	DiskPath    string `json:"disk_path"`
	Size        int64  `json:"size"`
	MtimeNS     int64  `json:"mtime_ns"`
	IsPartial   bool   `json:"is_partial"`
}

type RestorePreviewResult struct {
	Success       bool              `json:"success"`
	ArchivePath   string            `json:"archive_path"`
	TotalFiles    int               `json:"total_files"`
	TotalSize     int64             `json:"total_size"`
	Files         []RestoreFileInfo `json:"files"`
	ExistingFiles int               `json:"existing_files"`
	Warnings      []string          `json:"warnings"`
}

type RestoreResult struct {
	Success                bool     `json:"success"`
	DryRun                 bool     `json:"dry_run"`
	FilesRestored          int      `json:"files_restored"`
	BytesRestored          int64    `json:"bytes_restored"`
	ArchivePath            string   `json:"archive_path"`
	DestinationPath        string   `json:"destination_path"`
	RestoredPaths          []string `json:"restored_paths"`
	RestoredPathsTruncated bool     `json:"restored_paths_truncated"`
	VerificationPassed     *bool    `json:"verification_passed"`
	Warnings               []string `json:"warnings"`
	Errors                 []string `json:"errors"`
	DurationMS             int64    `json:"duration_ms"`
}

var restoreRename = func(from *storageguard.Directory, oldName string, to *storageguard.Directory, newName string) error {
	return to.RenameFromNoReplace(from, oldName, newName)
}

type restoreMember struct {
	RawName   string
	Name      string
	IsDir     bool
	Size      int64
	MtimeNS   int64
	EntryType string
	Mode      os.FileMode
}

func ParseRestoreSpecJSON(raw string) (models.RestoreSpec, error) {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal([]byte(raw), &fields); err != nil {
		return models.RestoreSpec{}, berror.Validation("Invalid RestoreSpec JSON", map[string]any{"reason": err.Error()})
	}
	for _, key := range []string{"archive", "destination", "paths", "overwrite", "verify", "dry_run", "fresh_dir", "confirm_overwrite"} {
		if _, ok := fields[key]; !ok {
			return models.RestoreSpec{}, berror.Validation("Invalid RestoreSpec JSON", map[string]any{"reason": "missing required field", "field": key})
		}
	}
	var spec models.RestoreSpec
	dec := json.NewDecoder(strings.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&spec); err != nil {
		return models.RestoreSpec{}, berror.Validation("Invalid RestoreSpec JSON", map[string]any{"reason": err.Error()})
	}
	var trailing any
	if err := dec.Decode(&trailing); !errors.Is(err, io.EOF) {
		return models.RestoreSpec{}, berror.Validation("Invalid RestoreSpec JSON", map[string]any{"reason": "trailing JSON data"})
	}
	return validation.ValidateRestoreSpec(spec)
}

func PreviewRestore(spec models.RestoreSpec) (RestorePreviewResult, error) {
	normalized, archive, destination, err := normalizeRestoreSpec(spec)
	if err != nil {
		return RestorePreviewResult{}, err
	}
	members, err := previewRestoreMembers(archive, normalized.Paths)
	if err != nil {
		return RestorePreviewResult{}, err
	}
	if err := ensureRestoreSelectorsFound(normalized.Paths, members); err != nil {
		return RestorePreviewResult{}, err
	}

	files := make([]RestoreFileInfo, 0, len(members))
	var totalSize int64
	existing := 0
	for _, member := range members {
		if len(files) > maxArchiveEntries {
			return RestorePreviewResult{}, berror.Validation("Restore selection has too many entries", map[string]any{"max_entries": maxArchiveEntries})
		}
		if !member.IsDir && totalSize > maxArchiveUncompressedBytes-member.Size {
			return RestorePreviewResult{}, berror.Validation("Restore selection exceeds safe extraction budget", map[string]any{"max_bytes": maxArchiveUncompressedBytes})
		}
		if member.IsDir {
			continue
		}
		target, err := restoreTarget(destination, member.Name)
		if err != nil {
			return RestorePreviewResult{}, err
		}
		if _, err := os.Lstat(target); err == nil {
			existing++
		} else if !os.IsNotExist(err) {
			return RestorePreviewResult{}, berror.WrapExternal("checking restore target", target, "go-os", err)
		}
		files = append(files, RestoreFileInfo{
			ArchivePath: member.Name,
			DiskPath:    target,
			Size:        member.Size,
			MtimeNS:     member.MtimeNS,
			IsPartial:   len(normalized.Paths) > 0,
		})
		totalSize += member.Size
	}
	warnings, err := preflightRestoreStorage(destination, members, validation.ObserveFilesystem)
	if err != nil {
		return RestorePreviewResult{}, err
	}
	if pathExists(destination) && normalized.ConfirmOverwrite {
		warnings = append(warnings, "Restore destination already exists and requires confirmation")
	}
	return RestorePreviewResult{
		Success: true, ArchivePath: archive, TotalFiles: len(files), TotalSize: totalSize,
		Files: files, ExistingFiles: existing, Warnings: warnings,
	}, nil
}

func ExtractRestore(spec models.RestoreSpec, progress func(string, int, int64)) (RestoreResult, error) {
	return ExtractRestoreWithCancellation(spec, progress, nil)
}
func ExtractRestoreWithCancellation(spec models.RestoreSpec, progress func(string, int, int64), cancelled func() bool) (RestoreResult, error) {
	started := time.Now()
	normalized, archive, destination, err := normalizeRestoreSpec(spec)
	if err != nil {
		return RestoreResult{}, err
	}
	if pathExists(destination) && normalized.ConfirmOverwrite {
		return RestoreResult{}, berror.Validation(
			"Restore destination already exists and requires explicit confirmation",
			map[string]any{"destination": destination, "confirm_overwrite": true},
		)
	}

	// Bind the selected archive and destination before preview/extraction.
	parts, err := multipartPartPaths(archive)
	if err != nil {
		return RestoreResult{}, err
	}
	sources, err := storageguard.BindSources(parts)
	if err != nil {
		return RestoreResult{}, err
	}
	defer sources.Close()
	parent, err := restoreStageParent(destination)
	if err != nil {
		return RestoreResult{}, err
	}
	var destinationGuard *storageguard.Directory
	if info, e := os.Lstat(destination); e == nil && info.IsDir() {
		destinationGuard, err = storageguard.Open(destination)
		if err != nil {
			return RestoreResult{}, err
		}
		defer destinationGuard.Close()
	}
	anchor, err := storageguard.OpenAncestor(parent)
	if err != nil {
		return RestoreResult{}, err
	}
	defer anchor.Close()
	// Same-device bind mounts still have distinct mount IDs. Stage on the
	// destination itself when the destination is a mount boundary.
	if destinationGuard != nil && anchor.ContainsSameMount(destinationGuard) != nil {
		if err = destinationGuard.Check(); err != nil {
			return RestoreResult{}, err
		}
		if err = anchor.Check(); err != nil {
			return RestoreResult{}, err
		}
		parent = destination
		anchor, err = storageguard.Open(parent)
		if err != nil {
			return RestoreResult{}, err
		}
		defer anchor.Close()
	}

	previewSpec := normalized
	previewSpec.FreshDir = false
	preview, err := PreviewRestore(previewSpec)
	if err != nil {
		return RestoreResult{}, err
	}
	if err := validation.EnsureCapacityForWriteDestination(destination, preview.TotalSize); err != nil {
		return RestoreResult{}, err
	}
	if overlap, err := validation.PathsOverlap(destination, archive); err == nil && overlap {
		return RestoreResult{}, berror.Validation("Restore destination must not contain or overwrite the source archive", map[string]any{"archive": archive, "destination": destination})
	} else if err != nil {
		return RestoreResult{}, err
	}
	if normalized.DryRun {
		warnings := append([]string{"Dry run - files not extracted"}, preview.Warnings...)
		return RestoreResult{
			Success: true, DryRun: true, FilesRestored: preview.TotalFiles, BytesRestored: preview.TotalSize,
			ArchivePath: archive, DestinationPath: destination, RestoredPaths: []string{},
			Warnings: warnings, Errors: []string{}, DurationMS: time.Since(started).Milliseconds(),
		}, nil
	}

	if cancelled != nil && cancelled() {
		return RestoreResult{}, ErrPublicationCancelled
	}
	var verificationPassed *bool
	warnings := append([]string{}, preview.Warnings...)
	if normalized.Verify {
		if progress != nil {
			progress("verifying", 0, 0)
		}
		result, err := Verify(archive, []string{"sha256"})
		if err != nil {
			return RestoreResult{}, err
		}
		warnings = append(warnings, result.Warnings...)
		if !result.Success {
			return RestoreResult{}, berror.External(
				"Archive verification failed: "+archive,
				map[string]any{"failures": result.FailedEntries, "errors": result.Errors},
			)
		}
		yes := true
		verificationPassed = &yes
	}

	members, err := safeRestoreMembers(archive, normalized.Paths)
	if err != nil {
		return RestoreResult{}, err
	}
	if err := ensureRestoreSelectorsFound(normalized.Paths, members); err != nil {
		return RestoreResult{}, err
	}
	if _, err := preflightRestoreStorage(destination, members, validation.ObserveFilesystem); err != nil {
		return RestoreResult{}, err
	}
	stageParent, err := anchor.CreateDirectory(parent)
	if err != nil {
		return RestoreResult{}, err
	}
	defer stageParent.Close()
	journalPath := filepath.Join(stageParent.FDPath(), "."+filepath.Base(destination)+".bkx-restore-journal.json")
	if _, e := os.Lstat(journalPath); e == nil {
		return RestoreResult{}, fmt.Errorf("restore recovery journal already exists: %s", filepath.Join(parent, filepath.Base(journalPath)))
	} else if !os.IsNotExist(e) {
		return RestoreResult{}, e
	}
	stage, err := os.MkdirTemp(stageParent.FDPath(), "."+filepath.Base(destination)+".bkx-restore.")
	if err != nil {
		return RestoreResult{}, err
	}
	published := false
	defer func() {
		if !published && stageParent.Check() == nil {
			if _, e := os.Lstat(journalPath); os.IsNotExist(e) {
				_ = os.RemoveAll(stage)
			}
		}
	}()

	restoredRel, bytesDone, err := extractMembersToStage(archive, stage, members, progress, cancelled)
	if err != nil {
		return RestoreResult{}, err
	}
	if len(restoredRel) != len(members) {
		return RestoreResult{}, berror.Validation("Archive member selection changed during extraction", nil)
	}
	if err := sources.Check(); err != nil {
		return RestoreResult{}, err
	}
	finalPaths, publishWarnings, err := publishStagedRestore(stage, destination, restoredRel, normalized.Overwrite, members, stageParent, destinationGuard, cancelled)
	if err != nil {
		return RestoreResult{}, err
	}
	warnings = append(warnings, publishWarnings...)
	published = true
	boundedPaths, truncated := boundRestorePaths(finalPaths)
	return RestoreResult{
		Success: true, DryRun: false, FilesRestored: len(restoredRel), BytesRestored: bytesDone,
		ArchivePath: archive, DestinationPath: destination, RestoredPaths: boundedPaths, RestoredPathsTruncated: truncated,
		VerificationPassed: verificationPassed, Warnings: warnings, Errors: []string{},
		DurationMS: time.Since(started).Milliseconds(),
	}, nil
}

func normalizeRestoreSpec(spec models.RestoreSpec) (models.RestoreSpec, string, string, error) {
	spec, err := validation.ValidateRestoreSpec(spec)
	if err != nil {
		return models.RestoreSpec{}, "", "", err
	}
	archive, err := canonicalArchive(spec.Archive)
	if err != nil {
		return models.RestoreSpec{}, "", "", err
	}
	var destination string
	if spec.Destination != nil {
		base, err := validation.AbsoluteLocalPath(*spec.Destination)
		if err != nil {
			return models.RestoreSpec{}, "", "", err
		}
		if spec.FreshDir {
			destination = filepath.Join(base, freshRestoreLeaf(archive))
		} else {
			destination = base
		}
	} else if spec.FreshDir {
		leaf := freshRestoreLeaf(archive)
		destination, err = validation.AbsoluteLocalPath(leaf)
		if err != nil {
			return models.RestoreSpec{}, "", "", err
		}
	} else {
		destination, err = os.Getwd()
		if err != nil {
			return models.RestoreSpec{}, "", "", berror.WrapExternal("resolving restore destination", "", "go-os", err)
		}
		destination = filepath.Clean(destination)
	}
	spec.Archive = archive
	spec.Destination = &destination
	return spec, archive, destination, nil
}

func archiveStem(path string) string {
	base := filepath.Base(path)
	ext := filepath.Ext(base)
	if ext != "" {
		base = strings.TrimSuffix(base, ext)
	}
	return base
}

func freshRestoreLeaf(archive string) string {
	stem := archiveStem(archive)
	stem = strings.Trim(stem, " .")
	if stem == "" {
		stem = "archive"
	}
	return fmt.Sprintf("restored_%s_%d", stem, time.Now().UnixNano())
}

func previewRestoreMembers(archive string, selectors []string) ([]restoreMember, error) {
	entries, _, err := readEntries(archive, false)
	if err != nil {
		return nil, err
	}
	out := make([]restoreMember, 0, len(entries))
	for _, entry := range entries {
		normalized, err := validation.NormalizeArchiveMember(entry.Path)
		if err != nil {
			return nil, err
		}
		if entry.IsDir {
			normalized = strings.TrimSuffix(normalized, "/") + "/"
		}
		member := restoreMember{
			RawName: entry.Path, Name: normalized, IsDir: entry.IsDir, Size: entry.Size,
			MtimeNS: entry.MtimeNS, EntryType: entry.EntryType,
		}
		if restoreMemberSelected(member.Name, selectors) {
			out = append(out, member)
		}
	}
	return out, nil
}

func safeRestoreMembers(archive string, selectors []string) ([]restoreMember, error) {
	format, err := detectFormat(archive)
	if err != nil {
		return nil, err
	}
	if format == "zip" {
		zr, err := openZipArchive(archive)
		if err != nil {
			return nil, berror.WrapExternal("reading zip archive", archive, "go-stdlib", err)
		}
		defer zr.Close()
		out := make([]restoreMember, 0, len(zr.File))
		for _, file := range zr.File {
			normalized, err := validation.NormalizeArchiveMember(file.Name)
			if err != nil {
				return nil, err
			}
			info := file.FileInfo()
			mode := info.Mode()
			if mode&os.ModeSymlink != 0 {
				return nil, berror.Validation("Archive symlink members are unsafe for restore", map[string]any{"member": file.Name})
			}
			isDir := info.IsDir()
			if !isDir && !mode.IsRegular() && mode.Type() != 0 {
				return nil, berror.Validation("Unsupported ZIP member type", map[string]any{"member": file.Name, "mode": mode.String()})
			}
			if isDir {
				normalized = strings.TrimSuffix(normalized, "/") + "/"
			}
			if file.UncompressedSize64 > uint64(maxArchiveUncompressedBytes) {
				return nil, berror.Validation("ZIP member exceeds safe extraction budget", nil)
			}
			member := restoreMember{Mode: mode.Perm(), RawName: file.Name, Name: normalized, IsDir: isDir, Size: int64(file.UncompressedSize64), MtimeNS: zipMtimeNS(file), EntryType: map[bool]string{true: "directory", false: "file"}[isDir]}
			if restoreMemberSelected(member.Name, selectors) {
				out = append(out, member)
			}
		}
		return out, nil
	}

	rc, _, err := openTarStream(archive)
	if err != nil {
		return nil, err
	}
	defer rc.Close()
	tr := tar.NewReader(rc)
	out := []restoreMember{}
	for {
		hdr, err := tr.Next()
		if errors.Is(err, io.EOF) {
			if _, err := io.Copy(io.Discard, rc); err != nil {
				return nil, berror.WrapExternal("finishing compressed tar archive", archive, "go-codec", err)
			}
			break
		}
		if err != nil {
			return nil, berror.WrapExternal("reading tar archive", archive, "go-stdlib", err)
		}
		normalized, err := validation.NormalizeArchiveMember(hdr.Name)
		if err != nil {
			return nil, err
		}
		member := restoreMember{Mode: hdr.FileInfo().Mode().Perm(), RawName: hdr.Name, Name: normalized, Size: hdr.Size, MtimeNS: hdr.ModTime.UnixNano()}
		switch hdr.Typeflag {
		case tar.TypeDir:
			member.IsDir, member.Size, member.EntryType = true, 0, "directory"
			member.Name = strings.TrimSuffix(normalized, "/") + "/"
		case tar.TypeReg, tar.TypeRegA:
			member.EntryType = "file"
		case tar.TypeSymlink, tar.TypeLink:
			return nil, berror.Validation("Archive link members are unsafe for restore", map[string]any{"member": hdr.Name})
		default:
			return nil, berror.Validation("Unsupported TAR member type", map[string]any{"member": hdr.Name, "type": hdr.Typeflag})
		}
		if restoreMemberSelected(member.Name, selectors) {
			out = append(out, member)
		}
	}
	return out, nil
}

func restoreMemberSelected(member string, selectors []string) bool {
	if len(selectors) == 0 {
		return true
	}
	candidate := strings.TrimSuffix(member, "/")
	for _, selector := range selectors {
		requested := strings.TrimSuffix(selector, "/")
		if candidate == requested || strings.HasPrefix(candidate, requested+"/") {
			return true
		}
	}
	return false
}

func ensureRestoreSelectorsFound(selectors []string, members []restoreMember) error {
	missing := []string{}
	for _, selector := range selectors {
		requested := strings.TrimSuffix(selector, "/")
		found := false
		for _, member := range members {
			candidate := strings.TrimSuffix(member.Name, "/")
			if candidate == requested || strings.HasPrefix(candidate, requested+"/") {
				found = true
				break
			}
		}
		if !found {
			missing = append(missing, requested)
		}
	}
	if len(missing) != 0 {
		return berror.NotFound("Requested restore paths were not found in archive", map[string]any{"missing_paths": missing})
	}
	return nil
}

func extractMembersToStage(archive, stage string, members []restoreMember, progress func(string, int, int64), cancelled func() bool) ([]string, int64, error) {
	format, err := detectFormat(archive)
	if err != nil {
		return nil, 0, err
	}
	wanted := map[string]restoreMember{}
	for _, member := range members {
		wanted[member.RawName] = member
	}
	restored := []string{}
	filesDone := 0
	var bytesDone int64

	writePayload := func(member restoreMember, src io.Reader) error {
		if cancelled != nil && cancelled() {
			return ErrPublicationCancelled
		}
		target, err := restoreTarget(stage, member.Name)
		if err != nil {
			return err
		}
		if err := ensureNoExistingSymlinkPath(stage, target); err != nil {
			return err
		}
		if member.IsDir {
			if err := os.MkdirAll(target, 0o755); err != nil {
				return err
			}
			restored = append(restored, strings.TrimSuffix(member.Name, "/")+"/")
			return nil
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			return berror.WrapExternal("creating staged restore directory", filepath.Dir(target), "go-os", err)
		}
		f, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o666)
		if err != nil {
			return berror.WrapExternal("creating staged restore file", target, "go-os", err)
		}
		hash := sha256.New()
		n, copyErr := io.CopyBuffer(cancellationWriter{io.MultiWriter(f, hash), cancelled}, io.LimitReader(src, member.Size+1), make([]byte, 1024*1024))
		if copyErr == nil && n != member.Size {
			copyErr = fmt.Errorf("archive member size changed: expected %d, read %d", member.Size, n)
		}
		syncErr := f.Sync()
		closeErr := f.Close()
		if errors.Is(copyErr, ErrPublicationCancelled) {
			return ErrPublicationCancelled
		}
		if copyErr != nil {
			return berror.WrapExternal("extracting archive member", member.Name, "go-stdlib", copyErr)
		}
		if syncErr != nil {
			return berror.WrapExternal("syncing staged restore file", target, "go-os", syncErr)
		}
		if closeErr != nil {
			return berror.WrapExternal("closing staged restore file", target, "go-os", closeErr)
		}
		// Verify the complete staged bytes before metadata can restrict read access.
		digest, err := sha256File(target)
		if err != nil {
			return err
		}
		if digest != hex.EncodeToString(hash.Sum(nil)) {
			return fmt.Errorf("restore staging readback mismatch: %s", member.Name)
		}
		restored = append(restored, member.Name)
		filesDone++
		bytesDone += member.Size
		if progress != nil {
			progress("extracting", filesDone, bytesDone)
		}
		return nil
	}

	if format == "zip" {
		zr, err := openZipArchive(archive)
		if err != nil {
			return nil, 0, berror.WrapExternal("reading zip archive", archive, "go-stdlib", err)
		}
		defer zr.Close()
		for _, file := range zr.File {
			member, ok := wanted[file.Name]
			if !ok {
				continue
			}
			if member.IsDir {
				if err := writePayload(member, strings.NewReader("")); err != nil {
					return nil, 0, err
				}
				continue
			}
			rc, err := openZipPayload(file)
			if err != nil {
				return nil, 0, err
			}
			err = writePayload(member, rc)
			closeErr := rc.Close()
			if err != nil {
				return nil, 0, err
			}
			if closeErr != nil {
				return nil, 0, berror.WrapExternal("closing zip member", member.Name, "go-stdlib", closeErr)
			}
		}
		return restored, bytesDone, nil
	}

	rc, _, err := openTarStream(archive)
	if err != nil {
		return nil, 0, err
	}
	defer rc.Close()
	tr := tar.NewReader(rc)
	for {
		hdr, err := tr.Next()
		if errors.Is(err, io.EOF) {
			if _, err := io.Copy(io.Discard, rc); err != nil {
				return nil, 0, berror.WrapExternal("finishing compressed tar archive", archive, "go-codec", err)
			}
			break
		}
		if err != nil {
			return nil, 0, berror.WrapExternal("reading tar archive", archive, "go-stdlib", err)
		}
		member, ok := wanted[hdr.Name]
		if !ok {
			continue
		}
		if err := writePayload(member, tr); err != nil {
			return nil, 0, err
		}
	}
	return restored, bytesDone, nil
}

func publishStagedRestore(stage, destination string, restored []string, overwrite bool, members []restoreMember, stageParent, destinationGuard *storageguard.Directory, cancelled func() bool) (paths []string, warnings []string, retErr error) {
	check := func() error {
		if err := stageParent.Check(); err != nil {
			return err
		}
		if destinationGuard != nil {
			return destinationGuard.Check()
		}
		return nil
	}
	if cancelled != nil && cancelled() {
		return nil, nil, ErrPublicationCancelled
	}
	if err := check(); err != nil {
		return nil, nil, err
	}
	if err := ensureNoSymlinkDestinationRoot(destination); err != nil {
		return nil, nil, err
	}
	if destinationGuard == nil {
		if pathExists(destination) {
			return nil, nil, fmt.Errorf("restore destination appeared after preflight")
		}
		stageGuard, err := stageParent.OpenDirectory(filepath.Join(stageParent.Path(), filepath.Base(stage)))
		if err != nil {
			return nil, nil, err
		}
		defer stageGuard.Close()
		stageInfo, err := os.Stat(stageGuard.FDPath())
		if err != nil {
			return nil, nil, err
		}
		metadataWarnings := restoreMetadata(stage, members, nil)
		if err = stageGuard.Check(); err != nil {
			return nil, nil, err
		}
		if cancelled != nil && cancelled() {
			return nil, nil, ErrPublicationCancelled
		}
		if err := stageParent.RenameNoReplace(filepath.Base(stage), filepath.Base(destination)); err != nil {
			return nil, nil, berror.WrapExternal("publishing staged restore", destination, "go-os", err)
		}
		if err := stageParent.Sync(); err != nil {
			return nil, nil, err
		}
		out := make([]string, 0, len(restored))
		for _, rel := range restored {
			target, err := restoreTarget(destination, rel)
			if err != nil {
				return nil, nil, err
			}
			out = append(out, target)
		}
		if err := stageParent.Check(); err != nil {
			return nil, nil, err
		}
		finalGuard, err := stageParent.OpenDirectory(destination)
		if err != nil {
			return nil, nil, err
		}
		defer finalGuard.Close()
		finalInfo, err := os.Stat(finalGuard.FDPath())
		if err != nil || !os.SameFile(finalInfo, stageInfo) {
			return nil, nil, storageguard.ErrChanged
		}
		if err = finalGuard.Check(); err != nil {
			return nil, nil, err
		}
		return out, metadataWarnings, nil
	}
	st, err := os.Lstat(destination)
	if err != nil {
		return nil, nil, berror.WrapExternal("checking restore destination", destination, "go-os", err)
	}
	if st.Mode()&os.ModeSymlink != 0 || !st.IsDir() {
		return nil, nil, berror.Validation("Restore destination must be a real directory when it already exists", map[string]any{"destination": destination})
	}

	dirs, files, err := stagedTree(stage)
	if err != nil {
		return nil, nil, err
	}
	// Preflight every target before mutation. This prevents a late collision or
	// symlink from producing a partially published restore.
	for _, rel := range append(append([]string{}, dirs...), files...) {
		target, err := restoreTarget(destination, rel)
		if err != nil {
			return nil, nil, err
		}
		if err := ensureNoExistingSymlinkPath(destination, target); err != nil {
			return nil, nil, err
		}
	}
	if !overwrite {
		for _, rel := range files {
			target, _ := restoreTarget(destination, rel)
			if pathExists(target) {
				return nil, nil, berror.Validation("Restore target already exists and overwrite is disabled", map[string]any{"path": target})
			}
		}
	}

	rollback, err := os.MkdirTemp(stageParent.FDPath(), "."+filepath.Base(destination)+".bkx-rollback.")
	if err != nil {
		return nil, nil, err
	}
	stageGuard, err := stageParent.OpenDirectory(filepath.Join(stageParent.Path(), filepath.Base(stage)))
	if err != nil {
		return nil, nil, err
	}
	defer stageGuard.Close()
	rollbackGuard, err := stageParent.OpenDirectory(filepath.Join(stageParent.Path(), filepath.Base(rollback)))
	if err != nil {
		return nil, nil, err
	}
	defer rollbackGuard.Close()
	journal, err := createRestoreJournal(destination, stage, rollback, restored, stageParent)
	if err != nil {
		return nil, nil, err
	}
	createdFiles := []string{}
	createdFileIdentities := map[string]os.FileInfo{}
	replaced := map[string]string{}
	replacementIdentities := map[string]os.FileInfo{}
	publishedIdentities := map[string]os.FileInfo{}
	createdDirs := []string{}
	createdDirIdentities := map[string]os.FileInfo{}
	root := destinationGuard.FDPath()
	// Translate only known transaction paths, then open their parent from its
	// bound root. A nested mount or substituted parent is never used for rename.
	boundParent := func(path string, create bool) (*storageguard.Directory, string, error) {
		for _, item := range []struct {
			prefix string
			guard  *storageguard.Directory
		}{{stage, stageGuard}, {rollback, rollbackGuard}, {root, destinationGuard}} {
			rel, e := filepath.Rel(item.prefix, path)
			if e != nil || rel == "." || rel == ".." || strings.HasPrefix(rel, "../") {
				continue
			}
			parent := filepath.Join(item.guard.Path(), filepath.Dir(rel))
			var dir *storageguard.Directory
			if create {
				dir, e = item.guard.CreateDirectory(parent)
			} else {
				dir, e = item.guard.OpenDirectory(parent)
			}
			return dir, filepath.Base(rel), e
		}
		return nil, "", storageguard.ErrChanged
	}
	boundRename := func(from, to string) error {
		old, oldName, e := boundParent(from, false)
		if e != nil {
			return e
		}
		defer old.Close()
		newDir, newName, e := boundParent(to, false)
		if e != nil {
			return e
		}
		defer newDir.Close()
		return restoreRename(old, oldName, newDir, newName)
	}
	boundRemove := func(path string, expected os.FileInfo) error {
		parent, name, e := boundParent(path, false)
		if e != nil {
			return e
		}
		defer parent.Close()
		p := filepath.Join(parent.FDPath(), name)
		now, e := os.Lstat(p)
		if e != nil || expected == nil || !os.SameFile(now, expected) {
			return storageguard.ErrChanged
		}
		if e = parent.Check(); e != nil {
			return e
		}
		if e = os.Remove(p); e != nil {
			return e
		}
		return parent.Sync()
	}
	boundSync := func(path string) error {
		parent, _, e := boundParent(path, false)
		if e != nil {
			return e
		}
		defer parent.Close()
		return parent.Sync()
	}
	boundStat := func(path string) (os.FileInfo, error) {
		parent, name, e := boundParent(path, false)
		if e != nil {
			return nil, e
		}
		defer parent.Close()
		return os.Lstat(filepath.Join(parent.FDPath(), name))
	}

	// Validate the actual lexical path and nearest existing ancestor before
	// touching the pinned root. Nested mounts are not part of this transaction.
	checkTarget := func(rel string) error {
		if err := check(); err != nil {
			return err
		}
		target, err := restoreTarget(destination, rel)
		if err != nil {
			return err
		}
		if err = ensureNoExistingSymlinkPath(destination, target); err != nil {
			return err
		}
		parent, err := storageguard.OpenAncestor(filepath.Dir(target))
		if err != nil {
			return err
		}
		defer parent.Close()
		return destinationGuard.ContainsSameMount(parent)
	}

	rollbackNeeded := true
	// Do not destroy recovery material when rollback cannot be established.
	// The original volume may be detached or the selected path may now refer
	// to another volume. All mutation below is within the held root paths.
	defer func() {
		if !rollbackNeeded {
			return
		}
		rolledBack := false
		defer func() {
			if !rolledBack && retErr != nil {
				retErr = fmt.Errorf("%w: %s (%w)", ErrPublicationPending, filepath.Join(stageParent.Path(), filepath.Base(journal)), retErr)
			}
		}()
		if check() != nil {
			return
		}
		for i := len(createdFiles) - 1; i >= 0; i-- {
			p := createdFiles[i]
			rel, e := filepath.Rel(root, p)
			if e != nil || checkTarget(rel) != nil {
				return
			}
			if boundRemove(p, createdFileIdentities[p]) != nil {
				return
			}
		}
		keys := make([]string, 0, len(replaced))
		for p := range replaced {
			keys = append(keys, p)
		}
		sort.Sort(sort.Reverse(sort.StringSlice(keys)))
		for _, target := range keys {
			if check() != nil {
				return
			}
			rel, e := filepath.Rel(root, target)
			if e != nil || checkTarget(rel) != nil {
				return
			}
			backup := replaced[target]
			old, e := boundStat(backup)
			if e != nil || !os.SameFile(old, replacementIdentities[target]) {
				return
			}
			if now, e := boundStat(target); e == nil {
				ours := publishedIdentities[target]
				if ours == nil || !os.SameFile(now, ours) || boundRemove(target, ours) != nil {
					return
				}
			} else if !os.IsNotExist(e) {
				return
			}
			if e = boundRename(backup, target); e != nil {
				return
			}
		}
		for i := len(createdDirs) - 1; i >= 0; i-- {
			p := createdDirs[i]
			rel, e := filepath.Rel(root, p)
			if e != nil || checkTarget(rel) != nil {
				return
			}
			if boundRemove(p, createdDirIdentities[p]) != nil {
				return
			}
		}
		if check() != nil || destinationGuard.Sync() != nil || stageParent.Sync() != nil {
			return
		}
		if os.RemoveAll(rollback) != nil {
			return
		}
		if os.Remove(journal) != nil {
			return
		}
		if stageParent.Sync() == nil {
			rolledBack = true
		}
	}()

	sort.SliceStable(dirs, func(i, j int) bool {
		return len(strings.Split(filepath.Clean(dirs[i]), string(os.PathSeparator))) < len(strings.Split(filepath.Clean(dirs[j]), string(os.PathSeparator)))
	})
	for _, rel := range dirs {
		if cancelled != nil && cancelled() {
			return nil, nil, ErrPublicationCancelled
		}
		if err := checkTarget(rel); err != nil {
			return nil, nil, err
		}
		target, _ := restoreTarget(root, rel)
		parent, name, err := boundParent(target, false)
		if err != nil {
			return nil, nil, err
		}
		p := filepath.Join(parent.FDPath(), name)
		info, err := os.Lstat(p)
		if os.IsNotExist(err) {
			if err = os.Mkdir(p, 0755); err == nil {
				createdDirs = append(createdDirs, target)
				info, err = os.Lstat(p)
				if err == nil {
					createdDirIdentities[target] = info
					err = parent.Sync()
				}
			}
		}
		parent.Close()
		if err != nil {
			return nil, nil, err
		}
		if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return nil, nil, storageguard.ErrChanged
		}
	}
	sort.Strings(files)
	fileMembers := []restoreMember{}
	dirMembers := []restoreMember{}
	for _, m := range members {
		if m.IsDir {
			dirMembers = append(dirMembers, m)
		} else {
			fileMembers = append(fileMembers, m)
		}
	}
	metadataWarnings := restoreMetadata(stage, fileMembers, nil)
	finalPaths := make([]string, 0, len(restored))
	for _, rel := range files {
		if cancelled != nil && cancelled() {
			return nil, nil, ErrPublicationCancelled
		}
		source, _ := restoreTarget(stage, rel)
		if err := checkTarget(rel); err != nil {
			return nil, nil, err
		}
		target, _ := restoreTarget(root, rel)
		prior, statErr := boundStat(target)
		existed := statErr == nil
		if statErr != nil && !os.IsNotExist(statErr) {
			return nil, nil, statErr
		}
		if existed && (!overwrite || !prior.Mode().IsRegular()) {
			return nil, nil, fmt.Errorf("restore target changed or overwrite is disabled")
		}
		if existed {
			backup, _ := restoreTarget(rollback, rel)
			backupParent, _, err := boundParent(backup, true)
			if err != nil {
				return nil, nil, err
			}
			backupParent.Close()
			replacementIdentities[target] = prior
			if err := boundRename(target, backup); err != nil {
				return nil, nil, berror.WrapExternal("backing up restore target", target, "go-os", err)
			}
			replaced[target] = backup
			if err := boundSync(backup); err != nil {
				return nil, nil, err
			}
			if err := boundSync(target); err != nil {
				return nil, nil, err
			}
		}
		if err := checkTarget(rel); err != nil {
			return nil, nil, err
		}
		stagedInfo, err := boundStat(source)
		if err != nil {
			return nil, nil, err
		}
		if err := boundRename(source, target); err != nil {
			return nil, nil, berror.WrapExternal("publishing restore target", target, "go-os", err)
		}
		if !existed {
			createdFiles = append(createdFiles, target)
			createdFileIdentities[target] = stagedInfo
		} else {
			publishedIdentities[target] = stagedInfo
		}
		if err := boundSync(target); err != nil {
			return nil, nil, err
		}
		if err := boundSync(source); err != nil {
			return nil, nil, err
		}
		if now, err := boundStat(target); err != nil || !os.SameFile(now, stagedInfo) || now.Size() != stagedInfo.Size() {
			return nil, nil, storageguard.ErrChanged
		}
	}
	for _, rel := range restored {
		target, err := restoreTarget(destination, rel)
		if err != nil {
			return nil, nil, err
		}
		finalPaths = append(finalPaths, target)
	}
	if cancelled != nil && cancelled() {
		return nil, nil, ErrPublicationCancelled
	}
	if err := check(); err != nil {
		return nil, nil, err
	}
	if err := destinationGuard.Sync(); err != nil {
		return nil, nil, err
	}
	if err := stageParent.Sync(); err != nil {
		return nil, nil, err
	}
	cleanupWarnings := metadataWarnings
	// Commit before destroying rollback material. Cleanup failures retain the
	// journal rather than authorizing an ambiguous retry.
	rollbackNeeded = false
	if err := os.RemoveAll(rollback); err != nil {
		return nil, nil, err
	}
	if err := os.Remove(journal); err != nil {
		return nil, nil, err
	}
	if err := stageParent.Sync(); err != nil {
		return nil, nil, err
	}
	if err := check(); err != nil {
		return nil, nil, err
	}
	lexicalDirs := map[string]os.FileInfo{}
	for path, info := range createdDirIdentities {
		rel, e := filepath.Rel(root, path)
		if e == nil {
			lexicalDirs[filepath.Join(destination, rel)] = info
		}
	}
	cleanupWarnings = append(cleanupWarnings, restoreMetadata(destination, dirMembers, lexicalDirs)...)
	if err := check(); err != nil {
		return nil, nil, err
	}
	_ = os.RemoveAll(stage)

	return finalPaths, cleanupWarnings, nil
}

func stagedTree(stage string) ([]string, []string, error) {
	dirs := []string{}
	files := []string{}
	err := filepath.WalkDir(stage, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if path == stage {
			return nil
		}
		rel, err := filepath.Rel(stage, path)
		if err != nil {
			return err
		}
		if d.Type()&os.ModeSymlink != 0 {
			return berror.Validation("Restore staging tree unexpectedly contains a symlink", map[string]any{"path": path})
		}
		if d.IsDir() {
			dirs = append(dirs, rel)
		} else if d.Type().IsRegular() {
			files = append(files, rel)
		} else {
			return berror.Validation("Restore staging tree unexpectedly contains a special file", map[string]any{"path": path})
		}
		return nil
	})
	if err != nil {
		return nil, nil, err
	}
	return dirs, files, nil
}

func restoreTarget(root, member string) (string, error) {
	normalized, err := validation.NormalizeArchiveMember(member)
	if err != nil {
		return "", err
	}
	normalized = strings.TrimSuffix(normalized, "/")
	base, err := filepath.Abs(root)
	if err != nil {
		return "", err
	}
	target := filepath.Join(base, filepath.FromSlash(normalized))
	rel, err := filepath.Rel(base, target)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(os.PathSeparator)) {
		return "", berror.Validation("Path escapes destination root", map[string]any{"root": base, "path": member})
	}
	return target, nil
}

func ensureNoExistingSymlinkPath(root, target string) error {
	base, err := filepath.Abs(root)
	if err != nil {
		return err
	}
	absolute, err := filepath.Abs(target)
	if err != nil {
		return err
	}
	rel, err := filepath.Rel(base, absolute)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(os.PathSeparator)) {
		return berror.Validation("Restore target escaped staging root", map[string]any{"root": base, "target": absolute})
	}
	current := base
	if st, err := os.Lstat(current); err == nil && st.Mode()&os.ModeSymlink != 0 {
		return berror.Validation("Restore refuses to write through an existing symlink", map[string]any{"path": current})
	}
	for _, part := range strings.Split(rel, string(os.PathSeparator)) {
		if part == "." || part == "" {
			continue
		}
		current = filepath.Join(current, part)
		if st, err := os.Lstat(current); err == nil {
			if st.Mode()&os.ModeSymlink != 0 {
				return berror.Validation("Restore refuses to write through an existing symlink", map[string]any{"path": current})
			}
		} else if !os.IsNotExist(err) {
			return berror.WrapExternal("checking restore path", current, "go-os", err)
		}
	}
	return nil
}

func ensureNoSymlinkDestinationRoot(destination string) error {
	absolute, err := filepath.Abs(destination)
	if err != nil {
		return err
	}
	volume := filepath.VolumeName(absolute)
	current := string(os.PathSeparator)
	rest := strings.TrimPrefix(absolute, volume)
	rest = strings.TrimPrefix(rest, string(os.PathSeparator))
	if volume != "" {
		current = volume + string(os.PathSeparator)
	}
	for _, part := range strings.Split(rest, string(os.PathSeparator)) {
		if part == "" {
			continue
		}
		current = filepath.Join(current, part)
		st, err := os.Lstat(current)
		if err == nil && st.Mode()&os.ModeSymlink != 0 {
			return berror.Validation("Restore refuses to write through a destination symlink", map[string]any{"path": current})
		}
		if err != nil && !os.IsNotExist(err) {
			return berror.WrapExternal("checking restore destination", current, "go-os", err)
		}
	}
	return nil
}

func boundRestorePaths(paths []string) ([]string, bool) {
	if len(paths) <= maxRestoreResultPaths {
		return paths, false
	}
	bounded := make([]string, maxRestoreResultPaths)
	copy(bounded, paths[:maxRestoreResultPaths])
	return bounded, true
}

func createRestoreJournal(destination, stage, rollback string, entries []string, parent *storageguard.Directory) (string, error) {
	journalPath := filepath.Join(filepath.Dir(stage), "."+filepath.Base(destination)+".bkx-restore-journal.json")
	binding, _ := parent.RecoveryBinding()
	payload := map[string]any{
		"schema_version": 1,
		"binding":        binding,
		"phase":          "intent",
		"destination":    destination,
		"stage":          filepath.Join(parent.Path(), filepath.Base(stage)),
		"rollback":       filepath.Join(parent.Path(), filepath.Base(rollback)),
		"entries":        entries,
		"created_at":     time.Now().UTC().Format(time.RFC3339Nano),
	}
	encoded, err := json.MarshalIndent(payload, "", "  ")
	if err != nil {
		return "", err
	}
	file, err := os.OpenFile(journalPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return "", berror.WrapExternal("creating restore journal", journalPath, "go-os", err)
	}
	defer file.Close()
	if _, err := file.Write(encoded); err != nil {
		return "", berror.WrapExternal("writing restore journal", journalPath, "go-os", err)
	}
	if err := file.Sync(); err != nil {
		return "", berror.WrapExternal("syncing restore journal", journalPath, "go-os", err)
	}
	if err := file.Close(); err != nil {
		return "", berror.WrapExternal("closing restore journal", journalPath, "go-os", err)
	}
	if err := parent.Sync(); err != nil {
		return "", err
	}
	return journalPath, nil
}

func pathExists(path string) bool {
	_, err := os.Lstat(path)
	return err == nil
}

// A split archive cannot make an individual oversized restored file fit.
func preflightRestoreStorage(destination string, members []restoreMember, observe func(string) (validation.FilesystemObservation, error)) ([]string, error) {
	if _, err := validation.RequireSafeLocalWriteDestination(destination); err != nil {
		return nil, err
	}
	if err := ensureNoSymlinkDestinationRoot(destination); err != nil {
		return nil, err
	}
	stageParent, err := restoreStageParent(destination)
	if err != nil {
		return nil, err
	}
	staging, err := observe(stageParent)
	if err != nil {
		return nil, err
	}
	final, err := observe(destination)
	if err != nil {
		return nil, err
	}
	var total int64
	limitedMetadata := staging.POSIXMetadataUnavailable || final.POSIXMetadataUnavailable
	unknownLarge := false
	for _, m := range members {
		target, err := restoreTarget(destination, m.Name)
		if err != nil {
			return nil, err
		}
		if stageParent == destination {
			leaf := strings.Split(m.Name, "/")[0]
			if strings.HasPrefix(leaf, "."+filepath.Base(destination)+".bkx-restore") || strings.HasPrefix(leaf, "."+filepath.Base(destination)+".bkx-rollback.") {
				return nil, berror.Validation("Archive member conflicts with restore transaction storage", nil)
			}
		}
		// Existing nested mounts require a separate restore. The publication
		// transaction uses rename and cannot atomically cross devices.
		stageDev, err := existingDevice(stageParent)
		if err != nil {
			return nil, err
		}
		targetDev, err := existingDevice(target)
		if err != nil {
			return nil, err
		}
		if stageDev != targetDev {
			return nil, berror.Validation("Restore member crosses a filesystem boundary; select a destination within one filesystem", map[string]any{"path": target})
		}
		if err = ensureNoExistingSymlinkPath(destination, target); err != nil {
			return nil, err
		}
		fs, err := observe(target)
		if err != nil {
			return nil, err
		}
		if m.Size < 0 || m.Size > maxArchiveUncompressedBytes-total {
			return nil, berror.Validation("Restore selection exceeds safe extraction budget", nil)
		}
		if err = staging.CheckFileSize(target, m.Size); err != nil {
			return nil, err
		}
		if err = fs.CheckFileSize(target, m.Size); err != nil {
			return nil, err
		}
		total += m.Size
		limitedMetadata = limitedMetadata || fs.POSIXMetadataUnavailable
		unknownLarge = unknownLarge || (m.Size > validation.FATMaxFileBytes && (fs.MaxFileBytes == nil || staging.MaxFileBytes == nil))
	}
	if err = staging.CheckCapacity(stageParent, total); err != nil {
		return nil, err
	}
	if err = final.CheckCapacity(destination, total); err != nil {
		return nil, err
	}
	warnings := []string{}
	if limitedMetadata {
		warnings = append(warnings, "Destination or staging filesystem cannot preserve independent POSIX permissions; metadata will be checked after publication.")
	}
	if unknownLarge {
		warnings = append(warnings, "Large restored member: filesystem maximum file size is unknown; successful write is required.")
	}
	return warnings, nil
}

// Restore ordinary mode bits and mtime only. No ownership or special bits.
func restoreMetadata(root string, members []restoreMember, createdDirs map[string]os.FileInfo) []string {
	selected := append([]restoreMember(nil), members...)
	sort.SliceStable(selected, func(i, j int) bool {
		return strings.Count(strings.TrimSuffix(selected[i].Name, "/"), "/") > strings.Count(strings.TrimSuffix(selected[j].Name, "/"), "/")
	})

	failed, skipped := 0, 0
	for _, m := range selected {
		target, err := restoreTarget(root, m.Name)
		if err != nil {
			failed++
			continue
		}
		if m.IsDir && createdDirs != nil && createdDirs[target] == nil {
			skipped++
			continue
		}
		fd, err := syscall.Open(root, syscall.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0)
		if err != nil {
			failed++
			continue
		}
		parts := strings.Split(strings.TrimSuffix(m.Name, "/"), "/")
		for i, p := range parts {
			flags := syscall.O_RDONLY | syscall.O_NOFOLLOW | syscall.O_CLOEXEC | syscall.O_NONBLOCK
			if i < len(parts)-1 || m.IsDir {
				flags |= syscall.O_DIRECTORY
			}
			next, e := syscall.Openat(fd, p, flags, 0)
			syscall.Close(fd)
			fd = next
			if e != nil {
				err = e
				break
			}
		}
		if err != nil {
			failed++
			continue
		}
		f := os.NewFile(uintptr(fd), target)
		info, e := f.Stat()
		if e != nil || info.IsDir() != m.IsDir || (!m.IsDir && !info.Mode().IsRegular()) || (createdDirs != nil && !os.SameFile(info, createdDirs[target])) {
			f.Close()
			failed++
			continue
		}
		t := time.Unix(0, m.MtimeNS)
		e1 := os.Chtimes(fmt.Sprintf("/proc/self/fd/%d", fd), t, t)
		e2 := f.Chmod(m.Mode.Perm())
		after, e3 := f.Stat()
		e4 := f.Close()
		if e1 != nil || e2 != nil || e3 != nil || e4 != nil || after.Mode().Perm() != m.Mode.Perm() || after.ModTime().UnixNano() != m.MtimeNS {
			failed++
		}
	}
	warnings := []string{}
	if failed > 0 {
		warnings = append(warnings, fmt.Sprintf("Metadata could not be preserved exactly for %d restored entries (mode or timestamp).", failed))
	}
	if skipped > 0 {
		warnings = append(warnings, fmt.Sprintf("Kept existing directory metadata for %d directories.", skipped))
	}
	return warnings
}

func existingDevice(path string) (uint64, error) {
	for {
		info, err := os.Stat(path)
		if err == nil {
			st, ok := info.Sys().(*syscall.Stat_t)
			if !ok {
				return 0, fmt.Errorf("filesystem identity unavailable")
			}
			return uint64(st.Dev), nil
		}
		if !os.IsNotExist(err) {
			return 0, err
		}
		next := filepath.Dir(path)
		if next == path {
			return 0, err
		}
		path = next
	}
}

// Existing mounted destination roots need their staging on the mounted device,
// not the mount's parent filesystem. Fresh destinations retain sibling staging.
func restoreStageParent(destination string) (string, error) {
	parent := filepath.Dir(destination)
	if st, err := os.Stat(destination); err == nil && st.IsDir() {
		a, e := existingDevice(destination)
		if e != nil {
			return "", e
		}
		b, e := existingDevice(parent)
		if e != nil {
			return "", e
		}
		if a != b {
			return destination, nil
		}
	} else if err != nil && !os.IsNotExist(err) {
		return "", err
	}
	return parent, nil
}
