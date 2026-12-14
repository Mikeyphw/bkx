package transferops

import (
	"context"
	"crypto/md5"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/sha512"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"bkx/internal/berror"
	"bkx/internal/models"
	"bkx/internal/rcloneops"
	"bkx/internal/runstore"
	"bkx/internal/storageguard"
	"bkx/internal/validation"
)

var ErrCancelled = errors.New("transfer operation cancelled")

type Mapping struct {
	Source       string `json:"source"`
	Destination  string `json:"destination"`
	SizeBytes    int64  `json:"size_bytes"`
	RelativePath string `json:"relative_path,omitempty"`
	Action       string `json:"action,omitempty"`
	Directory    bool   `json:"directory,omitempty"`
}

type PlanStep struct {
	StepType      string         `json:"step_type"`
	Description   string         `json:"description"`
	Source        *string        `json:"source"`
	Destination   *string        `json:"destination"`
	FilesAffected *int64         `json:"files_affected"`
	BytesAffected *int64         `json:"bytes_affected"`
	Details       map[string]any `json:"details"`
	Warnings      []string       `json:"warnings"`
}

type Plan struct {
	Command        string     `json:"command"`
	DryRun         bool       `json:"dry_run"`
	Steps          []PlanStep `json:"steps"`
	Mappings       []Mapping  `json:"mappings,omitempty"`
	MappingsMore   bool       `json:"mappings_more,omitempty"`
	TotalFiles     int64      `json:"total_files"`
	TotalBytes     int64      `json:"total_bytes"`
	TimingEstimate string     `json:"timing_estimate"`
	Warnings       []string   `json:"warnings"`
}

type ProgressEvent struct {
	CurrentFile      *string `json:"current_file"`
	FilesTransferred int64   `json:"files_transferred"`
	BytesTransferred int64   `json:"bytes_transferred"`
	TotalFiles       int64   `json:"total_files"`
	TotalBytes       int64   `json:"total_bytes"`
}

type Result struct {
	Success            bool     `json:"success"`
	Direction          string   `json:"direction"`
	DryRun             bool     `json:"dry_run"`
	FilesTransferred   int64    `json:"files_transferred"`
	BytesTransferred   int64    `json:"bytes_transferred"`
	Source             *string  `json:"source"`
	Destination        *string  `json:"destination"`
	VerificationPassed *bool    `json:"verification_passed"`
	ChecksumVerified   *bool    `json:"checksum_verified"`
	Warnings           []string `json:"warnings"`
	Errors             []string `json:"errors"`
	DurationMS         int64    `json:"duration_ms"`
}

type Options struct {
	RunStore  *runstore.Store
	RunID     string
	RunOrigin *runstore.SavedJobOrigin
	Cancelled func() bool
	Progress  func(ProgressEvent)
}

func ParseSpecJSON(raw string) (models.TransferSpec, error) {
	required := []string{"sources", "destination", "direction", "verify", "checksum", "dry_run", "overwrite"}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal([]byte(raw), &fields); err != nil {
		return models.TransferSpec{}, berror.Validation("Invalid TransferSpec JSON", map[string]any{"reason": err.Error()})
	}
	for _, key := range required {
		if _, ok := fields[key]; !ok {
			return models.TransferSpec{}, berror.Validation("Invalid TransferSpec JSON", map[string]any{"reason": "missing required field", "field": key})
		}
	}
	dec := json.NewDecoder(strings.NewReader(raw))
	dec.DisallowUnknownFields()
	var spec models.TransferSpec
	if err := dec.Decode(&spec); err != nil {
		return models.TransferSpec{}, berror.Validation("Invalid TransferSpec JSON", map[string]any{"reason": err.Error()})
	}
	var trailing any
	if err := dec.Decode(&trailing); !errors.Is(err, io.EOF) {
		return models.TransferSpec{}, berror.Validation("Invalid TransferSpec JSON", map[string]any{"reason": "trailing JSON data"})
	}
	return validation.ValidateTransferSpec(spec)
}

func Normalize(spec models.TransferSpec) (models.TransferSpec, error) {
	valid, err := validation.ValidateTransferSpec(spec)
	if err != nil {
		return models.TransferSpec{}, err
	}
	if usesRclone(valid) {
		return normalizeRcloneSpec(valid)
	}
	destination, err := validation.AbsoluteLocalPath(valid.Destination)
	if err != nil {
		return models.TransferSpec{}, err
	}
	sources := make([]string, 0, len(valid.Sources))
	for _, source := range valid.Sources {
		absolute, err := validation.AbsoluteLocalPath(source)
		if err != nil {
			return models.TransferSpec{}, err
		}
		if err := validateSource(absolute); err != nil {
			return models.TransferSpec{}, err
		}
		sources = append(sources, absolute)
	}
	if len(sources) > 1 {
		st, err := os.Stat(destination)
		if err != nil || !st.IsDir() {
			return models.TransferSpec{}, berror.Validation("Multiple local transfer sources require an existing directory destination", map[string]any{"destination": destination, "source_count": len(sources)})
		}
	}
	for _, source := range sources {
		st, _ := os.Stat(source)
		if source == destination || (st != nil && st.IsDir() && pathsOverlap(source, destination)) {
			return models.TransferSpec{}, berror.Validation("Transfer destination overlaps a source tree", map[string]any{"source": source, "destination": destination})
		}
	}
	valid.Sources = sources
	valid.Destination = destination
	return valid, nil
}

func usesRclone(spec models.TransferSpec) bool {
	if spec.Direction == "sync" || validation.IsRemoteLocation(spec.Destination) {
		return true
	}
	for _, source := range spec.Sources {
		if validation.IsRemoteLocation(source) {
			return true
		}
	}
	return false
}

