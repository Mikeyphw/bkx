package services

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"bkx/internal/archiveio"
	"bkx/internal/backupengine"
	"bkx/internal/backupops"
	"bkx/internal/berror"
	"bkx/internal/dirpage"
	"bkx/internal/dirsnapshot"
	"bkx/internal/executioncontrol"
	"bkx/internal/fsutil"
	"bkx/internal/jobstore"
	"bkx/internal/listcancel"
	"bkx/internal/models"
	"bkx/internal/providerstream"
	"bkx/internal/rcloneops"
	"bkx/internal/remotearchive"
	"bkx/internal/repositorystore"
	"bkx/internal/resticops"
	"bkx/internal/runstore"
	"bkx/internal/schedulestore"
	"bkx/internal/transferops"
	"bkx/internal/validation"
)

const StatusSuccess = "success"

var ErrCancelled = errors.New("service operation cancelled")

type Issue struct {
	Code    string `json:"code"`
	Message string `json:"message"`
	Action  string `json:"action"`
}
type Artifact struct {
	Label                 string            `json:"label"`
	Path                  string            `json:"path"`
	SHA256                *string           `json:"sha256,omitempty"`
	SizeBytes             *int64            `json:"size_bytes,omitempty"`
	ModifiedAtEpochMillis *int64            `json:"modified_at_epoch_millis,omitempty"`
	Metadata              map[string]string `json:"metadata,omitempty"`
}
type ResultMetrics struct {
	DurationMS *int64 `json:"duration_ms,omitempty"`
	FilesTotal *int64 `json:"files_total,omitempty"`
	BytesTotal *int64 `json:"bytes_total,omitempty"`
}
type Result struct {
	Status        string         `json:"status"`
	Summary       string         `json:"summary"`
	Errors        []Issue        `json:"errors"`
	Artifacts     []Artifact     `json:"artifacts"`
	Metrics       *ResultMetrics `json:"metrics,omitempty"`
	DirectoryPage *dirpage.Page  `json:"directory_page,omitempty"`
}
type Progress struct {
	RunID      string   `json:"run_id,omitempty"`
	JobID      string   `json:"job_id,omitempty"`
	Phase      string   `json:"phase"`
	Message    string   `json:"message"`
	Progress   *float64 `json:"progress,omitempty"`
	FilesDone  *int64   `json:"files_done,omitempty"`
	FilesTotal *int64   `json:"files_total,omitempty"`
	BytesDone  *int64   `json:"bytes_done,omitempty"`
	BytesTotal *int64   `json:"bytes_total,omitempty"`
}
type OperationContext struct {
	ProviderSources    map[string]*providerstream.Source
	RequestID          string
	JobID              string
	Owner              string
	Cancelled          func() bool
	Progress           func(Progress)
	route              *routeRequirements
	savedStorageOutput bool
}
type StorageLocation struct {
	Label string
	Path  string
}
type Dispatcher struct {
	RunStore         *runstore.Store
	Control          *executioncontrol.Store
	Repositories     *repositorystore.Store
	Jobs             *jobstore.Store
	Schedules        *schedulestore.Store
	StorageLocations []StorageLocation

	directorySnapshots directorySnapshotCache
}

// CloseDirectorySnapshots releases anonymous index descriptors at session shutdown.
func (d *Dispatcher) CloseDirectorySnapshots() { d.directorySnapshots.Close() }

func New(store *runstore.Store) *Dispatcher {
	home, _ := os.UserHomeDir()
	return NewWithStores(
		store,
		repositorystore.Default(home),
		jobstore.Default(home),
	)
}

func NewWithRepositories(store *runstore.Store, repositories *repositorystore.Store) *Dispatcher {
	home, _ := os.UserHomeDir()
	return NewWithStores(store, repositories, jobstore.Default(home))
}

func NewWithStores(store *runstore.Store, repositories *repositorystore.Store, jobs *jobstore.Store) *Dispatcher {
	home, _ := os.UserHomeDir()
	return &Dispatcher{RunStore: store, Repositories: repositories, Jobs: jobs, Schedules: schedulestore.Default(home), Control: executioncontrol.Default(home), StorageLocations: defaultStorageLocations()}
}
func SupportedOperations() []string {
	return []string{"archive.browse", "archive.info", "archive.list", "archive.verify", "backup.create", "backup.plan", "backup.snapshot", "filesystem.list", "filesystem.mkdir", "filesystem.stat", "jobs.clone", "jobs.create", "jobs.delete", "jobs.list", "jobs.plan", "jobs.run", "jobs.show", "jobs.update", "repository.check", "repository.init", "repository.prune", "repositories.add", "repositories.list", "repositories.remove", "repositories.show", "retention.apply", "retention.clear", "retention.set", "retention.show", "restore.extract", "restore.preview", "runs.list", "runs.replay", "runs.show", "schedules.delete", "schedules.list", "schedules.put", "schedules.set_enabled", "snapshots.browse", "snapshots.diff", "snapshots.forget", "snapshots.list", "snapshots.restore", "snapshots.show", "storage.locations", "storage.privileged_mounts", "storage.route_preflight", "transfer.plan", "transfer.run"}
}

func (d *Dispatcher) Dispatch(ctx OperationContext, operation string, raw json.RawMessage) (Result, error) {
	p, err := decodePayload(raw)
	if err != nil {
		return Result{}, err
	}
	if err := checkCancelled(ctx, "preparing"); err != nil {
		return Result{}, err
	}
	operation = strings.TrimSpace(operation)
	if _, present := p[savedStorageResolutionField]; present && (ctx.Owner != "android" || (operation != "jobs.run" && operation != "jobs.plan")) {
		return Result{}, storageResolutionError("Saved storage resolution is reserved for app-owned saved jobs")
	}
	if operation == routePreflightOperation {
		return d.storageRoutePreflight(ctx, p)
	}
	if _, err := attachProviderSources(ctx, operation, p); err != nil {
		return Result{}, err
	}
	if _, present := p[routeBindingField]; present {
		provided := optionalString(p[routeBindingField])
		requirements, err := d.operationRouteRequirements(operation, p)
		if err != nil {
			return Result{}, err
		}
		expected, err := routeBinding(operation, p, requirements)
		if err != nil || provided != expected {
			return Result{}, berror.Validation("Storage route binding changed; select or preview the operation again", nil)
		}
		ctx.route = &requirements
		delete(p, routeBindingField)
	}
	if d.Control != nil && ctx.RequestID != "" && needsExecutionLease(operation) {
		jobID, repositoryID := d.executionIdentity(operation, p)
		if _, err := d.Control.Acquire(requestID(ctx), operation, jobID, repositoryID, ctx.Owner); err != nil {
			return Result{}, err
		}
		defer d.Control.Release(requestID(ctx))
		defer d.Control.ClearCancel(requestID(ctx))
		callerCancelled := ctx.Cancelled
		callerProgress := ctx.Progress
		lastHeartbeat := time.Time{}
		ctx.Cancelled = func() bool {
			return (callerCancelled != nil && callerCancelled()) || d.Control.CancelRequested(requestID(ctx))
		}
		ctx.Progress = func(progress Progress) {
			now := time.Now()
			if lastHeartbeat.IsZero() || now.Sub(lastHeartbeat) >= 5*time.Second {
				_ = d.Control.Heartbeat(requestID(ctx))
				lastHeartbeat = now
			}
			if callerProgress != nil {
				callerProgress(progress)
			}
		}
		if ctx.Cancelled() {
			return Result{}, ErrCancelled
		}
	}
	switch operation {
	case "backup.plan":
		return d.backupPlan(ctx, p)
	case "backup.create":
		return d.backupCreate(ctx, p)
	case "backup.snapshot":
		return d.backupSnapshot(ctx, p)
	case "repository.init":
		return d.repositoryInit(ctx, p)
	case "repository.check":
		return d.repositoryCheck(ctx, p)
	case "repository.prune":
		return d.repositoryPrune(ctx, p)
	case "snapshots.list":
		return d.snapshotsList(ctx, p)
	case "snapshots.browse":
		return d.snapshotsBrowse(ctx, p)
	case "snapshots.show":
		return d.snapshotsShow(ctx, p)
	case "snapshots.diff":
		return d.snapshotsDiff(ctx, p)
	case "snapshots.restore":
		return d.snapshotsRestore(ctx, p)
	case "snapshots.forget":
		return d.snapshotsForget(ctx, p)
	case "retention.set":
		return d.retentionSet(p)
	case "retention.show":
		return d.retentionShow(p)
	case "retention.clear":
		return d.retentionClear(p)
	case "retention.apply":
		return d.retentionApply(ctx, p)
	case "repositories.add":
		return d.repositoriesAdd(p)
	case "repositories.list":
		return d.repositoriesList()
	case "repositories.show":
		return d.repositoriesShow(p)
	case "repositories.remove":
		return d.repositoriesRemove(p)
	case "jobs.list":
		return d.jobsList()
	case "jobs.show":
		return d.jobsShow(p)
	case "jobs.create":
		return d.jobsCreate(p)
	case "jobs.update":
		return d.jobsUpdate(p)
	case "jobs.clone":
		return d.jobsClone(p)
	case "jobs.delete":
		return d.jobsDelete(p)
	case "jobs.plan":
		return d.jobsExecute(ctx, p, true)
	case "jobs.run":
		return d.jobsExecute(ctx, p, false)
	case "schedules.list":
		return d.schedulesList()
	case "schedules.put":
		return d.schedulesPut(p)
	case "schedules.set_enabled":
		return d.schedulesSetEnabled(p)
	case "schedules.delete":
		return d.schedulesDelete(p)
	case "archive.list":
		return d.archiveList(ctx, p)
	case "archive.info":
		return d.archiveInfo(ctx, p)
	case "archive.browse":
		return d.archiveBrowse(ctx, p)
	case "archive.verify":
		return d.archiveVerify(ctx, p)
	case "restore.preview":
		return d.restorePreview(ctx, p)
	case "restore.extract":
		return d.restoreExtract(ctx, p)
	case "transfer.plan":
		return d.transferPlan(ctx, p)
	case "transfer.run":
		return d.transferRun(ctx, p)
	case "runs.list":
		return d.runsList(p)
	case "runs.replay":
		return d.runsReplay(ctx, p)
	case "runs.show":
		return d.runsShow(p)
	case "storage.locations":
		return d.storage(p)
	case "storage.privileged_mounts":
		return d.privilegedMounts(ctx, p)
	case "filesystem.list":
		return d.filesystemList(ctx, p)
	case "filesystem.mkdir":
		return d.filesystemMkdir(ctx, p)
	case "filesystem.stat":
		return d.filesystemStat(ctx, p)
	default:
		return Result{}, berror.Validation("Unsupported GO10 service operation: "+operation, map[string]any{"operation": operation, "supported": SupportedOperations()})
	}
}
func needsExecutionLease(operation string) bool {
	switch operation {
	case "backup.create", "backup.snapshot", "jobs.run", "runs.replay", "repository.init", "repository.check", "repository.prune", "retention.apply", "restore.extract", "snapshots.forget", "snapshots.restore", "transfer.run":
		return true
	default:
		return false
	}
}

