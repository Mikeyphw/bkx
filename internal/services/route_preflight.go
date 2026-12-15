package services

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"syscall"

	"bkx/internal/berror"
	"bkx/internal/fsutil"
	"bkx/internal/models"
	"bkx/internal/rcloneops"
	"bkx/internal/resticops"
	"bkx/internal/runstore"
	"bkx/internal/validation"
)

// A route probe does not execute the requested operation, create a run, or
// acquire an execution lease. Root eligibility is limited to local access.
const routePreflightOperation = "storage.route_preflight"
const routeBindingField = "_bkx_route_binding"
const (
	routeRead   = 4
	routeWrite  = 2
	routeSearch = 1
)

type routePath struct {
	Path                                 string
	Access                               int
	Recursive, AllowMissing, Destination bool
	Includes, Excludes                   []string
	Bakery                               bool
}
type routeRequirements struct {
	Paths      []routePath
	References []any
}

func (r *routeRequirements) add(path string, access int, recursive, missing, destination bool) {
	if path != "" {
		r.Paths = append(r.Paths, routePath{Path: path, Access: access, Recursive: recursive, AllowMissing: missing, Destination: destination})
	}
}
func (r *routeRequirements) sources(paths []string, recursive bool) {
	for _, p := range paths {
		r.add(p, routeRead, recursive, false, false)
	}
}
func (r *routeRequirements) bakerySources(b models.BackupSpec) error {
	inc, exc, err := validation.ValidatePatternSets(b.Includes, b.Excludes)
	if err != nil {
		return err
	}
	for _, p := range b.Sources {
		r.Paths = append(r.Paths, routePath{Path: p, Access: routeRead, Recursive: true, Bakery: true, Includes: inc, Excludes: exc})
	}
	return nil
}
func (r *routeRequirements) repository(path string, write, missing bool) error {
	if !filepath.IsAbs(path) && !rcloneops.IsLocation(path) {
		return berror.Validation("Repository route requires an absolute path or rclone URI", nil)
	}
	p, err := resticops.NormalizeRepository(path)
	if err != nil {
		return err
	}
	access := routeRead
	if write {
		access |= routeWrite
	}
	r.add(p, access, false, missing, write)
	// Restic commands may acquire repository locks even for read operations.
	if !missing && !rcloneops.IsLocation(p) {
		r.add(filepath.Join(p, "locks"), routeWrite, false, true, true)
	}
	return nil
}
func (d *Dispatcher) routeRepository(r *routeRequirements, p map[string]any, write, missing bool) error {
	a, ref, err := d.repositoryAccess(p)
	if err != nil {
		return err
	}
	if ref != "" {
		def, e := d.Repositories.Resolve(ref)
		if e != nil {
			return e
		}
		if def.Location != a.Repository {
			return berror.Validation("Repository changed during route resolution", nil)
		}
		r.References = append(r.References, def)
	}
	return r.repository(a.Repository, write, missing)
}
func (d *Dispatcher) savedRouteRequirements(r *routeRequirements, spec models.OperationSpecV2) error {
	r.References = append(r.References, spec)
	data, err := json.Marshal(spec.Parameters)
	if err != nil {
		return err
	}
	switch spec.Operation {
	case "backup.create":
		var b models.BackupSpec
		if err = json.Unmarshal(data, &b); err != nil {
			return err
		}
		if err := r.bakerySources(b); err != nil {
			return err
		}
		if b.Destination != nil {
			r.add(*b.Destination, routeWrite, false, true, true)
		}
	case "backup.snapshot":
		var b models.SnapshotBackupSpec
		if err = json.Unmarshal(data, &b); err != nil {
			return err
		}
		r.sources(b.Sources, len(b.Includes) == 0 && len(b.Excludes) == 0)
		if spec.RepositoryRef != nil {
			if d.Repositories == nil {
				return berror.Validation("Named repository store unavailable", nil)
			}
			def, e := d.Repositories.Resolve(*spec.RepositoryRef)
			if e != nil {
				return e
			}
			if b.Repository != "" && b.Repository != def.Location {
				return berror.Validation("Conflicting saved repository", nil)
			}
			r.References = append(r.References, def)
			b.Repository = def.Location
		}
		return r.repository(b.Repository, true, false)
	case "transfer.run":
		var t models.TransferSpec
		if err = json.Unmarshal(data, &t); err != nil {
			return err
		}
		r.sources(t.Sources, true)
		r.add(t.Destination, routeWrite, false, true, true)
	default:
		return berror.Validation("Unsupported saved operation for route probe", nil)
	}
	return nil
}