func normalizeRcloneSpec(valid models.TransferSpec) (models.TransferSpec, error) {
	normalize := func(value, field string, requireSource bool) (string, error) {
		trimmed := strings.TrimSpace(value)
		if validation.IsRemoteLocation(trimmed) {
			if !rcloneops.IsLocation(trimmed) {
				return "", berror.Validation("Unsupported remote location; BKX remote transfers use rclone://remote/path", map[string]any{"field": field, "location": trimmed})
			}
			if _, err := rcloneops.NormalizeLocation(trimmed); err != nil {
				return "", berror.Validation("Invalid rclone remote location", map[string]any{"field": field, "reason": err.Error()})
			}
			return trimmed, nil
		}
		if requireSource {
			absolute, err := validation.AbsoluteLocalPath(trimmed)
			if err != nil {
				return "", err
			}
			if err := validateSource(absolute); err != nil {
				return "", err
			}
			return absolute, nil
		}
		return validation.AbsoluteLocalPath(trimmed)
	}

	sources := make([]string, 0, len(valid.Sources))
	for index, source := range valid.Sources {
		normalized, err := normalize(source, fmt.Sprintf("sources[%d]", index), true)
		if err != nil {
			return models.TransferSpec{}, err
		}
		sources = append(sources, normalized)
	}
	destination, err := normalize(valid.Destination, "destination", false)
	if err != nil {
		return models.TransferSpec{}, err
	}
	if len(sources) == 1 && !validation.IsRemoteLocation(sources[0]) && !validation.IsRemoteLocation(destination) {
		st, _ := os.Stat(sources[0])
		if sources[0] == destination || (st != nil && st.IsDir() && pathsOverlap(sources[0], destination)) {
			return models.TransferSpec{}, berror.Validation("Transfer destination overlaps a source tree", map[string]any{"source": sources[0], "destination": destination})
		}
	}
	valid.Sources = sources
	valid.Destination = destination
	return valid, nil
}

func PlanTransfer(spec models.TransferSpec) (Plan, error) {
	valid, err := Normalize(spec)
	if err != nil {
		return Plan{}, err
	}
	if usesRclone(valid) {
		return planRcloneTransfer(valid)
	}
	mappings, err := PlanMappings(valid)
	if err != nil {
		return Plan{}, err
	}
	files, bytes := totals(mappings)
	var source *string
	if len(valid.Sources) == 1 {
		value := valid.Sources[0]
		source = &value
	}
	dest := valid.Destination
	steps := []PlanStep{{
		StepType: "transfer", Description: fmt.Sprintf("%s to %s", valid.Direction, valid.Destination), Source: source, Destination: &dest,
		FilesAffected: int64ptr(files), BytesAffected: int64ptr(bytes), Details: map[string]any{"direction": valid.Direction, "source_count": len(valid.Sources)}, Warnings: []string{},
	}}
	if valid.Verify {
		steps = append(steps, PlanStep{StepType: "verify", Description: "Verify transfer integrity", Source: nil, Destination: &dest, FilesAffected: int64ptr(files), BytesAffected: int64ptr(bytes), Details: map[string]any{}, Warnings: []string{}})
	}
	bounded, more := boundedMappings(mappings)
	return Plan{Command: "transfer " + valid.Direction, DryRun: true, Steps: steps, Mappings: bounded, MappingsMore: more, TotalFiles: files, TotalBytes: bytes, TimingEstimate: "unknown", Warnings: transferStorageWarnings(mappings)}, nil
}

func planRcloneTransfer(valid models.TransferSpec) (Plan, error) {
	runtime, err := rcloneops.RuntimeFromEnvironment()
	if err != nil {
		return Plan{}, berror.External("rclone remote transport is unavailable", map[string]any{"reason": err.Error(), "dependency": "rclone"})
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Minute)
	defer cancel()
	var files, bytes int64
	for _, source := range valid.Sources {
		entry, size, err := runtime.Measure(ctx, source)
		if err != nil {
			return Plan{}, berror.WrapExternal("planning rclone transfer", source, "rclone", err)
		}
		if size.Files < 0 || size.Bytes < 0 || size.Files > math.MaxInt64-files || size.Bytes > math.MaxInt64-bytes {
			return Plan{}, berror.Validation("Rclone transfer estimate overflow", nil)
		}
		if !validation.IsRemoteLocation(valid.Destination) {
			fs, e := validation.ObserveFilesystem(valid.Destination)
			if e != nil {
				return Plan{}, e
			}
			if !entry.IsDir {
				if e = fs.CheckFileSize(valid.Destination, size.Bytes); e != nil {
					return Plan{}, e
				}
			}
		}
		files += size.Files
		bytes += size.Bytes
	}
	warnings := []string{}
	if validation.IsRemoteLocation(valid.Destination) {
		warnings = append(warnings, "Remote destination filesystem and maximum object size are unknown; rclone publication is authoritative.")
	} else {
		fs, e := validation.ObserveFilesystem(valid.Destination)
		if e != nil {
			return Plan{}, e
		}
		if e = fs.CheckCapacity(valid.Destination, bytes); e != nil {
			return Plan{}, e
		}
		if fs.POSIXMetadataUnavailable {
			warnings = append(warnings, "Destination filesystem cannot preserve independent POSIX permissions.")
		}
	}
	if !valid.Overwrite && valid.Direction != "sync" {
		warnings = append(warnings, "Existing destination files are skipped unless Replace existing files is enabled.")
	}
	if valid.Direction == "sync" {
		warnings = append(warnings, "Sync mirrors the source and deletes destination-only files after the reviewed plan is accepted.")
	}
	if valid.Verify {
		warnings = append(warnings, "Remote verification uses rclone check and downloads data when a backend cannot provide a comparable hash.")
	}
	var source *string
	if len(valid.Sources) == 1 {
		value := valid.Sources[0]
		source = &value
	}
	destination := valid.Destination
	steps := []PlanStep{{
		StepType: "transfer", Description: fmt.Sprintf("%s with rclone", valid.Direction), Source: source, Destination: &destination,
		FilesAffected: int64ptr(files), BytesAffected: int64ptr(bytes), Details: map[string]any{"direction": valid.Direction, "source_count": len(valid.Sources), "transport": "rclone", "sync_delete_limit": valid.SyncDeleteLimit}, Warnings: append([]string(nil), warnings...),
	}}
	if valid.Verify {
		steps = append(steps, PlanStep{StepType: "verify", Description: "Verify remote transfer with rclone check", Source: source, Destination: &destination, FilesAffected: int64ptr(files), BytesAffected: int64ptr(bytes), Details: map[string]any{"transport": "rclone"}, Warnings: []string{}})
	}
	mappings := previewRcloneMappings(valid, files)
	bounded, more := boundedMappings(mappings)
	return Plan{Command: "transfer " + valid.Direction + " --transport rclone", DryRun: true, Steps: steps, Mappings: bounded, MappingsMore: more, TotalFiles: files, TotalBytes: bytes, TimingEstimate: "network-dependent", Warnings: warnings}, nil
}