func (d *Dispatcher) executionIdentity(operation string, p map[string]any) (string, string) {
	jobID := optionalString(p["job_id"])
	repositoryID := optionalString(p["repository_ref"])
	if repositoryID == "" {
		repositoryID = optionalString(p["repository_id"])
	}
	if operation == "jobs.run" && jobID != "" && d.Jobs != nil {
		if job, err := d.Jobs.Get(jobID); err == nil && job != nil && job.Operation.RepositoryRef != nil {
			repositoryID = strings.TrimSpace(*job.Operation.RepositoryRef)
		}
	}
	if operation == "runs.replay" && d.RunStore != nil {
		if source, err := d.RunStore.Get(optionalString(p["run_id"])); err == nil && source != nil {
			jobID = source.JobID
			if source.OperationSpecSnapshot != nil && source.OperationSpecSnapshot.RepositoryRef != nil {
				repositoryID = strings.TrimSpace(*source.OperationSpecSnapshot.RepositoryRef)
			}
		}
	}
	return jobID, repositoryID
}

func (d *Dispatcher) RequestCancellation(requestID string) error {
	if d.Control == nil {
		return nil
	}
	return d.Control.RequestCancel(requestID)
}

func decodePayload(raw json.RawMessage) (map[string]any, error) {
	if len(raw) == 0 {
		return map[string]any{}, nil
	}
	dec := json.NewDecoder(strings.NewReader(string(raw)))
	dec.UseNumber()
	var p map[string]any
	if err := dec.Decode(&p); err != nil {
		return nil, berror.Validation("Service payload must be a JSON object", map[string]any{"reason": err.Error()})
	}
	if p == nil {
		return nil, berror.Validation("Service payload must be a JSON object", nil)
	}
	var trailing any
	if err := dec.Decode(&trailing); !errors.Is(err, io.EOF) {
		return nil, berror.Validation("Service payload contains trailing JSON data", nil)
	}
	return p, nil
}

// Android SAF publication is performed only by the app process after the archive is staged.
// Never persist a successful Go run for an intermediate archive that has not reached its provider.
func safStageOnly(p map[string]any, spec models.BackupSpec) (bool, error) {
	stage, err := boolDefault(p, "saf_stage_only", false)
	if err != nil {
		return false, err
	}
	if !stage {
		return false, nil
	}
	if spec.Destination == nil || !filepath.IsAbs(*spec.Destination) || rcloneops.IsLocation(*spec.Destination) || !spec.Verify {
		return false, berror.Validation("SAF output staging requires a verified archive and a local staging directory", nil)
	}
	if spec.SplitSize != nil {
		return false, berror.Validation("SAF archive staging requires an unsplit archive until provider multipart restore is supported", nil)
	}
	return true, nil
}

func (d *Dispatcher) backupPlan(ctx OperationContext, p map[string]any) (Result, error) {
	emit(ctx, "planning", "Reviewing backup plan.", floatPtr(.15))
	spec, err := backupSpecFromBridge(p, true)
	if err != nil {
		return Result{}, err
	}
	spec.ProviderSources, err = attachProviderSources(ctx, "backup.plan", p)
	if err != nil {
		return Result{}, err
	}
	stageOnly, err := safStageOnly(p, spec)
	if err != nil {
		return Result{}, err
	}
	plan, err := backupops.PlanBackup(spec)
	if err != nil {
		return Result{}, err
	}
	plan.Command = "backup.plan"
	if stageOnly {
		plan.Command = "backup.plan.saf-stage"
		plan.Warnings = append(plan.Warnings, "Provider maximum file size and available capacity are unknown; publication must be verified.")
		for _, stagePath := range []string{*spec.Destination, os.TempDir()} {
			fs, e := validation.ObserveFilesystem(stagePath)
			if e != nil {
				return Result{}, e
			}
			split, _, e := fs.ResolveArchiveSplit(nil)
			if e != nil {
				return Result{}, e
			}
			if split != nil {
				return Result{}, berror.Validation("SAF publication requires an unsplit staging filesystem", nil)
			}
		}
		if plan.TotalBytes > 8*1024*1024*1024 {
			return Result{}, berror.Validation("SAF staging exceeds the 8 GiB source limit", nil)
		}
	}
	tok, err := planToken(plan)
	if err != nil {
		return Result{}, err
	}
	issues := []Issue{}
	for _, w := range plan.Warnings {
		issues = append(issues, warningIssue("plan_warning", w))
	}
	result := success(fmt.Sprintf("Backup plan ready: %d files, %d steps.", plan.TotalFiles, len(plan.Steps)), issues, []Artifact{artifact("backup_plan", "embedded://plan/"+requestID(ctx), tok)})
	result.Metrics = &ResultMetrics{FilesTotal: int64Ptr(plan.TotalFiles), BytesTotal: int64Ptr(plan.TotalBytes)}
	return result, nil
}
func (d *Dispatcher) backupCreate(ctx OperationContext, p map[string]any) (Result, error) {
	spec, err := backupSpecFromBridge(p, false)
	if err != nil {
		return Result{}, err
	}
	spec.ProviderSources, err = attachProviderSources(ctx, "backup.create", p)
	if err != nil {
		return Result{}, err
	}
	stageOnly, err := safStageOnly(p, spec)
	if err != nil {
		return Result{}, err
	}
	plan, err := backupops.PlanBackup(spec)
	if err != nil {
		return Result{}, err
	}
	plan.Command = "backup.plan"
	if stageOnly {
		plan.Command = "backup.plan.saf-stage"
		plan.Warnings = append(plan.Warnings, "Provider maximum file size and available capacity are unknown; publication must be verified.")
		for _, stagePath := range []string{*spec.Destination, os.TempDir()} {
			fs, e := validation.ObserveFilesystem(stagePath)
			if e != nil {
				return Result{}, e
			}
			split, _, e := fs.ResolveArchiveSplit(nil)
			if e != nil {
				return Result{}, e
			}
			if split != nil {
				return Result{}, berror.Validation("SAF publication requires an unsplit staging filesystem", nil)
			}
		}
		if plan.TotalBytes > 8*1024*1024*1024 {
			return Result{}, berror.Validation("SAF staging exceeds the 8 GiB source limit", nil)
		}
	}
	expectedPlanToken, err := planToken(plan)
	if err != nil {
		return Result{}, err
	}
	if err := requirePlanEvidence(p, "backup.create", "plan_request_id", "plan_token", expectedPlanToken); err != nil {
		return Result{}, err
	}
	total := plan.TotalFiles
	emit(ctx, "archiving", "Creating backup archive.", floatPtr(.05))
	runStore := d.RunStore
	if stageOnly {
		runStore = nil
	}
	r, err := backupops.Create(spec, false, backupops.Options{RunStore: runStore, RunID: requestID(ctx), Cancelled: ctx.Cancelled, Progress: func(e backupops.ProgressEvent) {
		var f *float64
		if total > 0 {
			v := float64(e.Files) / float64(total)
			f = &v
		}
		emitDetailed(ctx, e.Stage, fmt.Sprintf("%s: %d files, %d bytes.", title(e.Stage), e.Files, e.Bytes), f, int64Ptr(e.Files), int64Ptr(plan.TotalFiles), int64Ptr(e.Bytes), int64Ptr(plan.TotalBytes))
	}})
	if err != nil {
		if errors.Is(err, backupops.ErrCancelled) || errors.Is(err, context.Canceled) {
			return Result{}, ErrCancelled
		}
		return Result{}, err
	}
	issues := []Issue{}
	for _, x := range r.Errors {
		issues = append(issues, errorIssue("backup_error", x))
	}
	for _, x := range r.Warnings {
		issues = append(issues, warningIssue("backup_warning", x))
	}
	arts := []Artifact{}
	for _, path := range r.ArchivePaths {
		if stageOnly {
			if _, e := os.Lstat(path + ".bkx-parts.json"); e == nil || !os.IsNotExist(e) {
				return Result{}, berror.Validation("SAF publication cannot consume a multipart archive", nil)
			}
		}
		digest := r.Checksums[filepath.Base(path)]
		if digest == "" {
			digest = r.Checksums["archive"]
		}
		item := artifact("backup_archive", path, digest)
		if stageOnly {
			item.Metadata = map[string]string{"saf_stage_only": "true"}
		}
		arts = append(arts, item)
	}
	status := StatusSuccess
	if !r.Success {
		status = "failure"
	}
	word := "failed"
	if r.Success {
		word = "completed"
	}
	out := Result{Status: status, Summary: fmt.Sprintf("Backup %s: %d files, %d bytes written.", word, r.FilesProcessed, r.BytesWritten), Errors: issues, Artifacts: arts}
	if stageOnly && r.Success {
		out.Summary = "Archive staged for Android provider publication; destination verification is pending."
	}
	out.Metrics = &ResultMetrics{DurationMS: int64Ptr(r.DurationMS), FilesTotal: int64Ptr(int64(r.FilesProcessed)), BytesTotal: int64Ptr(r.BytesWritten)}
	return out, nil
}

func (d *Dispatcher) backupSnapshot(ctx OperationContext, p map[string]any) (Result, error) {
	data, err := json.Marshal(p)
	if err != nil {
		return Result{}, berror.Validation("Invalid snapshot backup payload", map[string]any{"reason": err.Error()})
	}
	var spec models.SnapshotBackupSpec
	if err := json.Unmarshal(data, &spec); err != nil {
		return Result{}, berror.Validation("Invalid snapshot backup payload", map[string]any{"reason": err.Error()})
	}
	repositoryRef := optionalString(p["repository_ref"])
	if repositoryRef != "" {
		if strings.TrimSpace(spec.Repository) != "" {
			return Result{}, berror.Validation("snapshot backup accepts repository or repository_ref, not both", nil)
		}
		if d.Repositories == nil {
			return Result{}, berror.Validation("named repository store is unavailable", nil)
		}
		definition, err := d.boundRepository(ctx, repositoryRef)
		if err != nil {
			return Result{}, err
		}
		spec.Repository = definition.Location
		if spec.Engine == "" {
			spec.Engine = definition.Engine
		} else if spec.Engine != definition.Engine {
			return Result{}, berror.Validation("snapshot backup engine does not match named repository", map[string]any{"repository_ref": repositoryRef, "engine": spec.Engine, "repository_engine": definition.Engine})
		}
		if spec.CredentialRef == nil {
			spec.CredentialRef = definition.CredentialRef
		}
	}
	if spec.Engine == "" {
		spec.Engine = models.BackupEngineRestic
	}
	if spec.DryRun {
		plan, err := resticops.PlanBackup(spec)
		if err != nil {
			return Result{}, err
		}
		tok, _ := token(plan)
		return success("Incremental snapshot plan ready.", nil, []Artifact{artifact("snapshot_plan", "embedded://snapshot-plan/"+requestID(ctx), tok)}), nil
	}
	result, err := backupengine.Create(backupengine.Request{
		Engine: spec.Engine, Sources: spec.Sources, Repository: &spec.Repository, CredentialRef: spec.CredentialRef,
		Excludes: spec.Excludes, Includes: spec.Includes, Tags: spec.Tags, Verify: spec.Verify, DryRun: false,
	}, backupengine.Options{RunStore: d.RunStore, RunID: requestID(ctx), Cancelled: ctx.Cancelled, Progress: func(stage string, files, bytes int64) {
		emitDetailed(ctx, stage, fmt.Sprintf("%s: %d files, %d bytes.", title(stage), files, bytes), nil, int64Ptr(files), nil, int64Ptr(bytes), nil)
	}})
	if err != nil {
		if errors.Is(err, resticops.ErrCancelled) {
			return Result{}, ErrCancelled
		}
		return Result{}, err
	}
	issues := []Issue{}
	for _, w := range result.Warnings {
		issues = append(issues, warningIssue("snapshot_warning", w))
	}
	arts := []Artifact{}
	if result.SnapshotID != "" {
		snapshotArtifact := artifact("restic_snapshot", "restic://"+result.Repository+"/snapshots/"+result.SnapshotID, "")
		reused := result.BytesProcessed - result.DataAdded
		if reused < 0 {
			reused = 0
		}
		snapshotArtifact.Metadata = map[string]string{
			"snapshot_id":     result.SnapshotID,
			"files_processed": strconv.FormatInt(result.FilesProcessed, 10),
			"bytes_processed": strconv.FormatInt(result.BytesProcessed, 10),
			"data_added":      strconv.FormatInt(result.DataAdded, 10),
			"bytes_reused":    strconv.FormatInt(reused, 10),
		}
		arts = append(arts, snapshotArtifact)
	}
	out := success(fmt.Sprintf("Restic snapshot %s completed.", result.SnapshotID), issues, arts)
	out.Metrics = &ResultMetrics{DurationMS: int64Ptr(result.DurationMS), FilesTotal: int64Ptr(result.FilesProcessed), BytesTotal: int64Ptr(result.BytesProcessed)}
	return out, nil
}