// Resolve actual storage operands; never interpret archive member names, snapshot
// filters, labels, arbitrary JSON keys or credentials as device paths.
func (d *Dispatcher) operationRouteRequirements(op string, p map[string]any) (routeRequirements, error) {
	var r routeRequirements
	var err error
	if _, err := providerRefs(op, p); err != nil {
		return r, err
	}
	switch op {
	case "filesystem.list", "filesystem.stat":
		var path string
		path, err = requiredString(p, "path")
		access := 0
		if op == "filesystem.list" {
			access = routeRead
		}
		write := false
		if op == "filesystem.stat" && err == nil {
			write, err = boolDefault(p, "privileged_mount_write", false)
			if write {
				access = routeWrite | routeSearch
			}
		}
		r.add(path, access, false, false, write)
	case "archive.info", "archive.browse", "archive.verify":
		var a archiveRequestIdentity
		a, err = archiveIdentity(p)
		r.add(a.Path, routeRead, false, false, false)
	case "archive.list":
		var roots []string
		roots, err = stringSliceDefault(p, "roots", nil)
		for _, path := range roots {
			r.add(path, routeRead, false, true, false)
		}
	case "backup.plan", "backup.create":
		var b models.BackupSpec
		b, err = backupSpecFromBridge(p, op == "backup.plan")
		if err == nil {
			if err := r.bakerySources(b); err != nil {
				return r, err
			}
			if b.Destination != nil {
				r.add(*b.Destination, routeWrite, false, true, true)
			}
		}
	case "restore.preview", "restore.extract":
		var s models.RestoreSpec
		s, err = restoreSpecFromBridge(p, op == "restore.preview")
		if err == nil {
			r.add(s.Archive, routeRead, false, false, false)
			if s.Destination != nil {
				r.add(*s.Destination, routeWrite, false, true, true)
			} else {
				cwd, e := os.Getwd()
				if e != nil {
					return r, e
				}
				r.add(cwd, routeWrite, false, false, true)
			}
		}
	case "transfer.plan", "transfer.run":
		var t models.TransferSpec
		t, err = transferSpecFromBridge(p, op == "transfer.plan")
		if err == nil {
			r.sources(t.Sources, true)
			r.add(t.Destination, routeWrite, false, true, true)
		}
	case "backup.snapshot":
		var sources, includes, excludes []string
		sources, err = stringSliceDefault(p, "sources", nil)
		if err == nil {
			includes, err = stringSliceDefault(p, "includes", nil)
		}
		if err == nil {
			excludes, err = stringSliceDefault(p, "excludes", nil)
		}
		if err == nil {
			r.sources(sources, len(includes) == 0 && len(excludes) == 0)
			err = d.routeRepository(&r, p, true, false)
		}
	case "repository.init":
		err = d.routeRepository(&r, p, true, true)
	case "repository.check", "snapshots.list", "snapshots.browse", "snapshots.show", "snapshots.diff":
		err = d.routeRepository(&r, p, false, false)
	case "repository.prune", "snapshots.forget":
		err = d.routeRepository(&r, p, true, false)
	case "snapshots.restore":
		err = d.routeRepository(&r, p, false, false)
		if err == nil {
			var target string
			target, err = requiredString(p, "target")
			r.add(target, routeWrite, false, true, true)
		}
	case "retention.apply":
		if d.Repositories == nil {
			return r, berror.Validation("Named repository store unavailable", nil)
		}
		var id string
		id, err = requiredString(p, "repository_id")
		if err == nil {
			var def models.RepositoryDefinition
			def, err = d.Repositories.Resolve(id)
			if err == nil {
				r.References = append(r.References, def)
				err = r.repository(def.Location, true, false)
			}
		}
	case "jobs.plan", "jobs.run":
		var job *models.SavedJob
		job, err = d.resolveSavedJob(p)
		if err == nil {
			r.References = append(r.References, job)
			var spec models.OperationSpecV2
			spec, err = applyOperationExecutionOverrides(job.Operation, p["overrides"], optionalString(p["repository_ref"]))
			if err == nil {
				var proofs []any
				spec, proofs, _, err = resolveSavedStorage(job, p, spec)
				if err == nil {
					r.References = append(r.References, proofs...)
					err = d.savedRouteRequirements(&r, spec)
				}
			}
		}
	case "runs.replay":
		if d.RunStore == nil {
			return r, berror.Validation("Run history unavailable", nil)
		}
		var id string
		id, err = requiredString(p, "run_id")
		if err == nil {
			source, e := d.RunStore.Get(id)
			if e != nil {
				return r, e
			}
			if source == nil || !runstore.IsReplayable(*source) {
				return r, berror.Validation("Historical run is not replayable", nil)
			}
			r.References = append(r.References, source)
			spec, e := runstore.ReplayOperation(*source)
			if e != nil {
				return r, e
			}
			spec, err = applyOperationExecutionOverrides(spec, p["overrides"], optionalString(p["repository_ref"]))
			if err == nil {
				err = d.savedRouteRequirements(&r, spec)
			}
		}
	default: // No local storage operation: never infer root from CRUD payloads.
	}
	return r, err
}
func routeBinding(op string, p map[string]any, r routeRequirements) (string, error) {
	copy := make(map[string]any, len(p))
	for k, v := range p {
		if k != routeBindingField {
			copy[k] = v
		}
	}
	raw, err := json.Marshal([]any{op, copy, r})
	if err != nil {
		return "", err
	}
	hash := sha256.Sum256(raw)
	return hex.EncodeToString(hash[:]), nil
}
func routeLocalPath(p routePath) (string, bool, error) {
	if validation.IsContentURI(p.Path) {
		return "", false, berror.Validation("Provider content must use Android staging", nil)
	}
	if validation.IsRemoteLocation(p.Path) {
		if !rcloneops.IsLocation(p.Path) {
			return "", false, berror.Validation("Unsupported storage URI", nil)
		}
		return "", false, nil
	}
	if !filepath.IsAbs(p.Path) || strings.ContainsRune(p.Path, '\x00') {
		return "", false, berror.Validation("Route preflight requires absolute local paths", nil)
	}
	for _, part := range strings.Split(filepath.ToSlash(p.Path), "/") {
		if part == ".." {
			return "", false, berror.Validation("Traversal is not a storage route", nil)
		}
	}
	readPath, err := validation.RequireSafeLocalReadPath(p.Path)
	if err != nil {
		return "", false, err
	}
	policy, err := validation.InspectLocalPathPolicy(p.Path)
	if err != nil {
		return "", false, err
	}
	if p.Destination {
		if _, err = validation.RequireSafeLocalWriteDestination(p.Path); err != nil {
			return "", false, err
		}
		canonical, e := validation.CanonicalLocalPath(p.Path)
		if e != nil {
			return "", false, e
		}
		if _, e = validation.RequireSafeLocalWriteDestination(canonical); e != nil {
			return "", false, e
		}
	}
	resolvedPolicy, e := validation.InspectLocalPathPolicy(readPath)
	if e != nil {
		return "", false, e
	}
	return readPath, policy.RootSensitive || policy.SharedRestricted || policy.CleanPath == "/" || resolvedPolicy.RootSensitive || resolvedPolicy.SharedRestricted, nil
}
func routePermission(err error) bool {
	return errors.Is(err, syscall.EACCES) || errors.Is(err, syscall.EPERM)
}