func PlanMappings(spec models.TransferSpec) ([]Mapping, error) {
	valid, err := Normalize(spec)
	if err != nil {
		return nil, err
	}
	destination := valid.Destination
	multi := len(valid.Sources) > 1
	mappings := make([]Mapping, 0)
	for _, source := range valid.Sources {
		st, err := os.Stat(source)
		if err != nil {
			return nil, berror.WrapExternal("checking transfer source", source, "go-os", err)
		}
		if st.Mode().IsRegular() {
			target := destination
			rel := filepath.Base(source)
			if multi || isExistingDir(destination) {
				target = filepath.Join(destination, rel)
			}
			mappings = append(mappings, Mapping{Source: source, Destination: target, SizeBytes: st.Size(), RelativePath: rel, Action: plannedAction(target, valid.Overwrite)})
			continue
		}
		targetRoot := destination
		if multi || pathExists(destination) {
			targetRoot = filepath.Join(destination, filepath.Base(source))
		}
		err = filepath.WalkDir(source, func(path string, d os.DirEntry, walkErr error) error {
			if walkErr != nil {
				return walkErr
			}
			if err := validateSource(path); err != nil {
				if d.IsDir() && path != source {
					return err
				}
				return err
			}
			rel, err := filepath.Rel(source, path)
			if err != nil {
				return err
			}
			if d.IsDir() {
				if path != source {
					target := filepath.Join(targetRoot, rel)
					mappings = append(mappings, Mapping{Source: path, Destination: target, RelativePath: rel, Action: plannedAction(target, valid.Overwrite), Directory: true})
				}
				return nil
			}
			info, err := d.Info()
			if err != nil {
				return err
			}
			target := filepath.Join(targetRoot, rel)
			mappings = append(mappings, Mapping{Source: path, Destination: target, SizeBytes: info.Size(), RelativePath: rel, Action: plannedAction(target, valid.Overwrite)})
			return nil
		})
		if err != nil {
			return nil, err
		}
	}
	sort.Slice(mappings, func(i, j int) bool {
		if mappings[i].Source == mappings[j].Source {
			return mappings[i].Destination < mappings[j].Destination
		}
		return mappings[i].Source < mappings[j].Source
	})
	if err := validateMappingSet(mappings, valid.Overwrite); err != nil {
		return nil, err
	}
	if err := preflightMappings(mappings, validation.ObserveFilesystem); err != nil {
		return nil, err
	}
	return mappings, nil
}

// Check each output and aggregate staging requirements per filesystem.
func preflightMappings(mappings []Mapping, observe func(string) (validation.FilesystemObservation, error)) error {
	var total int64
	type group struct {
		fs    validation.FilesystemObservation
		path  string
		bytes int64
	}
	groups := map[uint64]group{}
	for _, m := range mappings {
		if m.SizeBytes < 0 || m.SizeBytes > math.MaxInt64-total {
			return berror.Validation("Transfer byte estimate overflow", nil)
		}
		total += m.SizeBytes
		if _, err := validation.RequireSafeLocalWriteDestination(m.Destination); err != nil {
			return err
		}
		if err := ensureNoDestinationSymlink(m.Destination); err != nil {
			return err
		}
		fs, err := observe(m.Destination)
		if err != nil {
			return err
		}
		if err = fs.CheckFileSize(m.Destination, m.SizeBytes); err != nil {
			return err
		}
		p := filepath.Dir(m.Destination)
		for {
			st, err := os.Stat(p)
			if err == nil {
				sys, ok := st.Sys().(*syscall.Stat_t)
				if !ok {
					return fmt.Errorf("filesystem device identity unavailable")
				}
				g, ok := groups[uint64(sys.Dev)]
				if !ok {
					g.fs, err = observe(p)
					if err != nil {
						return err
					}
					g.path = p
				}
				g.bytes += m.SizeBytes
				groups[uint64(sys.Dev)] = g
				break
			}
			if !os.IsNotExist(err) {
				return err
			}
			next := filepath.Dir(p)
			if next == p {
				return err
			}
			p = next
		}
	}
	for _, g := range groups {
		if err := g.fs.CheckCapacity(g.path, g.bytes); err != nil {
			return err
		}
	}
	return nil
}