func (d *Dispatcher) repositoryInit(ctx OperationContext, p map[string]any) (Result, error) {
	data, err := json.Marshal(p)
	if err != nil {
		return Result{}, berror.Validation("Invalid repository init payload", map[string]any{"reason": err.Error()})
	}
	var spec models.RepositoryInitSpec
	if err := json.Unmarshal(data, &spec); err != nil {
		return Result{}, berror.Validation("Invalid repository init payload", map[string]any{"reason": err.Error()})
	}
	repositoryRef := optionalString(p["repository_ref"])
	if repositoryRef != "" {
		if strings.TrimSpace(spec.Repository) != "" {
			return Result{}, berror.Validation("repository init accepts repository or repository_ref, not both", nil)
		}
		if d.Repositories == nil {
			return Result{}, berror.Validation("named repository store is unavailable", nil)
		}
		definition, err := d.boundRepository(ctx, repositoryRef)
		if err != nil {
			return Result{}, err
		}
		spec.Repository = definition.Location
		if spec.Engine == "" {
			spec.Engine = definition.Engine
		} else if spec.Engine != definition.Engine {
			return Result{}, berror.Validation("repository init engine does not match named repository", map[string]any{"repository_ref": repositoryRef})
		}
		if spec.CredentialRef == nil {
			spec.CredentialRef = definition.CredentialRef
		}
	}
	if spec.Engine == "" {
		spec.Engine = models.BackupEngineRestic
	}
	emit(ctx, "preparing", "Initializing Restic repository.", floatPtr(.1))
	result, err := resticops.Init(spec, resticops.Options{})
	if err != nil {
		return Result{}, err
	}
	emit(ctx, "complete", "Restic repository initialized.", floatPtr(1))
	return success("Restic repository initialized at "+result.Repository+".", nil, []Artifact{artifact("restic_repository", result.Repository, "")}), nil
}

func repositoryArtifact(def models.RepositoryDefinition) Artifact {
	metadata := map[string]string{
		"schema_version": strconv.Itoa(def.SchemaVersion),
		"repository_id":  def.RepositoryID,
		"name":           def.Name,
		"engine":         def.Engine,
		"backend":        def.Backend,
		"managed_by_bkx": strconv.FormatBool(def.ManagedByBKX),
		"created_at":     def.CreatedAt,
		"updated_at":     def.UpdatedAt,
	}
	if def.CredentialRef != nil {
		metadata["credential_ref"] = *def.CredentialRef
	}
	if def.Retention != nil {
		if raw, err := json.Marshal(def.Retention); err == nil {
			metadata["retention"] = string(raw)
		}
	}
	return Artifact{Label: "repository", Path: def.Location, Metadata: metadata}
}

func (d *Dispatcher) repositoriesAdd(p map[string]any) (Result, error) {
	if d.Repositories == nil {
		return Result{}, berror.Validation("named repository store is unavailable", nil)
	}
	data, err := json.Marshal(p)
	if err != nil {
		return Result{}, berror.Validation("Invalid repository definition payload", map[string]any{"reason": err.Error()})
	}
	var def models.RepositoryDefinition
	if err := json.Unmarshal(data, &def); err != nil {
		return Result{}, berror.Validation("Invalid repository definition payload", map[string]any{"reason": err.Error()})
	}
	created, err := d.Repositories.Create(def)
	if err != nil {
		return Result{}, err
	}
	return success("Repository "+created.RepositoryID+" saved.", nil, []Artifact{repositoryArtifact(created)}), nil
}

func (d *Dispatcher) repositoriesList() (Result, error) {
	if d.Repositories == nil {
		return Result{}, berror.Validation("named repository store is unavailable", nil)
	}
	items, err := d.Repositories.List()
	if err != nil {
		return Result{}, err
	}
	artifacts := make([]Artifact, 0, len(items))
	for _, item := range items {
		artifacts = append(artifacts, repositoryArtifact(item))
	}
	return success(fmt.Sprintf("%d named repositories.", len(items)), nil, artifacts), nil
}

func (d *Dispatcher) repositoriesShow(p map[string]any) (Result, error) {
	if d.Repositories == nil {
		return Result{}, berror.Validation("named repository store is unavailable", nil)
	}
	id, err := requiredString(p, "repository_id")
	if err != nil {
		return Result{}, err
	}
	item, err := d.Repositories.Get(id)
	if err != nil {
		return Result{}, err
	}
	if item == nil {
		return Result{}, berror.NotFound("Repository not found: "+id, map[string]any{"repository_id": id})
	}
	return success("Repository "+item.RepositoryID+" loaded.", nil, []Artifact{repositoryArtifact(*item)}), nil
}

func (d *Dispatcher) repositoriesRemove(p map[string]any) (Result, error) {
	if d.Repositories == nil {
		return Result{}, berror.Validation("named repository store is unavailable", nil)
	}
	id, err := requiredString(p, "repository_id")
	if err != nil {
		return Result{}, err
	}
	confirm, _ := p["confirm"].(bool)
	if blockers := d.repositoryRemovalBlockers(id); len(blockers) > 0 && !confirm {
		return Result{}, berror.Validation("repository removal would leave saved jobs or schedules dangling", map[string]any{"repository_id": id, "blockers": blockers, "action": "Update or delete the dependent jobs/schedules, or rerun with confirm=true."})
	}
	deleted, err := d.Repositories.Delete(id)
	if err != nil {
		return Result{}, err
	}
	if !deleted {
		return Result{}, berror.NotFound("Repository not found: "+id, map[string]any{"repository_id": id})
	}
	return success("Repository "+id+" removed.", nil, nil), nil
}

func (d *Dispatcher) repositoryRemovalBlockers(repositoryID string) []string {
	blockers := []string{}
	jobsByID := map[string]bool{}
	if d.Jobs != nil {
		jobs, err := d.Jobs.List()
		if err == nil {
			for _, job := range jobs {
				if job.Operation.RepositoryRef != nil && strings.TrimSpace(*job.Operation.RepositoryRef) == repositoryID {
					blockers = append(blockers, "job:"+job.JobID)
					jobsByID[job.JobID] = true
				}
			}
		}
	}
	if d.Schedules != nil {
		schedules, err := d.Schedules.List()
		if err == nil {
			for _, schedule := range schedules {
				if jobsByID[schedule.JobID] {
					blockers = append(blockers, "schedule:"+schedule.ScheduleID)
				}
			}
		}
	}
	sort.Strings(blockers)
	return blockers
}