// Never create a replacement mountpoint when removable storage disappeared.
func routeMountBoundary(path string) string {
	parts := strings.Split(strings.TrimPrefix(path, "/"), "/")
	n := 0
	switch {
	case parts[0] == "sdcard":
		n = 1
	case len(parts) >= 2 && parts[0] == "storage":
		n = 2
		if parts[1] == "emulated" || parts[1] == "self" {
			n = 3
		}
	case len(parts) >= 3 && parts[0] == "mnt" && parts[1] == "media_rw":
		n = 3
	}
	if n == 0 || len(parts) < n {
		return ""
	}
	return "/" + strings.Join(parts[:n], "/")
}
func probeRoutePath(ctx OperationContext, path string, p routePath) error {
	candidate := path
	boundary := routeMountBoundary(path)
	for {
		if err := checkCancelled(ctx, "storage route preflight"); err != nil {
			return err
		}
		info, err := os.Stat(candidate)
		if err != nil {
			if errors.Is(err, fs.ErrNotExist) && p.AllowMissing {
				if candidate == boundary {
					return err
				}
				if !p.Destination {
					return nil
				}
				parent := filepath.Dir(candidate)
				if parent == candidate {
					return err
				}
				candidate = parent
				continue
			}
			return err
		}
		if p.Destination {
			canonical, e := filepath.EvalSymlinks(candidate)
			if e != nil {
				return e
			}
			if _, e = validation.RequireSafeLocalWriteDestination(canonical); e != nil {
				return e
			}
		}
		if candidate != path && !info.IsDir() {
			return syscall.ENOTDIR
		}
		mode := p.Access
		if p.Bakery && info.Mode().IsRegular() && !fsutil.SourceMemberSelected(filepath.Base(candidate), false, p.Includes, p.Excludes) {
			mode = 0
		}
		if info.IsDir() && mode != 0 {
			mode |= routeSearch
		}
		if err = syscall.Access(candidate, uint32(mode)); err != nil {
			return err
		}
		if p.Destination && !info.IsDir() {
			if err := syscall.Access(filepath.Dir(candidate), routeWrite|routeSearch); err != nil {
				return err
			}
		}
		if p.Recursive && info.IsDir() {
			return filepath.WalkDir(candidate, func(item string, entry fs.DirEntry, walkErr error) error {
				if err := checkCancelled(ctx, "storage route traversal"); err != nil {
					return err
				}
				if walkErr != nil {
					return walkErr
				}
				if entry.Type()&os.ModeSymlink != 0 || (!entry.IsDir() && !entry.Type().IsRegular()) {
					return nil
				}
				mode := routeRead
				if p.Bakery && !entry.IsDir() {
					rel, err := filepath.Rel(filepath.Dir(candidate), item)
					if err != nil {
						return err
					}
					if !fsutil.SourceMemberSelected(filepath.ToSlash(rel), false, p.Includes, p.Excludes) {
						return nil
					}
				}
				if entry.IsDir() {
					mode |= routeSearch
				}
				return syscall.Access(item, uint32(mode))
			})
		}
		return nil
	}
}
func (d *Dispatcher) storageRoutePreflight(ctx OperationContext, p map[string]any) (Result, error) {
	if err := checkCancelled(ctx, "preparing storage route preflight"); err != nil {
		return Result{}, err
	}
	op, err := requiredString(p, "operation")
	if err != nil {
		return Result{}, err
	}
	if op == routePreflightOperation {
		return Result{}, berror.Validation("Nested route probe is not permitted", nil)
	}
	payload, err := mapping(p, "payload", nil)
	if err != nil {
		return Result{}, err
	}
	if _, present := payload[savedStorageResolutionField]; present && (ctx.Owner != "android" || (op != "jobs.run" && op != "jobs.plan")) {
		return Result{}, storageResolutionError("Saved storage resolution is reserved for app-owned saved jobs")
	}
	if _, ok := payload[routeBindingField]; ok {
		return Result{}, berror.Validation("Reserved storage route binding", nil)
	}
	if err := checkCancelled(ctx, "resolving storage route requirements"); err != nil {
		return Result{}, err
	}
	r, err := d.operationRouteRequirements(op, payload)
	if err != nil {
		return Result{}, err
	}
	if err := checkCancelled(ctx, "binding storage route"); err != nil {
		return Result{}, err
	}
	binding, err := routeBinding(op, payload, r)
	if err != nil {
		return Result{}, err
	}
	type resolved struct {
		path        string
		sensitive   bool
		requirement routePath
	}
	var paths []resolved
	// Check every policy before considering root: denial must not conceal an
	// invalid URI or protected write target elsewhere in the request.
	for _, p := range r.Paths {
		if err := checkCancelled(ctx, "resolving storage route paths"); err != nil {
			return Result{}, err
		}
		path, sensitive, err := routeLocalPath(p)
		if err != nil {
			return Result{}, err
		}
		if path != "" {
			paths = append(paths, resolved{path, sensitive, p})
		}
	}
	rootRequired := false
	for _, p := range paths {
		if err := checkCancelled(ctx, "probing storage route paths"); err != nil {
			return Result{}, err
		}
		if p.sensitive && os.Geteuid() != 0 {
			rootRequired = true
			continue
		}
		if privilegedMediaPath(p.path) || privilegedMediaPath(p.requirement.Path) {
			if p.path != p.requirement.Path {
				return Result{}, berror.Validation("Privileged removable paths must be canonical", nil)
			}
			identity := ""
			if op == "filesystem.list" || op == "filesystem.stat" {
				identity = optionalString(payload[privilegedMountBinding])
				if len(identity) != 64 {
					return Result{}, berror.Validation("Privileged browsing requires a current mount identity", nil)
				}
			}
			if _, _, err := verifyPrivilegedPath(p.path, identity, p.requirement.Destination); err != nil {
				return Result{}, err
			}
		}
		err := probeRoutePath(ctx, p.path, p.requirement)
		if err != nil {
			if errors.Is(err, ErrCancelled) {
				return Result{}, err
			}
			var typed *berror.Error
			if errors.As(err, &typed) {
				return Result{}, err
			}
			if routePermission(err) && os.Geteuid() != 0 {
				rootRequired = true
				continue
			}
			if errors.Is(err, fs.ErrNotExist) {
				return Result{}, berror.NotFound("Selected local path does not exist", nil)
			}
			if errors.Is(err, syscall.EROFS) {
				return Result{}, berror.Validation("Selected destination is read-only", nil)
			}
			if routePermission(err) {
				return Result{}, berror.Permission("Selected local path remains inaccessible", nil)
			}
			return Result{}, berror.WrapExternal("checking local storage access", "", "go-os", err)
		}

	}
	if err := checkCancelled(ctx, "publishing storage route preflight"); err != nil {
		return Result{}, err
	}
	decision := "local"
	if rootRequired {
		decision = "root"
	}
	return success("Storage route preflight completed.", nil, []Artifact{{Label: "storage_route_preflight", Path: "embedded://storage/route", Metadata: map[string]string{"decision": decision, "operation": op, "binding": binding}}}), nil
}

// Compare each identity again at its point of consumption. The caller uses the
// returned value, not another lookup after the check.
func routeReferenceMatches(ctx OperationContext, value any) error {
	if ctx.route == nil {
		return nil
	}
	for _, ref := range ctx.route.References {
		if reflect.DeepEqual(ref, value) {
			return nil
		}
	}
	return berror.Validation("Storage reference changed after preflight; preview again", nil)
}
func (d *Dispatcher) boundRepository(ctx OperationContext, id string) (models.RepositoryDefinition, error) {
	def, err := d.Repositories.Resolve(id)
	if err != nil {
		return def, err
	}
	return def, routeReferenceMatches(ctx, def)
}