func Run(spec models.TransferSpec, options Options) (Result, error) {
	started := time.Now()
	valid, err := Normalize(spec)
	if err != nil {
		return Result{}, err
	}
	if usesRclone(valid) {
		return runRcloneTransfer(valid, options, started)
	}
	roots, err := storageguard.BindSources(valid.Sources)
	if err != nil {
		return Result{}, err
	}
	defer roots.Close()
	destAnchorPath := filepath.Dir(valid.Destination)
	if st, e := os.Stat(valid.Destination); e == nil && st.IsDir() {
		destAnchorPath = valid.Destination
	}
	destinationAnchor, err := storageguard.OpenAncestor(destAnchorPath)
	if err != nil {
		return Result{}, err
	}
	defer destinationAnchor.Close()
	mappings, err := PlanMappings(valid)
	if err != nil {
		return Result{}, err
	}
	totalFiles, totalBytes := totals(mappings)
	warnings := transferStorageWarnings(mappings)
	first := valid.Sources[0]
	destination := valid.Destination
	if valid.DryRun {
		return Result{Success: true, Direction: valid.Direction, DryRun: true, FilesTransferred: totalFiles, BytesTransferred: totalBytes, Source: &first, Destination: &destination, Warnings: append([]string{"Dry run - transfer not executed"}, warnings...), Errors: []string{}, DurationMS: time.Since(started).Milliseconds()}, nil
	}

	runID := options.RunID
	if runID == "" {
		runID = randomRunID()
	}
	options.RunID = runID
	if options.RunStore != nil {
		snapshot := snapshotSpec(valid)
		if _, err := options.RunStore.RecordStartWithOrigin(runID, "transfer", valid.Sources, &destination, nil, snapshot, options.RunOrigin); err != nil {
			return Result{}, err
		}
		_, _ = options.RunStore.RecordPhase(runID, "preparing")
		_, _ = options.RunStore.RecordPhase(runID, "running")
	}
	complete := func(status string, files, bytes int64, opErr error) {
		if options.RunStore == nil {
			return
		}
		var msg *string
		if opErr != nil {
			text := opErr.Error()
			msg = &text
		}
		_, _ = options.RunStore.RecordCompletion(runID, status, int64ptr(files), int64ptr(bytes), msg)
	}

	var doneFiles, doneBytes int64
	metadataDifferences := 0
	for _, mapping := range mappings {
		if err := roots.Check(); err != nil {
			complete("failed", doneFiles, doneBytes, err)
			return Result{}, err
		}
		if err := destinationAnchor.Check(); err != nil {
			complete("failed", doneFiles, doneBytes, err)
			return Result{}, err
		}
		if isCancelled(options) {
			complete("cancelled", doneFiles, doneBytes, ErrCancelled)
			return Result{}, ErrCancelled
		}
		if mapping.Directory {
			if err := createDirectoryMappingBound(mapping, valid, destinationAnchor); err != nil {
				complete("failed", doneFiles, doneBytes, err)
				return Result{}, err
			}
			if options.Progress != nil {
				current := mapping.Source
				options.Progress(ProgressEvent{CurrentFile: &current, FilesTransferred: doneFiles, BytesTransferred: doneBytes, TotalFiles: totalFiles, TotalBytes: totalBytes})
			}
			continue
		}
		if err := copyOne(mapping, valid, func(copied int64) {
			if options.Progress != nil {
				current := mapping.Source
				options.Progress(ProgressEvent{CurrentFile: &current, FilesTransferred: doneFiles, BytesTransferred: doneBytes + copied, TotalFiles: totalFiles, TotalBytes: totalBytes})
			}
		}, options, destinationAnchor, roots); err != nil {
			status := "failed"
			if errors.Is(err, ErrCancelled) {
				status = "cancelled"
			}
			complete(status, doneFiles, doneBytes, err)
			return Result{}, err
		}
		srcInfo, srcErr := os.Stat(mapping.Source)
		dstInfo, dstErr := os.Stat(mapping.Destination)
		if srcErr != nil || dstErr != nil || srcInfo.Mode().Perm() != dstInfo.Mode().Perm() || !srcInfo.ModTime().Equal(dstInfo.ModTime()) {
			metadataDifferences++
		}
		doneFiles++
		doneBytes += mapping.SizeBytes
		if options.Progress != nil {
			current := mapping.Source
			options.Progress(ProgressEvent{CurrentFile: &current, FilesTransferred: doneFiles, BytesTransferred: doneBytes, TotalFiles: totalFiles, TotalBytes: totalBytes})
		}
	}
	if err := roots.Check(); err != nil {
		complete("failed", doneFiles, doneBytes, err)
		return Result{}, err
	}
	if err := destinationAnchor.Check(); err != nil {
		complete("failed", doneFiles, doneBytes, err)
		return Result{}, err
	}
	if metadataDifferences > 0 {
		warnings = append(warnings, fmt.Sprintf("Mode or modification timestamp could not be preserved exactly for %d transferred files.", metadataDifferences))
	}
	verification := boolptrIf(valid.Verify, true)
	checksum := boolptrIf(valid.Verify || valid.Checksum != nil, true)
	result := Result{Success: true, Direction: valid.Direction, DryRun: false, FilesTransferred: doneFiles, BytesTransferred: doneBytes, Source: &first, Destination: &destination, VerificationPassed: verification, ChecksumVerified: checksum, Warnings: warnings, Errors: []string{}, DurationMS: time.Since(started).Milliseconds()}
	if options.RunStore != nil {
		_, _ = options.RunStore.RecordPhase(runID, "finalizing")
	}
	complete("success", doneFiles, doneBytes, nil)
	return result, nil
}