func (d *Dispatcher) archiveInfo(ctx OperationContext, p map[string]any) (Result, error) {
	identity, err := archiveIdentity(p)
	if err != nil {
		return Result{}, err
	}
	var r archiveio.InfoResult
	if identity.ProviderRef != nil {
		r, err = archiveio.InfoProvider(ctx.ProviderSources[identity.ProviderRef.ID])
	} else {
		materialized, e := materializeArchive(ctx, identity.Path)
		if e != nil {
			return Result{}, e
		}
		defer materialized.Cleanup()
		r, err = archiveio.Info(materialized.Path)
	}
	if err != nil {
		return Result{}, err
	}
	return success(fmt.Sprintf("Archive: %d entries, %d uncompressed bytes, format %s.", r.TotalEntries, r.UncompressedSize, r.Format), nil, []Artifact{archiveBoundArtifact("archive", identity.locator(), "", identity)}), nil
}
func (d *Dispatcher) archiveBrowse(ctx OperationContext, p map[string]any) (Result, error) {
	identity, err := archiveIdentity(p)
	if err != nil {
		return Result{}, err
	}
	page, err := mapping(p, "page", map[string]any{})
	if err != nil {
		return Result{}, err
	}
	size, err := intValueDefault(page, "page_size", 100)
	if err != nil {
		return Result{}, err
	}
	offset := 0
	if v, ok := page["page_token"]; ok && v != nil && fmt.Sprint(v) != "" {
		offset, err = strconv.Atoi(fmt.Sprint(v))
		if err != nil {
			return Result{}, berror.Validation("page_token must be an integer offset", nil)
		}
	}
	var r archiveio.BrowseResult
	if identity.ProviderRef != nil {
		r, err = archiveio.BrowseProvider(ctx.ProviderSources[identity.ProviderRef.ID], archiveio.BrowseOptions{Limit: size, Offset: offset, SortBy: "path", SortOrder: "asc"})
	} else {
		materialized, e := materializeArchive(ctx, identity.Path)
		if e != nil {
			return Result{}, e
		}
		defer materialized.Cleanup()
		r, err = archiveio.Browse(materialized.Path, archiveio.BrowseOptions{Limit: size, Offset: offset, SortBy: "path", SortOrder: "asc"})
	}
	if err != nil {
		return Result{}, err
	}
	arts := []Artifact{}
	for _, e := range r.Entries {
		label := "archive_entry"
		switch e.EntryType {
		case "directory":
			label = "archive_entry_dir"
		case "symlink":
			label = "archive_entry_symlink"
		case "special":
			label = "archive_entry_special"
		}
		sz := e.Size
		mt := max64(0, e.MtimeNS/1_000_000)
		item := archiveBoundArtifact(label, e.Path, "", identity)
		item.SizeBytes = &sz
		item.ModifiedAtEpochMillis = &mt
		arts = append(arts, item)
	}
	next := r.Offset + len(r.Entries)
	if next < r.TotalMatches {
		arts = append(arts, archiveBoundArtifact("archive_next_page", fmt.Sprintf("embedded://archive/page/%d", next), "", identity))
	}
	return success(fmt.Sprintf("Archive page contains %d of %d matching entries (%d bytes).", len(r.Entries), r.TotalMatches, r.TotalSize), nil, arts), nil
}
func (d *Dispatcher) archiveVerify(ctx OperationContext, p map[string]any) (Result, error) {
	identity, err := archiveIdentity(p)
	if err != nil {
		return Result{}, err
	}
	emit(ctx, "verifying", "Preparing archive verification.", floatPtr(.05))
	emit(ctx, "verifying", "Verifying archive structure and contents.", floatPtr(.35))
	if err := checkCancelled(ctx, "archive verification"); err != nil {
		return Result{}, err
	}
	var r archiveio.VerifyResult
	if identity.ProviderRef != nil {
		r, err = archiveio.VerifyProvider(ctx.ProviderSources[identity.ProviderRef.ID])
	} else {
		materialized, e := materializeArchive(ctx, identity.Path)
		if e != nil {
			return Result{}, e
		}
		defer materialized.Cleanup()
		r, err = archiveio.Verify(materialized.Path, []string{"sha256"})
	}
	if err != nil {
		return Result{}, err
	}
	issues := []Issue{}
	for _, x := range r.Warnings {
		issues = append(issues, warningIssue("archive_verify_warning", x))
	}
	for _, x := range r.Errors {
		issues = append(issues, errorIssue("archive_verify_error", x))
	}
	for _, x := range r.FailedEntries {
		issues = append(issues, errorIssue("archive_verification_entry_failed", x))
	}
	status := StatusSuccess
	if !r.Success || !r.StructureValid || !r.ChecksumsValid {
		status = "failure"
	}
	word := "failed"
	if status == StatusSuccess {
		word = "passed"
	}
	return Result{Status: status, Summary: fmt.Sprintf("Archive verification %s; checked %d entries.", word, r.EntriesChecked), Errors: issues, Artifacts: []Artifact{archiveBoundArtifact("archive_verification", identity.locator(), r.ArchiveChecksums["sha256"], identity)}}, nil
}
func (d *Dispatcher) archiveList(ctx OperationContext, p map[string]any) (Result, error) {
	roots, err := stringSliceDefault(p, "roots", []string{})
	if err != nil {
		return Result{}, berror.Validation("archive.list roots must be a list of absolute local paths or rclone:// locations", nil)
	}
	depth, err := intValueDefault(p, "max_depth", 4)
	if err != nil {
		return Result{}, err
	}
	limit, err := intValueDefault(p, "limit", 500)
	if err != nil {
		return Result{}, err
	}
	if depth < 0 {
		depth = 0
	}
	if depth > 8 {
		depth = 8
	}
	if limit < 1 {
		limit = 1
	}
	if limit > 2000 {
		limit = 2000
	}
	seen := map[string]bool{}
	items := []Artifact{}
	addLocal := func(path string) {
		if len(items) >= limit {
			return
		}
		info, e := os.Lstat(path)
		if e != nil || info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() || !looksLikeArchive(path) {
			return
		}
		abs, e := filepath.Abs(path)
		if e != nil || seen[abs] {
			return
		}
		seen[abs] = true
		sz := info.Size()
		if logicalSize, sizeErr := archiveio.LogicalSize(abs); sizeErr == nil {
			sz = logicalSize
		} else if errors.Is(sizeErr, archiveio.ErrPublicationPending) {
			// A journaled compatibility copy may have a visible filename
			// but is not yet a usable archive.
			return
		}
		mt := max64(0, info.ModTime().UnixNano()/1_000_000)
		items = append(items, Artifact{Label: "archive", Path: abs, SizeBytes: &sz, ModifiedAtEpochMillis: &mt})
	}
	addRemote := func(root string) error {
		runtime, runtimeErr := rcloneops.RuntimeFromEnvironment()
		if runtimeErr != nil {
			return runtimeErr
		}
		exists, existsErr := runtime.Exists(context.Background(), root)
		if existsErr != nil {
			return existsErr
		}
		if !exists {
			// A freshly connected cloud provider may not have its BKX folder yet.
			// Treat that as an empty archive library; the first backup creates it.
			return nil
		}
		entries, listErr := runtime.ListRecursive(context.Background(), root, depth, limit-len(items))
		if listErr != nil {
			return listErr
		}
		for _, entry := range entries {
			if len(items) >= limit || !looksLikeArchive(entry.Path) {
				continue
			}
			uri, joinErr := rcloneops.JoinURI(root, entry.Path)
			if joinErr != nil {
				return joinErr
			}
			if seen[uri] {
				continue
			}
			seen[uri] = true
			sz := max64(0, entry.Size)
			mt := max64(0, entry.ModTime.UnixNano()/1_000_000)
			items = append(items, Artifact{Label: "archive", Path: uri, SizeBytes: &sz, ModifiedAtEpochMillis: &mt})
		}
		return nil
	}
	for _, root := range roots {
		if len(items) >= limit {
			break
		}
		if rcloneops.IsLocation(root) {
			if err := checkCancelled(ctx, "remote archive indexing"); err != nil {
				return Result{}, err
			}
			if err := addRemote(root); err != nil {
				return Result{}, fmt.Errorf("index remote archive root: %w", err)
			}
			continue
		}
		if filepath.IsAbs(root) {
			scanArchiveRoot(root, depth, limit, addLocal)
		}
	}
	if d.RunStore != nil {
		records, e := d.RunStore.List(min(limit, 200), "")
		if e != nil {
			return Result{}, e
		}
		for _, r := range records {
			if r.ArchivePath == nil {
				continue
			}
			if rcloneops.IsLocation(*r.ArchivePath) {
				// Remote runs are already covered by a configured remote root when available;
				// do not download or stat them during history reconciliation.
				if !seen[*r.ArchivePath] && looksLikeArchive(*r.ArchivePath) {
					seen[*r.ArchivePath] = true
					items = append(items, Artifact{Label: "archive", Path: *r.ArchivePath})
				}
			} else {
				addLocal(*r.ArchivePath)
			}
		}
	}
	sort.Slice(items, func(i, j int) bool {
		mi, mj := int64(0), int64(0)
		if items[i].ModifiedAtEpochMillis != nil {
			mi = *items[i].ModifiedAtEpochMillis
		}
		if items[j].ModifiedAtEpochMillis != nil {
			mj = *items[j].ModifiedAtEpochMillis
		}
		if mi != mj {
			return mi > mj
		}
		li, lj := strings.ToLower(items[i].Path), strings.ToLower(items[j].Path)
		if li != lj {
			return li < lj
		}
		return items[i].Path < items[j].Path
	})
	return success(fmt.Sprintf("Indexed %d BKX-compatible archives from local storage, configured remotes, and run history.", len(items)), nil, items), nil
}
func (d *Dispatcher) restorePreview(ctx OperationContext, p map[string]any) (Result, error) {
	emit(ctx, "planning", "Reviewing restore safety and collisions.", floatPtr(.05))
	if err := checkCancelled(ctx, "restore preview"); err != nil {
		return Result{}, err
	}
	original, err := restoreSpecFromBridge(p, true)
	if err != nil {
		return Result{}, err
	}
	tok, err := token(restorePlan(restorePreviewTokenSpec(original)))
	if err != nil {
		return Result{}, err
	}
	materialized, err := materializeArchive(ctx, original.Archive)
	if err != nil {
		return Result{}, err
	}
	defer materialized.Cleanup()
	spec := original
	spec.Archive = materialized.Path
	r, err := archiveio.PreviewRestore(spec)
	if err != nil {
		return Result{}, err
	}
	issues := []Issue{}
	for _, x := range r.Warnings {
		issues = append(issues, warningIssue("restore_warning", x))
	}
	if r.ExistingFiles > 0 {
		issues = append(issues, warningIssue("overwrite_collision", fmt.Sprintf("%d selected restore targets already exist.", r.ExistingFiles)))
	}
	arts := []Artifact{artifact("restore_plan", "embedded://plan/"+requestID(ctx), tok)}
	status := StatusSuccess
	if original.Verify {
		vr, e := archiveio.Verify(materialized.Path, []string{"sha256"})
		if e != nil {
			return Result{}, e
		}
		arts = append(arts, artifact("archive_verification", original.Archive, vr.ArchiveChecksums["sha256"]))
		if !vr.Success {
			issues = append(issues, errorIssue("archive_verification_failed", "Archive verification failed during restore preview."))
			status = "failure"
		}
	}
	return Result{Status: status, Summary: fmt.Sprintf("Restore preview: %d files, %d bytes; %d existing targets.", r.TotalFiles, r.TotalSize, r.ExistingFiles), Errors: issues, Artifacts: arts}, nil
}
func (d *Dispatcher) restoreExtract(ctx OperationContext, p map[string]any) (Result, error) {
	original, err := restoreSpecFromBridge(p, false)
	if err != nil {
		return Result{}, err
	}
	expectedPlanToken, err := token(restorePlan(restorePreviewTokenSpec(original)))
	if err != nil {
		return Result{}, err
	}
	if err := requirePlanEvidence(p, "restore.extract", "preview_request_id", "plan_token", expectedPlanToken); err != nil {
		return Result{}, err
	}
	if original.ConfirmOverwrite {
		return Result{}, berror.Validation("restore.extract confirm_overwrite=true means the destructive confirmation is still pending", map[string]any{"confirm_overwrite": true})
	}
	rootSensitive, _ := boolDefault(p, "root_sensitive_confirmation_required", false)
	if (original.Overwrite || rootSensitive) && !hasConfirmationEvidence(p) {
		return Result{}, berror.Validation("restore.extract destructive or root-sensitive destinations require confirmation_evidence from a matching preview", nil)
	}
	materialized, err := materializeArchive(ctx, original.Archive)
	if err != nil {
		return Result{}, err
	}
	defer materialized.Cleanup()
	spec := original
	spec.Archive = materialized.Path
	preview, err := archiveio.PreviewRestore(spec)
	if err != nil {
		return Result{}, err
	}
	total := preview.TotalFiles
	emit(ctx, "verifying", "Checking restore archive before writing files.", floatPtr(.35))
	if err := checkCancelled(ctx, "restore verification"); err != nil {
		return Result{}, err
	}
	r, err := archiveio.ExtractRestoreWithCancellation(spec, func(phase string, files int, bytes int64) {
		var f *float64
		if total > 0 {
			v := float64(files) / float64(total)
			if phase == "verifying" {
				v = .35 + v*.2
			} else if phase == "extracting" {
				v = .55 + v*.4
			}
			f = &v
		}
		filesDone := int64(files)
		filesTotal := int64(total)
		emitDetailed(ctx, phase, fmt.Sprintf("%s: %d of %d files (%d bytes).", title(phase), files, total, bytes), f, &filesDone, &filesTotal, int64Ptr(bytes), int64Ptr(preview.TotalSize))
	}, ctx.Cancelled)
	if err != nil {
		if errors.Is(err, archiveio.ErrPublicationCancelled) && !errors.Is(err, archiveio.ErrPublicationPending) {
			return Result{}, ErrCancelled
		}
		return Result{}, err
	}
	emit(ctx, "publishing", "Restore files published safely.", floatPtr(.95))
	issues := []Issue{}
	for _, x := range r.Warnings {
		issues = append(issues, warningIssue("restore_warning", x))
	}
	for _, x := range r.Errors {
		issues = append(issues, errorIssue("restore_error", x))
	}
	arts := []Artifact{}
	for _, path := range r.RestoredPaths {
		arts = append(arts, artifact("restored_path", path, ""))
	}
	status := StatusSuccess
	word := "completed"
	if !r.Success {
		status = "failure"
		word = "failed"
	}
	return Result{Status: status, Summary: fmt.Sprintf("Restore %s: %d files, %d bytes.", word, r.FilesRestored, r.BytesRestored), Errors: issues, Artifacts: arts}, nil
}
func (d *Dispatcher) transferPlan(ctx OperationContext, p map[string]any) (Result, error) {
	spec, err := transferSpecFromBridge(p, true)
	if err != nil {
		return Result{}, err
	}
	plan, err := transferops.PlanTransfer(spec)
	if err != nil {
		return Result{}, err
	}
	plan.Command = "transfer.plan"
	tok, err := planToken(plan)
	if err != nil {
		return Result{}, err
	}
	issues := []Issue{}
	for _, x := range plan.Warnings {
		issues = append(issues, warningIssue("plan_warning", x))
	}
	return success(fmt.Sprintf("Transfer plan ready: %d files, %d steps.", plan.TotalFiles, len(plan.Steps)), issues, transferPlanArtifacts(plan, requestID(ctx), tok)), nil
}
func (d *Dispatcher) transferRun(ctx OperationContext, p map[string]any) (Result, error) {
	spec, err := transferSpecFromBridge(p, false)
	if err != nil {
		return Result{}, err
	}
	planSpec := spec
	planSpec.DryRun = true
	plan, err := transferops.PlanTransfer(planSpec)
	if err != nil {
		return Result{}, err
	}
	plan.Command = "transfer.plan"
	tok, err := planToken(plan)
	if err != nil {
		return Result{}, err
	}
	if err := requirePlanEvidence(p, "transfer.run", "plan_request_id", "plan_token", tok); err != nil {
		return Result{}, err
	}
	emit(ctx, "transferring", "Starting transfer.", floatPtr(.02))
	r, err := transferops.Run(spec, transferops.Options{RunStore: d.RunStore, RunID: requestID(ctx), Cancelled: ctx.Cancelled, Progress: func(e transferops.ProgressEvent) {
		var f *float64
		if e.TotalFiles > 0 {
			v := float64(e.FilesTransferred) / float64(e.TotalFiles)
			f = &v
		}
		emitDetailed(ctx, "transferring", fmt.Sprintf("Transferred %d of %d files.", e.FilesTransferred, e.TotalFiles), f, int64Ptr(e.FilesTransferred), int64Ptr(e.TotalFiles), int64Ptr(e.BytesTransferred), int64Ptr(e.TotalBytes))
	}})
	if err != nil {
		if errors.Is(err, transferops.ErrCancelled) {
			return Result{}, ErrCancelled
		}
		return Result{}, err
	}
	issues := []Issue{}
	for _, x := range r.Warnings {
		issues = append(issues, warningIssue("transfer_warning", x))
	}
	for _, x := range r.Errors {
		issues = append(issues, errorIssue("transfer_error", x))
	}
	status := StatusSuccess
	if !r.Success || isFalse(r.VerificationPassed) || isFalse(r.ChecksumVerified) {
		status = "failure"
		if isFalse(r.VerificationPassed) || isFalse(r.ChecksumVerified) {
			issues = append(issues, errorIssue("transfer_verification_failed", "Transfer verification did not pass."))
		}
	}
	word := "failed"
	if status == StatusSuccess {
		word = "completed"
	}
	out := Result{Status: status, Summary: fmt.Sprintf("Transfer %s: %d files, %d bytes.", word, r.FilesTransferred, r.BytesTransferred), Errors: issues, Artifacts: []Artifact{}}
	out.Metrics = &ResultMetrics{DurationMS: int64Ptr(r.DurationMS), FilesTotal: int64Ptr(r.FilesTransferred), BytesTotal: int64Ptr(r.BytesTransferred)}
	return out, nil
}