func runRcloneTransfer(valid models.TransferSpec, options Options, started time.Time) (Result, error) {
	runtime, err := rcloneops.RuntimeFromEnvironment()
	if err != nil {
		return Result{}, berror.External("rclone remote transport is unavailable", map[string]any{"reason": err.Error(), "dependency": "rclone"})
	}
	first := valid.Sources[0]
	destination := valid.Destination
	if valid.DryRun {
		plan, err := planRcloneTransfer(valid)
		if err != nil {
			return Result{}, err
		}
		return Result{Success: true, Direction: valid.Direction, DryRun: true, FilesTransferred: plan.TotalFiles, BytesTransferred: plan.TotalBytes, Source: &first, Destination: &destination, Warnings: append([]string{"Dry run - rclone transfer not executed"}, plan.Warnings...), Errors: []string{}, DurationMS: time.Since(started).Milliseconds()}, nil
	}

	runID := options.RunID
	if runID == "" {
		runID = randomRunID()
	}
	options.RunID = runID
	if options.RunStore != nil {
		if _, err := options.RunStore.RecordStartWithOrigin(runID, "transfer", valid.Sources, &destination, nil, snapshotSpec(valid), options.RunOrigin); err != nil {
			return Result{}, err
		}
		_, _ = options.RunStore.RecordPhase(runID, "preparing")
		_, _ = options.RunStore.RecordPhase(runID, "running")
	}
	complete := func(status string, files, bytes int64, opErr error) {
		if options.RunStore == nil {
			return
		}
		var message *string
		if opErr != nil {
			text := opErr.Error()
			message = &text
		}
		_, _ = options.RunStore.RecordCompletion(runID, status, int64ptr(files), int64ptr(bytes), message)
	}

	ctx := context.Background()
	result, err := runtime.Transfer(ctx, valid.Direction, valid.Sources, valid.Destination, rcloneops.TransferOptions{
		Overwrite:       valid.Overwrite,
		Verify:          valid.Verify || valid.Checksum != nil,
		SyncDeleteLimit: valid.SyncDeleteLimit,
		Cancelled:       options.Cancelled,
		Progress: func(progress rcloneops.Progress) {
			if options.Progress != nil {
				options.Progress(ProgressEvent{FilesTransferred: progress.FilesDone, BytesTransferred: progress.BytesDone, TotalFiles: progress.FilesTotal, TotalBytes: progress.BytesTotal})
			}
		},
	})
	if err != nil {
		if errors.Is(err, context.Canceled) || isCancelled(options) {
			complete("cancelled", 0, 0, ErrCancelled)
			return Result{}, ErrCancelled
		}
		wrapped := berror.WrapExternal("running rclone transfer", valid.Destination, "rclone", err)
		complete("failed", 0, 0, wrapped)
		return Result{}, wrapped
	}
	verified := boolptrIf(valid.Verify, true)
	checksum := boolptrIf(valid.Verify || valid.Checksum != nil, true)
	if options.RunStore != nil {
		_, _ = options.RunStore.RecordPhase(runID, "finalizing")
	}
	complete("success", result.Files, result.Bytes, nil)
	return Result{
		Success: true, Direction: valid.Direction, DryRun: false,
		FilesTransferred: result.Files, BytesTransferred: result.Bytes,
		Source: &first, Destination: &destination,
		VerificationPassed: verified, ChecksumVerified: checksum,
		Warnings: append([]string(nil), result.Warnings...), Errors: []string{}, DurationMS: time.Since(started).Milliseconds(),
	}, nil
}

func boundedMappings(mappings []Mapping) ([]Mapping, bool) {
	const limit = 250
	if len(mappings) <= limit {
		return append([]Mapping(nil), mappings...), false
	}
	return append([]Mapping(nil), mappings[:limit]...), true
}

func previewRcloneMappings(spec models.TransferSpec, totalFiles int64) []Mapping {
	mappings := make([]Mapping, 0, len(spec.Sources))
	for _, source := range spec.Sources {
		rel := rcloneops.BaseName(source)
		if rel == "" || rel == "." || rel == "/" {
			rel = "remote-root"
		}
		target := spec.Destination
		if spec.Direction != "sync" {
			if child, err := destinationChild(spec.Destination, rel); err == nil {
				target = child
			}
		}
		action := "create"
		if spec.Direction == "sync" {
			action = "update"
		}
		mappings = append(mappings, Mapping{Source: source, Destination: target, RelativePath: rel, Action: action})
	}
	if totalFiles > int64(len(mappings)) {
		mappings = append(mappings, Mapping{Source: "rclone://...", Destination: spec.Destination, RelativePath: "remote-preview-truncated", Action: "update"})
	}
	return mappings
}

func destinationChild(destination, child string) (string, error) {
	if rcloneops.IsLocation(destination) {
		return rcloneops.JoinURI(destination, child)
	}
	abs, err := filepath.Abs(destination)
	if err != nil {
		return "", err
	}
	return filepath.Join(abs, child), nil
}

func plannedAction(destination string, overwrite bool) string {
	if _, err := os.Lstat(destination); err == nil {
		if overwrite {
			return "update"
		}
		return "skip"
	}
	return "create"
}

func createDirectoryMappingBound(mapping Mapping, spec models.TransferSpec, anchor *storageguard.Directory) error {
	if err := ensureNoDestinationSymlink(mapping.Destination); err != nil {
		return err
	}
	if st, err := os.Lstat(mapping.Destination); err == nil && !st.IsDir() {
		return berror.Validation("Transfer directory destination exists as a non-directory", nil)
	} else if err != nil && !os.IsNotExist(err) {
		return err
	}
	d, err := anchor.CreateDirectory(mapping.Destination)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Check()
}

func copyOne(mapping Mapping, spec models.TransferSpec, progress func(int64), options Options, anchor *storageguard.Directory, roots *storageguard.Sources) error {
	if err := ensureNoDestinationSymlink(mapping.Destination); err != nil {
		return err
	}
	if !spec.Overwrite {
		if _, err := os.Lstat(mapping.Destination); err == nil {
			return berror.Validation("Transfer destination already exists and overwrite is disabled", map[string]any{"destination": mapping.Destination})
		} else if !os.IsNotExist(err) {
			return berror.WrapExternal("checking transfer destination", mapping.Destination, "go-os", err)
		}
	}
	directory, err := anchor.CreateDirectory(filepath.Dir(mapping.Destination))
	if err != nil {
		return err
	}
	defer directory.Close()
	source, err := storageguard.BindSources([]string{mapping.Source})
	if err != nil {
		return err
	}
	defer source.Close()
	fd, err := syscall.Open(mapping.Source, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_CLOEXEC|syscall.O_NONBLOCK, 0)
	if err != nil {
		return err
	}
	in := os.NewFile(uintptr(fd), mapping.Source)
	defer in.Close()
	if err := source.MatchFile(in); err != nil {
		return err
	}
	info, err := in.Stat()
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() != mapping.SizeBytes {
		return berror.Validation("Transfer source size or type changed", nil)
	}
	fs, err := validation.ObserveFilesystem(filepath.Dir(mapping.Destination))
	if err != nil {
		return err
	}
	if err = fs.CheckFileSize(mapping.Destination, info.Size()); err != nil {
		return err
	}
	if err = fs.CheckCapacity(mapping.Destination, info.Size()); err != nil {
		return err
	}
	out, err := os.CreateTemp(directory.FDPath(), "."+filepath.Base(mapping.Destination)+".*.bkx-copy")
	if err != nil {
		return berror.WrapExternal("creating transfer staging file", mapping.Destination, "go-os", err)
	}
	tmp := out.Name()
	published := false
	defer func() {
		_ = out.Close()
		if !published && directory.Check() == nil {
			_ = os.Remove(tmp)
		}
	}()

	buf := make([]byte, 1024*1024)
	hash := sha256.New()
	var copied int64
	for {
		if isCancelled(options) {
			return ErrCancelled
		}
		n, readErr := in.Read(buf)
		if n > 0 {
			if int64(n) > mapping.SizeBytes-copied {
				return berror.Validation("Transfer source grew during copy", nil)
			}
			if _, err := io.MultiWriter(out, hash).Write(buf[:n]); err != nil {
				return berror.WrapExternal("writing transfer staging file", tmp, "go-os", err)
			}
			copied += int64(n)
			if progress != nil {
				progress(copied)
			}
		}
		if errors.Is(readErr, io.EOF) {
			break
		}
		if readErr != nil {
			return berror.WrapExternal("reading transfer source", mapping.Source, "go-os", readErr)
		}
	}
	if copied != mapping.SizeBytes {
		return berror.Validation("Transfer source shrank during copy", nil)
	}
	if err := out.Sync(); err != nil {
		return berror.WrapExternal("syncing transfer staging file", tmp, "go-os", err)
	}
	if err := out.Close(); err != nil {
		return berror.WrapExternal("closing transfer staging file", tmp, "go-os", err)
	}
	if err := os.Chtimes(tmp, info.ModTime(), info.ModTime()); err != nil {
		return berror.WrapExternal("preserving transfer timestamp", tmp, "go-os", err)
	}
	// Commit integrity is independent of the optional requested checksum.
	staged, err := os.Lstat(tmp)
	if err != nil || !staged.Mode().IsRegular() || staged.Size() != copied {
		return storageguard.ErrChanged
	}
	actual, err := fileDigest(tmp, "sha256")
	if err != nil {
		return err
	}
	if actual != hex.EncodeToString(hash.Sum(nil)) {
		return fmt.Errorf("transfer staging readback mismatch")
	}
	if spec.Verify || spec.Checksum != nil {
		if err := verifyCopy(mapping.Source, tmp, spec.Checksum); err != nil {
			return err
		}
	}

	if isCancelled(options) {
		return ErrCancelled
	}
	if err := source.MatchFile(in); err != nil {
		return err
	}
	if err := roots.Check(); err != nil {
		return err
	}
	if err := directory.Check(); err != nil {
		return err
	}
	_ = os.Chmod(tmp, info.Mode().Perm())
	// Overwrite is explicit; rename of a complete file is atomic on the bound
	// filesystem. No O_EXCL streaming fallback to a public final filename.
	final := filepath.Join(directory.FDPath(), filepath.Base(mapping.Destination))
	if spec.Overwrite {
		if err := os.Rename(tmp, final); err != nil {
			return err
		}
	} else if err := directory.RenameNoReplace(filepath.Base(tmp), filepath.Base(final)); err != nil {
		return err
	}
	published = true
	if now, err := os.Lstat(final); err != nil || !os.SameFile(now, staged) || now.Size() != copied {
		return storageguard.ErrChanged
	}
	if err := directory.Sync(); err != nil {
		return err
	}
	if err := directory.Check(); err != nil {
		return err
	}
	if err := roots.Check(); err != nil {
		return err
	}

	return nil
}