func (d *Dispatcher) filesystemList(ctx OperationContext, p map[string]any) (Result, error) {
	location, err := requiredString(p, "path")
	if err != nil {
		return Result{}, err
	}
	hidden, err := boolDefault(p, "show_hidden", true)
	if err != nil {
		return Result{}, err
	}
	limit, err := intValueDefault(p, "limit", 250)
	if err != nil {
		return Result{}, err
	}
	offset, err := intValueDefault(p, "offset", 0)
	if err != nil {
		return Result{}, err
	}
	if limit <= 0 || limit > 2000 || offset < 0 {
		return Result{}, berror.Validation("filesystem.list has invalid pagination", map[string]any{"limit": limit, "offset": offset})
	}
	snapshot, err := snapshotID(ctx, p)
	if err != nil {
		return Result{}, err
	}
	structured, err := boolDefault(p, dirpage.Field, false)
	if err != nil {
		return Result{}, err
	}
	adaptive, err := boolDefault(p, dirpage.AdaptiveField, false)
	if err != nil {
		return Result{}, err
	}
	replay, err := boolDefault(p, dirpage.ReplayField, false)
	if err != nil {
		return Result{}, err
	}
	projection := ""
	if raw, exists := p[dirpage.ProjectionField]; exists {
		var ok bool
		projection, ok = raw.(string)
		if !ok || projection == "" {
			return Result{}, berror.Validation("Invalid directory projection", nil)
		}
		if _, e := dirsnapshot.ParseProjection(projection); e != nil {
			return Result{}, berror.Validation(e.Error(), nil)
		}
	}
	if (adaptive && (!structured || snapshot == "")) || (!adaptive && (replay || projection != "")) {
		return Result{}, berror.Validation("Adaptive directory requests require structured snapshot metadata", nil)
	}
	pageRequest := dirpage.Request{Path: location, SnapshotID: snapshot, MountIdentity: optionalString(p[privilegedMountBinding]), Hidden: hidden, Limit: limit, Offset: offset, Enabled: structured, Adaptive: adaptive, Replay: replay, Projection: projection}
	if rcloneops.IsLocation(location) {
		if _, ok := p[privilegedMountBinding]; ok {
			return Result{}, berror.Validation("Privileged mount binding cannot be used for a remote", nil)
		}
		if snapshot != "" {
			return d.filesystemSnapshotList(ctx, location, hidden, limit, offset, snapshot, true, pageRequest)
		}
		return d.rcloneFilesystemList(ctx, location, hidden, limit, offset, pageRequest)
	}
	requested := location
	location, err = validation.RequireSafeLocalReadPath(location)
	if err != nil {
		return Result{}, err
	}
	var r fsutil.ListResult
	route := "native"
	identity := optionalString(p[privilegedMountBinding])
	if privilegedMediaPath(requested) || privilegedMediaPath(location) || identity != "" {
		route = "privileged"
		if requested != location || !privilegedMediaPath(location) || len(identity) != 64 {
			return Result{}, berror.Validation("Privileged browsing requires a current mount identity and canonical path", nil)
		}
		if snapshot != "" {
			return d.privilegedSnapshotList(ctx, location, identity, hidden, limit, offset, snapshot, pageRequest)
		}
		mount, rows, e := verifyPrivilegedPath(location, identity, false)
		if e != nil {
			return Result{}, e
		}
		r, err = listPrivilegedMedia(ctx, location, mount, rows, hidden, limit, offset)
		if err != nil {
			return Result{}, err
		}
		mount, rows, e = verifyPrivilegedPath(location, identity, false)
		if e != nil {
			return Result{}, e
		}
		if e = verifyMediaPath(location, mount); e != nil {
			return Result{}, e
		}
		for _, entry := range r.Entries {
			if _, e := observedMediaMount(rows, entry.Path); e != nil {
				return Result{}, berror.Validation("Nested mount changed during browsing; refresh", nil)
			}
		}
	} else {
		if snapshot != "" {
			return d.filesystemSnapshotList(ctx, location, hidden, limit, offset, snapshot, false, pageRequest)
		}
		r, err = fsutil.ListWithCheck(location, hidden, limit, offset, func() error { return checkCancelled(ctx, "listing filesystem") })
	}
	if err != nil {
		return Result{}, err
	}
	arts := []Artifact{}
	for _, e := range r.Entries {
		sz, mt := e.SizeBytes, e.ModifiedAtEpochMillis
		arts = append(arts, Artifact{Label: e.Kind, Path: e.Path, SizeBytes: &sz, ModifiedAtEpochMillis: &mt})
	}
	if err := checkCancelled(ctx, "publishing filesystem listing"); err != nil {
		return Result{}, err
	}
	suffix := ""
	if r.More {
		suffix = " More entries are available."
	}
	return directoryListResult(pageRequest, r.Path, route, r.Limit, r.TotalCount, r.More, fmt.Sprintf("Listed %d of %d entries in %s.%s", len(r.Entries), r.TotalCount, r.Path, suffix), arts)
}