func verifyCopy(source, destination string, checksum *string) error {
	algorithm := "sha256"
	var expected string
	if checksum != nil {
		candidate := strings.ToLower(strings.TrimSpace(*checksum))
		switch candidate {
		case "md5", "sha1", "sha224", "sha256", "sha384", "sha512":
			algorithm = candidate
		default:
			expected = candidate
		}
	}
	src, err := fileDigest(source, algorithm)
	if err != nil {
		return err
	}
	dst, err := fileDigest(destination, algorithm)
	if err != nil {
		return err
	}
	if src != dst {
		return berror.Validation("Transfer verification failed", map[string]any{"source": source, "destination": destination, "algorithm": algorithm})
	}
	if expected != "" && strings.ToLower(dst) != expected {
		return berror.Validation("Transfer checksum did not match expected value", map[string]any{"destination": destination, "algorithm": algorithm})
	}
	return nil
}

func fileDigest(path, algorithm string) (string, error) {
	var h interface {
		Write([]byte) (int, error)
		Sum([]byte) []byte
	}
	switch algorithm {
	case "md5":
		h = md5.New()
	case "sha1":
		h = sha1.New()
	case "sha224":
		h = sha256.New224()
	case "sha256":
		h = sha256.New()
	case "sha384":
		h = sha512.New384()
	case "sha512":
		h = sha512.New()
	default:
		return "", berror.Validation("Unsupported transfer hash algorithm", map[string]any{"algorithm": algorithm})
	}
	f, err := os.Open(path)
	if err != nil {
		return "", berror.WrapExternal("hashing transfer file", path, "go-stdlib", err)
	}
	defer f.Close()
	if _, err := io.Copy(h.(io.Writer), f); err != nil {
		return "", berror.WrapExternal("hashing transfer file", path, "go-stdlib", err)
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

func validateSource(path string) error {
	st, err := os.Lstat(path)
	if err != nil {
		if os.IsNotExist(err) {
			return berror.NotFound("Transfer source does not exist: "+path, map[string]any{"path": path})
		}
		return berror.WrapExternal("checking transfer source", path, "go-os", err)
	}
	if st.Mode()&os.ModeSymlink != 0 {
		return berror.Validation("Transfer refuses symlink sources", map[string]any{"path": path})
	}
	if st.Mode().IsRegular() || st.IsDir() {
		return nil
	}
	kind := "special"
	if st.Mode()&os.ModeNamedPipe != 0 {
		kind = "fifo"
	}
	if st.Mode()&os.ModeSocket != 0 {
		kind = "socket"
	}
	if st.Mode()&os.ModeDevice != 0 {
		kind = "device"
	}
	return berror.Validation("Transfer refuses unsupported special files", map[string]any{"path": path, "kind": kind})
}

func validateMappingSet(mappings []Mapping, overwrite bool) error {
	seen := map[string]string{}
	destinations := make([]string, 0, len(mappings))
	sources := make([]string, 0, len(mappings))
	for _, mapping := range mappings {
		target, err := validation.AbsoluteLocalPath(mapping.Destination)
		if err != nil {
			return err
		}
		if previous, ok := seen[target]; ok && previous != mapping.Source {
			return berror.Validation("Multiple transfer sources map to the same destination", map[string]any{"destination": target, "first": previous, "second": mapping.Source})
		}
		seen[target] = mapping.Source
		destinations = append(destinations, target)
		sources = append(sources, filepath.Clean(mapping.Source))
		if err := ensureNoDestinationSymlink(target); err != nil {
			return err
		}
		if mapping.Directory {
			continue
		}
		if _, err := os.Lstat(target); err == nil && !overwrite {
			return berror.Validation("Transfer destination already exists and overwrite is disabled", map[string]any{"destination": target})
		} else if err != nil && !os.IsNotExist(err) {
			return berror.WrapExternal("checking transfer destination", target, "go-os", err)
		}
	}
	sort.Strings(sources)
	sort.Strings(destinations)
	for _, destination := range destinations {
		if sourceOverlapsDestination(sources, destination) {
			return berror.Validation("Transfer source overlaps a destination", map[string]any{"destination": destination})
		}
	}
	return nil
}

func sourceOverlapsDestination(sortedSources []string, destination string) bool {
	destination = filepath.Clean(destination)
	index := sort.SearchStrings(sortedSources, destination)
	for _, candidateIndex := range []int{index, index - 1} {
		if candidateIndex < 0 || candidateIndex >= len(sortedSources) {
			continue
		}
		source := sortedSources[candidateIndex]
		if source == destination {
			return true
		}
		if rel, err := filepath.Rel(source, destination); err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
			return true
		}
	}
	return false
}

func ensureNoDestinationSymlink(path string) error {
	abs, err := validation.AbsoluteLocalPath(path)
	if err != nil {
		return err
	}
	current := string(filepath.Separator)
	parts := strings.Split(filepath.Clean(abs), string(filepath.Separator))
	for _, part := range parts {
		if part == "" {
			continue
		}
		current = filepath.Join(current, part)
		st, err := os.Lstat(current)
		if err != nil {
			if os.IsNotExist(err) {
				continue
			}
			return berror.WrapExternal("checking transfer destination", current, "go-os", err)
		}
		if st.Mode()&os.ModeSymlink != 0 {
			return berror.Validation("Transfer refuses to write through a destination symlink", map[string]any{"path": current})
		}
	}
	return nil
}

func publishNoReplace(tmp, dst string) error { return publishNoReplaceWith(tmp, dst, renameNoReplace) }

func publishNoReplaceWith(tmp, dst string, renameFn func(string, string) error) error {
	err := renameFn(tmp, dst)
	if err == nil {
		return nil
	}
	if errors.Is(err, syscall.EEXIST) {
		return berror.Validation("Transfer destination already exists and overwrite is disabled", map[string]any{"destination": dst})
	}
	if errors.Is(err, syscall.ENOSYS) || errors.Is(err, syscall.EINVAL) || errors.Is(err, syscall.EOPNOTSUPP) || errors.Is(err, syscall.EPERM) {
		return copyNoReplace(tmp, dst)
	}
	return berror.WrapExternal("publishing transfer", dst, "go-os", err)
}

func copyNoReplace(tmp, dst string) error {
	in, err := os.Open(tmp)
	if err != nil {
		return berror.WrapExternal("opening transfer staging file", tmp, "go-os", err)
	}
	defer in.Close()
	info, statErr := os.Stat(tmp)
	if statErr != nil {
		return berror.WrapExternal("stating transfer staging file", tmp, "go-os", statErr)
	}
	out, err := os.OpenFile(dst, os.O_WRONLY|os.O_CREATE|os.O_EXCL, info.Mode().Perm())
	if err != nil {
		if os.IsExist(err) {
			return berror.Validation("Transfer destination already exists and overwrite is disabled", map[string]any{"destination": dst})
		}
		return berror.WrapExternal("creating transfer destination", dst, "go-os", err)
	}
	keep := false
	defer func() {
		_ = out.Close()
		if !keep {
			_ = os.Remove(dst)
		}
	}()
	if _, err := io.Copy(out, in); err != nil {
		return berror.WrapExternal("copying transfer staging file", dst, "go-os", err)
	}
	_ = out.Chmod(info.Mode().Perm()) // final readback reports actual mode
	if err := os.Chtimes(dst, info.ModTime(), info.ModTime()); err != nil {
		return berror.WrapExternal("preserving transfer timestamp", dst, "go-os", err)
	}
	if err := out.Sync(); err != nil {
		return berror.WrapExternal("syncing transfer destination", dst, "go-os", err)
	}
	if err := out.Close(); err != nil {
		return berror.WrapExternal("closing transfer destination", dst, "go-os", err)
	}
	keep = true
	_ = os.Remove(tmp)
	return nil
}

func renameNoReplace(oldPath, newPath string) error {
	oldPtr, err := syscall.BytePtrFromString(oldPath)
	if err != nil {
		return err
	}
	newPtr, err := syscall.BytePtrFromString(newPath)
	if err != nil {
		return err
	}
	var syscallNumber uintptr
	switch runtime.GOARCH {
	case "amd64":
		syscallNumber = 316
	case "arm64", "riscv64":
		syscallNumber = 276
	case "386":
		syscallNumber = 353
	case "arm":
		syscallNumber = 382
	default:
		return syscall.ENOSYS
	}
	const renameNoReplaceFlag = 1
	atFDCWD := ^uintptr(99)
	_, _, errno := syscall.Syscall6(syscallNumber, atFDCWD, uintptr(unsafe.Pointer(oldPtr)), atFDCWD, uintptr(unsafe.Pointer(newPtr)), renameNoReplaceFlag, 0)
	if errno != 0 {
		return errno
	}
	return nil
}

func pathsOverlap(a, b string) bool {
	aa, _ := filepath.Abs(a)
	bb, _ := filepath.Abs(b)
	aa = filepath.Clean(aa)
	bb = filepath.Clean(bb)
	if aa == bb {
		return true
	}
	rel, err := filepath.Rel(aa, bb)
	if err == nil && rel != "." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) && rel != ".." {
		return true
	}
	rel, err = filepath.Rel(bb, aa)
	return err == nil && rel != "." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) && rel != ".."
}

func totals(mappings []Mapping) (int64, int64) {
	var bytes int64
	for _, m := range mappings {
		bytes += m.SizeBytes
	}
	return int64(len(mappings)), bytes
}
func pathExists(path string) bool      { _, err := os.Stat(path); return err == nil }
func isExistingDir(path string) bool   { st, err := os.Stat(path); return err == nil && st.IsDir() }
func isCancelled(options Options) bool { return options.Cancelled != nil && options.Cancelled() }
func int64ptr(v int64) *int64          { return &v }
func boolptrIf(include bool, value bool) *bool {
	if !include {
		return nil
	}
	v := value
	return &v
}
func randomRunID() string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err == nil {
		return "go09-" + hex.EncodeToString(b)
	}
	return fmt.Sprintf("go09-%d", time.Now().UnixNano())
}
func syncDir(path string) error {
	d, err := os.Open(path)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}
func snapshotSpec(spec models.TransferSpec) map[string]any {
	return map[string]any{"type": "TransferSpec", "values": map[string]any{"sources": append([]string(nil), spec.Sources...), "destination": spec.Destination, "direction": spec.Direction, "verify": spec.Verify, "checksum": spec.Checksum, "dry_run": spec.DryRun, "overwrite": spec.Overwrite, "delete_extraneous_on_sync": spec.DeleteExtraneousOnSync, "sync_delete_limit": spec.SyncDeleteLimit}}
}

func transferStorageWarnings(mappings []Mapping) []string {
	metadata, unknown := false, false
	for _, m := range mappings {
		if f, e := validation.ObserveFilesystem(m.Destination); e == nil {
			metadata = metadata || f.POSIXMetadataUnavailable
			unknown = unknown || (m.SizeBytes > validation.FATMaxFileBytes && f.MaxFileBytes == nil)
		}
	}
	w := []string{}
	if metadata {
		w = append(w, "Destination filesystem cannot preserve independent POSIX permissions.")
	}
	if unknown {
		w = append(w, "Large transfer file: maximum file size is unknown; successful write is required.")
	}
	return w
}