func (d *Dispatcher) rcloneFilesystemList(ctx OperationContext, location string, showHidden bool, limit, offset int, pageRequest dirpage.Request) (Result, error) {
	runtime, err := rcloneops.RuntimeFromEnvironment()
	if err != nil {
		return Result{}, berror.External("rclone remote browser is unavailable", map[string]any{"dependency": "rclone", "reason": err.Error()})
	}
	if err := checkCancelled(ctx, "listing remote"); err != nil {
		return Result{}, err
	}
	commandCtx, cancel := listcancel.Context(ctx.Cancelled, 2*time.Minute)
	defer cancel()
	entries, err := runtime.ListDirectory(commandCtx, location)
	if cancelled := checkCancelled(ctx, "listing remote"); cancelled != nil {
		return Result{}, cancelled
	}
	if err != nil {
		return Result{}, berror.WrapExternal("listing rclone remote", location, "rclone", err)
	}
	filtered := make([]rcloneops.Entry, 0, len(entries))
	for i, entry := range entries {
		if i%32 == 0 {
			if err := checkCancelled(ctx, "listing remote"); err != nil {
				return Result{}, err
			}
		}
		if !showHidden && strings.HasPrefix(entry.Name, ".") {
			continue
		}
		filtered = append(filtered, entry)
	}
	if offset > len(filtered) {
		offset = len(filtered)
	}
	end := offset + limit
	if end > len(filtered) {
		end = len(filtered)
	}
	page := filtered[offset:end]
	arts := make([]Artifact, 0, len(page))
	for _, entry := range page {
		uri, joinErr := rcloneops.JoinListingChildURI(location, entry.Path, entry.Name)
		if joinErr != nil {
			return Result{}, berror.WrapExternal("normalizing rclone entry", location, "rclone", joinErr)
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
		arts = append(arts, Artifact{Label: kind, Path: uri, SizeBytes: &size, ModifiedAtEpochMillis: modified})
	}
	suffix := ""
	if err := checkCancelled(ctx, "publishing remote listing"); err != nil {
		return Result{}, err
	}
	if end < len(filtered) {
		suffix = " More entries are available."
	}
	return directoryListResult(pageRequest, location, "remote", limit, len(filtered), end < len(filtered), fmt.Sprintf("Listed %d of %d remote entries.%s", len(page), len(filtered), suffix), arts)
}

func (d *Dispatcher) filesystemMkdir(ctx OperationContext, p map[string]any) (Result, error) {
	parent, err := requiredString(p, "path")
	if err != nil {
		return Result{}, err
	}
	name, err := requiredString(p, "name")
	if err != nil {
		return Result{}, err
	}
	if !rcloneops.IsLocation(parent) {
		return Result{}, berror.Validation("filesystem.mkdir currently supports rclone destinations only", map[string]any{"path": parent})
	}
	runtime, err := rcloneops.RuntimeFromEnvironment()
	if err != nil {
		return Result{}, berror.External("rclone remote browser is unavailable", map[string]any{"dependency": "rclone", "reason": err.Error()})
	}
	if err := checkCancelled(ctx, "creating remote folder"); err != nil {
		return Result{}, err
	}
	commandCtx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	child, err := runtime.Mkdir(commandCtx, parent, name)
	if err != nil {
		return Result{}, berror.WrapExternal("creating rclone folder", parent, "rclone", err)
	}
	return success("Remote folder created.", nil, []Artifact{{Label: "directory", Path: child}}), nil
}

func (d *Dispatcher) filesystemStat(ctx OperationContext, p map[string]any) (Result, error) {
	location, err := requiredString(p, "path")
	if err != nil {
		return Result{}, err
	}
	if rcloneops.IsLocation(location) {
		if _, ok := p[privilegedMountBinding]; ok {
			return Result{}, berror.Validation("Privileged mount binding cannot be used for a remote", nil)
		}
		if _, ok := p["privileged_mount_write"]; ok {
			return Result{}, berror.Validation("Privileged mount write check cannot be used for a remote", nil)
		}
		runtime, runtimeErr := rcloneops.RuntimeFromEnvironment()
		if runtimeErr != nil {
			return Result{}, berror.External("rclone remote browser is unavailable", map[string]any{"dependency": "rclone", "reason": runtimeErr.Error()})
		}
		if err := checkCancelled(ctx, "stating remote"); err != nil {
			return Result{}, err
		}
		commandCtx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		entry, statErr := runtime.Stat(commandCtx, location)
		if statErr != nil {
			return Result{}, berror.WrapExternal("stating rclone remote path", location, "rclone", statErr)
		}
		canonical, canonicalErr := rcloneops.CanonicalURI(location)
		if canonicalErr != nil {
			return Result{}, berror.Validation("invalid rclone remote path", map[string]any{"reason": canonicalErr.Error()})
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
		return success(fmt.Sprintf("Remote %s: %s, %d bytes.", entry.Name, kind, entry.Size), nil, []Artifact{{Label: kind, Path: canonical, SizeBytes: &size, ModifiedAtEpochMillis: modified}}), nil
	}
	requested := location
	location, err = validation.RequireSafeLocalReadPath(location)
	if err != nil {
		return Result{}, err
	}
	var e fsutil.Entry
	metadata := map[string]string{"max_file_bytes_state": "unknown", "preserve_posix_metadata": "unknown"}
	identity := optionalString(p[privilegedMountBinding])
	write, err := boolDefault(p, "privileged_mount_write", false)
	if err != nil {
		return Result{}, err
	}
	if privilegedMediaPath(requested) || privilegedMediaPath(location) || identity != "" || write {
		if requested != location || !privilegedMediaPath(location) || len(identity) != 64 {
			return Result{}, berror.Validation("Privileged selection requires a current mount identity and canonical path", nil)
		}
		mount, _, checkErr := verifyPrivilegedPath(location, identity, write)
		if checkErr != nil {
			return Result{}, checkErr
		}
		f, openErr := openMediaPath(location, mount, false)
		if openErr != nil {
			return Result{}, openErr
		}
		defer f.Close()
		if fs, probeErr := validation.ObserveFilesystemFD(int(f.Fd())); probeErr == nil {
			metadata = fs.Metadata()
		}
		e, err = descriptorEntry(f, location)
		if err != nil {
			return Result{}, err
		}
		if e.Kind != "file" && e.Kind != "directory" || write && e.Kind != "directory" {
			return Result{}, berror.Validation("Unsupported privileged selection kind", nil)
		}
		if write {
			if checkErr = syscall.Access(fmt.Sprintf("/proc/self/fd/%d", f.Fd()), routeWrite|routeSearch); checkErr != nil {
				return Result{}, checkErr
			}
		}
		if _, _, checkErr = verifyPrivilegedPath(location, identity, write); checkErr != nil {
			return Result{}, checkErr
		}
		if checkErr = verifyMediaPath(location, mount); checkErr != nil {
			return Result{}, checkErr
		}
	} else {
		e, err = fsutil.Stat(location)
		if fs, probeErr := validation.ObserveFilesystem(location); probeErr == nil {
			metadata = fs.Metadata()
		}
	}
	if err != nil {
		return Result{}, err
	}
	sz, mt := e.SizeBytes, e.ModifiedAtEpochMillis
	return success(fmt.Sprintf("%s: %s, %d bytes, mode %04o, uid %d, gid %d.", e.Path, e.Kind, e.SizeBytes, e.Mode, e.UID, e.GID), nil, []Artifact{{Label: e.Kind, Path: e.Path, SizeBytes: &sz, ModifiedAtEpochMillis: &mt, Metadata: metadata}}), nil
}

func (d *Dispatcher) storage(_ map[string]any) (Result, error) {
	arts := []Artifact{}
	for _, c := range d.StorageLocations {
		if info, err := os.Stat(c.Path); err == nil && info != nil {
			item := artifact(c.Label, c.Path, "")
			item.Metadata = storageMetadata(c.Path)
			arts = append(arts, item)
		}
	}
	priv := "app"
	if os.Geteuid() == 0 {
		priv = "root"
	}
	return success(fmt.Sprintf("Discovered %d direct filesystem locations with %s privileges.", len(arts), priv), nil, arts), nil
}
func (d *Dispatcher) runsList(p map[string]any) (Result, error) {
	if d.RunStore == nil {
		return Result{}, berror.Validation("Run history is not configured for this service dispatcher", nil)
	}
	limit, err := intValueDefault(p, "limit", 20)
	if err != nil {
		return Result{}, err
	}
	if limit <= 0 {
		return Result{}, berror.Validation("Run list limit must be greater than zero", map[string]any{"limit": limit})
	}
	op := optionalString(p["operation"])
	pageToken := optionalString(p["page_token"])
	page, err := d.RunStore.ListPage(limit, op, pageToken)
	if err != nil {
		return Result{}, err
	}
	arts := []Artifact{}
	for _, r := range page.Records {
		arts = append(arts, runRecordArtifact(r))
	}
	arts = append(arts, Artifact{Label: "run_history_page", Path: "embedded://runs/page", Metadata: map[string]string{
		"next_page_token": page.NextPageToken,
		"total":           fmt.Sprintf("%d", page.Total),
		"limit":           fmt.Sprintf("%d", limit),
		"operation":       op,
	}})
	return success(fmt.Sprintf("%d BKX runs available.", page.Total), nil, arts), nil
}
func (d *Dispatcher) runsShow(p map[string]any) (Result, error) {
	if d.RunStore == nil {
		return Result{}, berror.Validation("Run history is not configured for this service dispatcher", nil)
	}
	id := optionalString(p["run_id"])
	if id == "" {
		id = optionalString(p["target_request_id"])
	}
	if id == "" {
		return Result{}, berror.Validation("runs.show requires run_id or target_request_id", nil)
	}
	r, err := d.RunStore.Get(id)
	if err != nil {
		return Result{}, err
	}
	if r == nil {
		return Result{}, berror.NotFound("Run not found: "+id, map[string]any{"run_id": id})
	}
	return success(fmt.Sprintf("Run %s: %s is %s.", r.RunID, r.Operation, r.Status), nil, []Artifact{runRecordArtifact(*r)}), nil
}

func runRecordArtifact(record models.RunRecord) Artifact {
	safe := redactedRunRecord(record)
	raw, _ := json.Marshal(safe)
	metadata := map[string]string{
		"run_id":       record.RunID,
		"operation":    record.Operation,
		"status":       record.Status,
		"phase":        record.Phase,
		"job_id":       record.JobID,
		"job_revision": fmt.Sprintf("%d", record.JobRevision),
		"started_at":   record.StartedAt,
		"privacy":      "redacted_paths",
		"replayable":   fmt.Sprintf("%t", runstore.IsReplayable(record)),
		"run_json":     string(raw),
	}
	if record.CompletedAt != nil {
		metadata["completed_at"] = *record.CompletedAt
	}
	if marker, ok := record.SpecSnapshot["_saved_job_execution_override"].(bool); ok && marker {
		metadata["execution_override"] = "true"
	}
	return Artifact{Label: "run", Path: "embedded://runs/" + record.RunID, Metadata: metadata}
}

func redactedRunRecord(record models.RunRecord) models.RunRecord {
	copy := record
	copy.SourcePaths = redactStringSlice(record.SourcePaths)
	copy.DestinationPath = redactStringPtr(record.DestinationPath)
	copy.ArchivePath = redactStringPtr(record.ArchivePath)
	copy.SpecSnapshot = redactMap(record.SpecSnapshot)
	if record.OperationSpecSnapshot != nil {
		spec := *record.OperationSpecSnapshot
		spec.Parameters = redactMap(spec.Parameters)
		copy.OperationSpecSnapshot = &spec
	}
	return copy
}

func redactStringPtr(value *string) *string {
	if value == nil {
		return nil
	}
	redacted := redactPathLike(*value)
	return &redacted
}

func redactStringSlice(values []string) []string {
	out := make([]string, 0, len(values))
	for _, value := range values {
		out = append(out, redactPathLike(value))
	}
	return out
}

func redactMap(values map[string]any) map[string]any {
	if values == nil {
		return nil
	}
	out := map[string]any{}
	for key, value := range values {
		switch typed := value.(type) {
		case string:
			out[key] = redactPathLike(typed)
		case []string:
			out[key] = redactStringSlice(typed)
		case []any:
			items := make([]any, 0, len(typed))
			for _, item := range typed {
				if text, ok := item.(string); ok {
					items = append(items, redactPathLike(text))
				} else if nested, ok := item.(map[string]any); ok {
					items = append(items, redactMap(nested))
				} else {
					items = append(items, item)
				}
			}
			out[key] = items
		case map[string]any:
			out[key] = redactMap(typed)
		default:
			out[key] = value
		}
	}
	return out
}

func redactPathLike(value string) string {
	trimmed := strings.TrimSpace(value)
	if strings.HasPrefix(trimmed, "/") {
		base := filepath.Base(filepath.Clean(trimmed))
		if base == "." || base == string(filepath.Separator) || base == "" {
			return "/…"
		}
		return "/…/" + base
	}
	if strings.HasPrefix(strings.ToLower(trimmed), "rclone://") {
		return "rclone://…"
	}
	return value
}

// A multi-source request uses only "sources". This is deliberately fail-closed
// on older Android runtimes which require a singular source object.
func backupBridgeSources(p map[string]any) ([]string, error) {
	const maxSources = 128
	_, singular := p["source"]
	multi, plural := p["sources"]
	var values []any
	if plural {
		var ok bool
		values, ok = multi.([]any)
		if singular || !ok || len(values) == 0 || len(values) > maxSources {
			return nil, berror.Validation("Choose a nonempty bounded source list, not both source and sources", nil)
		}
	} else {
		one, err := mapping(p, "source", nil)
		if err != nil {
			return nil, err
		}
		values = []any{one}
	}
	paths := make([]string, 0, len(values))
	seen := make(map[string]bool)
	for _, value := range values {
		source, ok := value.(map[string]any)
		if !ok {
			return nil, berror.Validation("Each backup source must be an object", nil)
		}
		ref, err := providerRef(source)
		if err != nil {
			return nil, err
		}
		if ref != nil {
			continue
		}
		if plural {
			// Never interpret conflicting aliases or a non-string alias as a different source.
			primary, hasPrimary := source["path"]
			legacy, hasLegacy := source["staged_path"]
			if hasPrimary && hasLegacy && (optionalString(primary) == "" || optionalString(primary) != optionalString(legacy)) {
				return nil, berror.Validation("Conflicting backup source paths", nil)
			}
			for _, alias := range []string{"path", "staged_path"} {
				if v, exists := source[alias]; exists {
					if path, ok := v.(string); !ok || path == "" || strings.TrimSpace(path) != path {
						return nil, berror.Validation("Invalid backup source path", nil)
					}
				}
			}
		}
		path, err := stringAlias(source, "path", "staged_path")
		if err != nil {
			return nil, err
		}
		if plural && (!filepath.IsAbs(path) || strings.ContainsRune(path, 0)) {
			return nil, berror.Validation("Backup sources require absolute filesystem paths", nil)
		}
		key := filepath.Clean(path)
		if seen[key] {
			return nil, berror.Validation("Duplicate backup source path", nil)
		}
		seen[key] = true
		paths = append(paths, path)
	}
	return paths, nil
}

func backupSpecFromBridge(p map[string]any, dry bool) (models.BackupSpec, error) {
	sources, err := backupBridgeSources(p)
	if err != nil {
		return models.BackupSpec{}, err
	}
	dest, err := mapping(p, "destination", nil)
	if err != nil {
		return models.BackupSpec{}, err
	}
	filters, err := mapping(p, "filters", map[string]any{})
	if err != nil {
		return models.BackupSpec{}, err
	}
	archive, err := mapping(p, "archive", map[string]any{})
	if err != nil {
		return models.BackupSpec{}, err
	}
	split, err := mapping(archive, "split", map[string]any{})
	if err != nil {
		return models.BackupSpec{}, err
	}
	verification, err := mapping(archive, "verification", map[string]any{})
	if err != nil {
		return models.BackupSpec{}, err
	}
	follow, err := boolDefault(filters, "follow_symlinks", false)
	if err != nil {
		return models.BackupSpec{}, err
	}
	if follow {
		return models.BackupSpec{}, berror.Validation("BKX Android does not follow symbolic links; root backups skip links to stay inside the selected source tree", nil)
	}
	dst, err := stringAlias(dest, "path", "staged_directory_path")
	if err != nil {
		return models.BackupSpec{}, err
	}
	algorithm := optionalString(archive["compression"])
	if algorithm == "" {
		algorithm = "gzip"
	}
	level, err := intValueDefault(archive, "compression_level", 3)
	if err != nil {
		return models.BackupSpec{}, err
	}
	var splitSize *int64
	enabled, _ := boolDefault(split, "enabled", false)
	if enabled && split["chunk_size_bytes"] != nil {
		v, e := int64Value(split["chunk_size_bytes"])
		if e != nil {
			return models.BackupSpec{}, e
		}
		splitSize = &v
	}
	verify, _ := boolDefault(verification, "verify_after_create", true)
	includes, err := stringSliceDefault(filters, "include_patterns", []string{})
	if err != nil {
		return models.BackupSpec{}, err
	}
	excludes, err := stringSliceDefault(filters, "exclude_patterns", []string{})
	if err != nil {
		return models.BackupSpec{}, err
	}
	name := optionalString(archive["archive_name"])
	var namePtr *string
	if name != "" {
		namePtr = &name
	}
	return models.BackupSpec{Sources: sources, Destination: &dst, ArchiveName: namePtr, Excludes: excludes, Includes: includes, SplitSize: splitSize, Compression: models.CompressionProfile{Algorithm: strings.ToLower(algorithm), Level: level}, Verify: verify, DryRun: dry, SkipSymlinks: true}, nil
}
func restoreSpecFromBridge(p map[string]any, dry bool) (models.RestoreSpec, error) {
	archive, err := requiredString(p, "archive")
	if err != nil {
		return models.RestoreSpec{}, err
	}
	dest := optionalString(p["destination_path"])
	if dest == "" {
		if m, ok := p["destination"].(map[string]any); ok {
			dest = optionalString(m["staged_directory_path"])
		}
	}
	var destPtr *string
	if dest != "" {
		destPtr = &dest
	}
	paths, err := stringSliceDefault(p, "paths", []string{})
	if err != nil {
		return models.RestoreSpec{}, err
	}
	overwrite, _ := boolDefault(p, "overwrite", false)
	verify, _ := boolDefault(p, "verify", true)
	fresh, _ := boolDefault(p, "fresh_dir", true)
	confirm, _ := boolDefault(p, "confirm_overwrite", false)
	if !dry && confirm {
		return models.RestoreSpec{}, berror.Validation("restore.extract confirm_overwrite=true means the destructive confirmation is still pending", map[string]any{"confirm_overwrite": true})
	}
	return models.RestoreSpec{Archive: archive, Destination: destPtr, Paths: paths, Overwrite: overwrite, Verify: verify, DryRun: dry, FreshDir: fresh, ConfirmOverwrite: confirm}, nil
}

func transferPlanArtifacts(plan transferops.Plan, requestID, token string) []Artifact {
	planArtifact := artifact("transfer_plan", "embedded://plan/"+requestID, token)
	planArtifact.Metadata = map[string]string{
		"plan_request_id": requestID,
		"plan_token":      token,
		"mappings_count":  strconv.FormatInt(plan.TotalFiles, 10),
		"mappings_more":   strconv.FormatBool(plan.MappingsMore),
	}
	artifacts := []Artifact{planArtifact}
	for index, mapping := range plan.Mappings {
		if index >= 250 {
			break
		}
		label := "transfer_mapping"
		if mapping.Directory {
			label = "transfer_directory_mapping"
		}
		item := artifact(label, mapping.Destination, "")
		size := mapping.SizeBytes
		item.SizeBytes = &size
		item.Metadata = map[string]string{
			"source":            mapping.Source,
			"destination":       mapping.Destination,
			"relative_path":     mapping.RelativePath,
			"action":            mapping.Action,
			"source_label":      filepath.Base(mapping.Source),
			"destination_label": filepath.Base(mapping.Destination),
			"plan_request_id":   requestID,
		}
		if mapping.Directory {
			item.Metadata["directory"] = "true"
		}
		artifacts = append(artifacts, item)
	}
	if plan.MappingsMore {
		item := artifact("transfer_mapping_truncated", "embedded://plan/"+requestID+"/mappings", "")
		item.Metadata = map[string]string{"plan_request_id": requestID, "mappings_more": "true"}
		artifacts = append(artifacts, item)
	}
	return artifacts
}

func transferSpecFromBridge(p map[string]any, dry bool) (models.TransferSpec, error) {
	raw, ok := p["sources"].([]any)
	if !ok || len(raw) == 0 {
		return models.TransferSpec{}, berror.Validation("transfer sources must be a non-empty list", nil)
	}
	sources := []string{}
	for _, item := range raw {
		m, ok := item.(map[string]any)
		if !ok {
			return models.TransferSpec{}, berror.Validation("source endpoint must be an object", nil)
		}
		loc, err := requiredString(m, "location")
		if err != nil {
			return models.TransferSpec{}, err
		}
		declaredRemote, _ := boolDefault(m, "remote", false)
		actualRemote := validation.IsRemoteLocation(loc)
		if declaredRemote != actualRemote {
			return models.TransferSpec{}, berror.Validation("source endpoint remote flag does not match its location", map[string]any{"location": loc})
		}
		sources = append(sources, loc)
	}
	destMap, err := mapping(p, "destination", nil)
	if err != nil {
		return models.TransferSpec{}, err
	}
	dest, err := requiredString(destMap, "location")
	if err != nil {
		return models.TransferSpec{}, err
	}
	declaredRemote, _ := boolDefault(destMap, "remote", false)
	if declaredRemote != validation.IsRemoteLocation(dest) {
		return models.TransferSpec{}, berror.Validation("destination endpoint remote flag does not match its location", map[string]any{"location": dest})
	}
	direction := optionalString(p["mode"])
	if direction == "" {
		direction = optionalString(p["direction"])
	}
	if direction == "" {
		direction = "push"
	}
	deleteExtraneous, _ := boolDefault(p, "delete_extraneous_on_sync", false)
	syncDeleteLimit, err := intValueDefault(p, "sync_delete_limit", 0)
	if err != nil {
		return models.TransferSpec{}, err
	}
	verify, _ := boolDefault(p, "verify", true)
	overwrite, _ := boolDefault(p, "overwrite", false)
	checksum := optionalString(p["checksum"])
	var checksumPtr *string
	if checksum != "" {
		checksumPtr = &checksum
	}
	if policies, _ := mapping(p, "policies", nil); policies != nil {
		symlink := optionalString(policies["symlink"])
		special := optionalString(policies["special_file"])
		if symlink != "" && symlink != "block" {
			return models.TransferSpec{}, berror.Validation("transfer symlink policy must be block until safe preserve/skip semantics are implemented", map[string]any{"symlink": symlink})
		}
		if special != "" && special != "block" {
			return models.TransferSpec{}, berror.Validation("transfer special file policy must be block until safe preserve/skip semantics are implemented", map[string]any{"special_file": special})
		}
	}
	return validation.ValidateTransferSpec(models.TransferSpec{Sources: sources, Destination: dest, Direction: direction, Verify: verify, Checksum: checksumPtr, DryRun: dry, Overwrite: overwrite, DeleteExtraneousOnSync: deleteExtraneous, SyncDeleteLimit: syncDeleteLimit})
}

func archivePath(p map[string]any) (string, error) {
	identity, err := archiveIdentity(p)
	if err != nil {
		return "", err
	}
	return identity.Path, nil
}
func restorePreviewTokenSpec(spec models.RestoreSpec) models.RestoreSpec {
	spec.DryRun = true
	spec.Overwrite = false
	spec.ConfirmOverwrite = false
	return spec
}

func restorePlan(spec models.RestoreSpec) map[string]any {
	steps := []map[string]any{}
	if spec.Verify {
		steps = append(steps, map[string]any{"step_type": "verify", "description": "Verify archive before restore", "source": spec.Archive, "destination": nil, "files_affected": 1, "bytes_affected": nil, "details": map[string]any{}, "warnings": []string{}})
	}
	var dest any = nil
	if spec.Destination != nil {
		dest = *spec.Destination
	}
	steps = append(steps, map[string]any{"step_type": "restore", "description": "Extract from " + filepath.Base(spec.Archive), "source": spec.Archive, "destination": dest, "files_affected": nil, "bytes_affected": nil, "details": map[string]any{"full_restore": len(spec.Paths) == 0, "selected_paths": spec.Paths, "overwrite": spec.Overwrite, "fresh_dir": spec.FreshDir, "confirm_overwrite": spec.ConfirmOverwrite, "requires_confirmation": false}, "warnings": []string{}})
	return map[string]any{"command": "restore.preview", "dry_run": true, "steps": steps, "total_files": nil, "total_bytes": nil, "warnings": []string{}}
}

func materializeArchive(ctx OperationContext, source string) (remotearchive.Materialized, error) {
	if !rcloneops.IsLocation(source) {
		clean, err := validation.RequireSafeLocalReadPath(source)
		if err != nil {
			return remotearchive.Materialized{}, err
		}
		return remotearchive.Acquire(context.Background(), clean, remotearchive.Options{})
	}
	emit(ctx, "downloading", "Downloading remote archive for local verification.", floatPtr(.1))
	return remotearchive.Acquire(context.Background(), source, remotearchive.Options{
		Cancelled: ctx.Cancelled,
		Progress: func(p remotearchive.Progress) {
			var fraction *float64
			if p.BytesTotal > 0 {
				v := .1 + (.2 * float64(p.BytesDone) / float64(p.BytesTotal))
				fraction = &v
			}
			emitDetailed(ctx, "downloading", fmt.Sprintf("Downloading remote archive: %d of %d parts.", p.FilesDone, p.FilesTotal), fraction, int64Ptr(p.FilesDone), int64Ptr(p.FilesTotal), int64Ptr(p.BytesDone), int64Ptr(p.BytesTotal))
		},
	})
}

type archiveRequestIdentity struct {
	ProviderRef *providerstream.Ref
	ID          string
	Label       string
	Path        string
}

func archiveIdentity(p map[string]any) (archiveRequestIdentity, error) {
	m, err := mapping(p, "archive", nil)
	if err != nil {
		return archiveRequestIdentity{}, err
	}
	ref, err := providerRef(m)
	if err != nil {
		return archiveRequestIdentity{}, err
	}
	if ref != nil {
		id := optionalString(m["archive_id"])
		if id == "" {
			id = "provider:" + ref.ID
		}
		return archiveRequestIdentity{ID: id, Label: ref.Name, ProviderRef: ref}, nil
	}
	path, err := stringAlias(m, "path", "staged_path")
	if err != nil {
		return archiveRequestIdentity{}, err
	}
	id := optionalString(m["archive_id"])
	if id == "" {
		id = "archive:" + path
	}
	label := optionalString(m["display_name"])
	return archiveRequestIdentity{ID: id, Label: label, Path: path}, nil
}

func (a archiveRequestIdentity) locator() string {
	if a.ProviderRef != nil {
		return "embedded://provider/" + a.ProviderRef.ID
	}
	return a.Path
}
func archiveBoundArtifact(label, path, digest string, identity archiveRequestIdentity) Artifact {
	item := artifact(label, path, digest)
	item.Metadata = map[string]string{
		"archive_id":   identity.ID,
		"archive_path": identity.locator(),
	}
	if identity.Label != "" {
		item.Metadata["archive_label"] = identity.Label
	}
	return item
}

func requirePlanEvidence(p map[string]any, operation, requestField, tokenField, expected string) error {
	if expected == "" {
		return berror.Validation(operation+" could not derive a stable preview token", nil)
	}
	requestID := optionalString(p[requestField])
	if requestID == "" {
		return berror.Validation(operation+" requires "+requestField+" from the matching preview request", map[string]any{"field": requestField})
	}
	supplied := optionalString(p[tokenField])
	if supplied == "" {
		return berror.Validation(operation+" requires "+tokenField+" from the matching preview artifact", map[string]any{"field": tokenField})
	}
	if !strings.EqualFold(supplied, expected) {
		return berror.Validation(operation+" preview token does not match the current request payload", map[string]any{"field": tokenField, "preview_request_id": requestID})
	}
	return nil
}

func hasConfirmationEvidence(p map[string]any) bool {
	evidence, err := mapping(p, "confirmation_evidence", nil)
	if err != nil || evidence == nil {
		return false
	}
	accepted, _ := boolDefault(p, "destructive_confirmation_accepted", false)
	return accepted && optionalString(evidence["phrase"]) != "" && optionalString(evidence["draft_fingerprint"]) != "" && optionalString(evidence["plan_token"]) != "" && strings.EqualFold(optionalString(evidence["plan_token"]), optionalString(p["plan_token"]))
}

func success(summary string, issues []Issue, arts []Artifact) Result {
	if issues == nil {
		issues = []Issue{}
	}
	if arts == nil {
		arts = []Artifact{}
	}
	return Result{Status: StatusSuccess, Summary: summary, Errors: issues, Artifacts: arts}
}
func storageMetadata(path string) map[string]string {
	metadata := map[string]string{}
	policy, err := validation.InspectLocalPathPolicy(path)
	if err != nil {
		metadata["usable_for_direct_file_access"] = "false"
		metadata["unavailable_reason"] = err.Error()
		return metadata
	}
	metadata["canonical_path"] = policy.CleanPath
	metadata["root_sensitive"] = strconv.FormatBool(policy.RootSensitive)
	metadata["usable_for_direct_file_access"] = strconv.FormatBool(policy.RestrictedReason == "")
	if policy.RestrictedReason != "" {
		metadata["unavailable_reason"] = policy.RestrictedReason
	}
	metadata["effective_uid"] = strconv.Itoa(os.Geteuid())
	metadata["max_file_bytes_state"] = "unknown"
	metadata["preserve_posix_metadata"] = "unknown"
	if policy.RestrictedReason == "" {
		if fs, e := validation.ObserveFilesystem(path); e == nil {
			for k, v := range fs.Metadata() {
				metadata[k] = v
			}
		}
	}
	return metadata
}

func artifact(label, path, digest string) Artifact {
	a := Artifact{Label: label, Path: path}
	if digest != "" {
		a.SHA256 = &digest
	}
	return a
}
func errorIssue(code, msg string) Issue {
	return Issue{Code: code, Message: msg, Action: "Review the operation details and retry."}
}
func warningIssue(code, msg string) Issue {
	return Issue{Code: code, Message: msg, Action: "Review this warning before continuing."}
}
func requestID(ctx OperationContext) string {
	id := strings.TrimSpace(ctx.RequestID)
	if id == "" {
		return "service"
	}
	return id
}
func emit(ctx OperationContext, phase, msg string, f *float64) {
	emitDetailed(ctx, phase, msg, f, nil, nil, nil, nil)
}

func emitDetailed(ctx OperationContext, phase, msg string, f *float64, filesDone, filesTotal, bytesDone, bytesTotal *int64) {
	if ctx.Progress == nil {
		return
	}
	if f != nil {
		v := *f
		if v < 0 {
			v = 0
		}
		if v > 1 {
			v = 1
		}
		f = &v
	}
	ctx.Progress(Progress{
		RunID: requestID(ctx), JobID: strings.TrimSpace(ctx.JobID),
		Phase: phase, Message: msg, Progress: f,
		FilesDone: filesDone, FilesTotal: filesTotal,
		BytesDone: bytesDone, BytesTotal: bytesTotal,
	})
}
func checkCancelled(ctx OperationContext, phase string) error {
	if ctx.Cancelled != nil && ctx.Cancelled() {
		return fmt.Errorf("%w during %s", ErrCancelled, phase)
	}
	return nil
}
func floatPtr(v float64) *float64 { return &v }
func int64Ptr(v int64) *int64     { return &v }
func max64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}
func min(a, b int) int {
	if a < b {
		return a
	}
	return b
}
func isFalse(v *bool) bool { return v != nil && !*v }
func title(s string) string {
	parts := strings.Fields(strings.ReplaceAll(s, "_", " "))
	for i, p := range parts {
		if p != "" {
			parts[i] = strings.ToUpper(p[:1]) + p[1:]
		}
	}
	return strings.Join(parts, " ")
}
func mapping(p map[string]any, key string, def map[string]any) (map[string]any, error) {
	v, ok := p[key]
	if !ok || v == nil {
		if def != nil {
			return def, nil
		}
		return nil, berror.Validation(key+" must be an object", nil)
	}
	m, ok := v.(map[string]any)
	if !ok {
		return nil, berror.Validation(key+" must be an object", nil)
	}
	return m, nil
}
func requiredString(p map[string]any, key string) (string, error) {
	s, ok := p[key].(string)
	if !ok || strings.TrimSpace(s) == "" {
		return "", berror.Validation(key+" must be a non-empty string", nil)
	}
	return strings.TrimSpace(s), nil
}
func stringAlias(p map[string]any, primary, legacy string) (string, error) {
	if s := optionalString(p[primary]); s != "" {
		return s, nil
	}
	return requiredString(p, legacy)
}
func optionalString(v any) string {
	if v == nil {
		return ""
	}
	s, ok := v.(string)
	if !ok {
		return ""
	}
	return strings.TrimSpace(s)
}
func boolDefault(p map[string]any, key string, def bool) (bool, error) {
	v, ok := p[key]
	if !ok || v == nil {
		return def, nil
	}
	b, ok := v.(bool)
	if !ok {
		return false, berror.Validation(key+" must be a boolean", nil)
	}
	return b, nil
}
func intValueDefault(p map[string]any, key string, def int) (int, error) {
	v, ok := p[key]
	if !ok || v == nil {
		return def, nil
	}
	i, err := int64Value(v)
	return int(i), err
}
func int64Value(v any) (int64, error) {
	switch x := v.(type) {
	case json.Number:
		i, err := x.Int64()
		if err != nil {
			return 0, berror.Validation("Expected integer", nil)
		}
		return i, nil
	case float64:
		if x != float64(int64(x)) {
			return 0, berror.Validation("Expected integer", nil)
		}
		return int64(x), nil
	case int:
		return int64(x), nil
	case int64:
		return x, nil
	default:
		return 0, berror.Validation("Expected integer", map[string]any{"value": fmt.Sprint(v)})
	}
}
func stringSliceDefault(p map[string]any, key string, def []string) ([]string, error) {
	v, ok := p[key]
	if !ok || v == nil {
		return append([]string(nil), def...), nil
	}
	raw, ok := v.([]any)
	if !ok {
		return nil, berror.Validation(key+" must be a list of strings", nil)
	}
	out := []string{}
	for _, item := range raw {
		s, ok := item.(string)
		if !ok {
			return nil, berror.Validation(key+" must be a list of strings", nil)
		}
		if s != "" {
			out = append(out, s)
		}
	}
	return out, nil
}
func planToken(value any) (string, error) {
	raw, err := json.Marshal(value)
	if err != nil {
		return "", err
	}
	var generic map[string]any
	if err := json.Unmarshal(raw, &generic); err != nil {
		return "", err
	}
	delete(generic, "timing_estimate")
	return token(generic)
}

func token(value any) (string, error) {
	var buf strings.Builder
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(value); err != nil {
		return "", err
	}
	canonical := strings.TrimSuffix(buf.String(), "\n")
	sum := sha256.Sum256([]byte(canonical))
	return hex.EncodeToString(sum[:]), nil
}
func looksLikeArchive(path string) bool {
	name := strings.ToLower(filepath.Base(path))
	for _, suffix := range []string{".bakery", ".zip", ".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tar.xz", ".txz"} {
		if strings.HasSuffix(name, suffix) {
			return true
		}
	}
	return false
}
func scanArchiveRoot(root string, depth, limit int, add func(string)) {
	info, err := os.Lstat(root)
	if err != nil || info.Mode()&os.ModeSymlink != 0 {
		return
	}
	if info.Mode().IsRegular() {
		add(root)
		return
	}
	type node struct {
		path  string
		depth int
	}
	stack := []node{{root, 0}}
	visited := 0
	cap := limit * 20
	if cap < 1000 {
		cap = 1000
	}
	for len(stack) > 0 && visited < cap {
		n := stack[len(stack)-1]
		stack = stack[:len(stack)-1]
		entries, err := os.ReadDir(n.path)
		if err != nil {
			continue
		}
		for _, entry := range entries {
			visited++
			if visited >= cap {
				break
			}
			path := filepath.Join(n.path, entry.Name())
			li, err := os.Lstat(path)
			if err != nil || li.Mode()&os.ModeSymlink != 0 {
				continue
			}
			if li.Mode().IsRegular() {
				add(path)
			} else if li.IsDir() && n.depth < depth {
				stack = append(stack, node{path, n.depth + 1})
			}
		}
	}
}
func pythonFloatNumber(value float64) json.Number {
	raw := strconv.FormatFloat(value, 'g', -1, 64)
	if !strings.ContainsAny(raw, ".eE") {
		raw += ".0"
	}
	return json.Number(raw)
}

func pythonISO(raw string) string {
	t, err := time.Parse(time.RFC3339Nano, raw)
	if err != nil {
		return raw
	}
	t = t.Truncate(time.Microsecond)
	base := t.Format("2006-01-02T15:04:05")
	if ns := t.Nanosecond(); ns != 0 {
		base += fmt.Sprintf(".%06d", ns/1000)
	}
	_, offset := t.Zone()
	sign := "+"
	if offset < 0 {
		sign = "-"
		offset = -offset
	}
	return fmt.Sprintf("%s%s%02d:%02d", base, sign, offset/3600, (offset%3600)/60)
}

func defaultStorageLocations() []StorageLocation {
	return []StorageLocation{{"shared-storage", "/storage/emulated/0"}, {"termux-files", "/data/data/com.termux/files"}, {"termux-home", "/data/data/com.termux/files/home"}, {"termux-storage", "/data/data/com.termux/files/home/storage"}, {"termux-prefix", "/data/data/com.termux/files/usr"}, {"data-adb", "/data/adb"}, {"app-data", "/data/user/0"}, {"removable-storage", "/mnt/media_rw"}}
}
