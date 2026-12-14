package services

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"

	"bkx/internal/berror"
	"bkx/internal/models"
	"bkx/internal/storageguard"
)

const savedStorageResolutionField = "saved_storage_resolutions"

type savedStorageResolution struct {
	Path string `json:"path"`
	Root string `json:"root,omitempty"`
}

var savedOutputDir = regexp.MustCompile(`^export-[a-f0-9]{32}$`)
var savedInputDir = regexp.MustCompile(`^item-[0-9]+-[a-f0-9]{32}$`)

func storageResolutionError(message string) error { return berror.Validation(message, nil) }
func legacyUnstableSavedPath(value string) bool {
	p := filepath.Clean(value)
	// Match the reserved directory itself as well as any child. Normalize before matching.
	bounded := strings.TrimRight(p, "/") + "/"
	if strings.Contains(bounded, "/bkx/provider-staging/") || strings.Contains(bounded, "/bkx-provider-output/") || strings.Contains(bounded, "/bkx/requests/") || p == "/mnt/media_rw" || strings.HasPrefix(p, "/mnt/media_rw/") {
		return true
	}
	if strings.HasPrefix(p, "/storage/") {
		root := strings.ToLower(strings.Split(strings.TrimPrefix(p, "/storage/"), "/")[0])
		return root != "emulated" && root != "self" && root != "sdcard0" && root != "sdcard"
	}
	return false
}
func rejectUnstableSavedPaths(spec models.OperationSpecV2) error {
	if runtime.GOOS != "android" {
		return nil
	}
	vals := []string{optionalString(spec.Parameters["destination"])}
	switch sources := spec.Parameters["sources"].(type) {
	case []any:
		for _, v := range sources {
			vals = append(vals, optionalString(v))
		}
	case []string:
		vals = append(vals, sources...)
	}
	for _, v := range vals {
		if legacyUnstableSavedPath(v) {
			return storageResolutionError("Saved removable or staging path has no durable identity; edit and reselect the location")
		}
	}
	return nil
}

// Resolves a reviewed saved revision, never arbitrary parameter overrides. The Android
// app is the owner of the OS grant and volume UUID observation. Native validates the
// exact roster, private staging shape, path containment and live mount evidence.
func resolveSavedStorage(job *models.SavedJob, p map[string]any, operation models.OperationSpecV2) (models.OperationSpecV2, []any, bool, error) {
	refs, err := models.SavedStorageReferences(job.Operation)
	if err != nil {
		return operation, nil, false, err
	}
	if err = rejectUnstableSavedPaths(job.Operation); err != nil {
		return operation, nil, false, err
	}
	raw, provided := p[savedStorageResolutionField]
	if len(refs) == 0 {
		if provided {
			return operation, nil, false, storageResolutionError("Unexpected saved storage resolutions")
		}
		actual, e := models.SavedStorageReferences(operation)
		if e != nil || len(actual) > 0 {
			return operation, nil, false, storageResolutionError("Execution overrides cannot introduce saved storage identities")
		}
		if e = rejectUnstableSavedPaths(operation); e != nil {
			return operation, nil, false, e
		}
		return operation, nil, false, nil
	}
	if !provided || hasExecutionOverrides(p) || (runtime.GOOS == "android" && os.Geteuid() == 0) {
		return operation, nil, false, storageResolutionError("Saved storage requires fresh app-owned resolution; overrides and root fallback are not supported")
	}
	rev, e := optionalPositiveInt64(p, "expected_revision")
	if e != nil || rev != job.Revision {
		return operation, nil, false, storageResolutionError("Saved storage revision changed; resolve the current job again")
	}
	b, e := json.Marshal(raw)
	if e != nil {
		return operation, nil, false, e
	}
	if len(b) > 1024*1024 {
		return operation, nil, false, storageResolutionError("Saved storage resolution exceeds budget")
	}
	var resolved map[string]savedStorageResolution
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	if e = dec.Decode(&resolved); e != nil || len(resolved) != len(refs) {
		return operation, nil, false, storageResolutionError("Saved storage resolution roster differs")
	}
	var proofs []any
	stageOnly := false
	volumeDestination := false
	replacements := map[string]string{}
	paths := map[string]bool{}
	for _, r := range refs {
		v, ok := resolved[r.Value]
		if !ok || !filepath.IsAbs(v.Path) || filepath.Clean(v.Path) != v.Path || paths[v.Path] {
			return operation, nil, false, storageResolutionError("Invalid or duplicate saved storage path")
		}
		paths[v.Path] = true
		canonical, e := filepath.EvalSymlinks(v.Path)
		if e != nil || canonical != v.Path {
			return operation, nil, false, storageResolutionError("Resolved saved storage path disappeared or changed")
		}
		var guardPath string
		if r.Provider {
			if v.Root != "" {
				return operation, nil, false, storageResolutionError("Provider resolution cannot claim a volume root")
			}
			if r.Destination {
				if !savedOutputDir.MatchString(filepath.Base(v.Path)) || filepath.Base(filepath.Dir(v.Path)) != "bkx-provider-output" {
					return operation, nil, false, storageResolutionError("Invalid private provider output lease")
				}
				stageOnly = true
				guardPath = v.Path
			} else {
				lease := filepath.Dir(v.Path)
				if !savedInputDir.MatchString(filepath.Base(lease)) || !strings.HasSuffix(filepath.Dir(lease), "/bkx/provider-staging") {
					return operation, nil, false, storageResolutionError("Invalid private provider input lease")
				}
				guardPath = lease
			}
		} else {
			if filepath.Dir(v.Root) != "/storage" || legacyUnstableSavedPath(v.Root) == false || v.Root == "/storage/emulated" || filepath.Join(v.Root, r.Relative) != v.Path {
				return operation, nil, false, storageResolutionError("Resolved volume path does not match its relative identity")
			}
			guardPath = v.Root
			if r.Destination {
				volumeDestination = true
			}
		}
		proof, e := storageguard.SavedPathProof(guardPath, v.Path, !r.Provider)
		if e != nil {
			return operation, nil, false, storageResolutionError("Saved storage mount or path changed; reselect the location")
		}
		proofs = append(proofs, proof)
		replacements[r.Value] = v.Path
	}
	params, e := cloneParameters(operation.Parameters)
	if e != nil {
		return operation, nil, false, e
	}
	if source, ok := params["sources"].([]any); ok {
		for i, v := range source {
			if s, ok := v.(string); ok {
				if value, found := replacements[s]; found {
					source[i] = value
				}
			}
		}
		params["sources"] = source
	}
	if s, ok := params["destination"].(string); ok {
		if value, found := replacements[s]; found {
			params["destination"] = value
		}
	}
	operation.Parameters = params
	if volumeDestination && operation.Operation == "transfer.run" {
		for _, source := range optionalSavedSources(params["sources"]) {
			if strings.Contains(source, "://") {
				return operation, nil, false, storageResolutionError("Remote transfer to saved removable storage requires a descriptor-bound writer; use a local transfer or reselect storage interactively")
			}
		}
	}
	if stageOnly {
		operation.Parameters["verify"] = true
		if operation.Parameters["split_size"] != nil {
			return operation, nil, false, storageResolutionError("Saved SAF output requires an unsplit archive")
		}
	}
	return operation, proofs, stageOnly, nil
}

func verifySavedStagePlan(spec models.BackupSpec, total int64) error {
	if total > 8*1024*1024*1024 {
		return storageResolutionError("Saved SAF backup exceeds staging limit")
	}
	if spec.Destination == nil || !spec.Verify || spec.SplitSize != nil {
		return fmt.Errorf("invalid saved SAF stage plan")
	}
	return nil
}

func optionalSavedSources(raw any) []string {
	var out []string
	switch v := raw.(type) {
	case []string:
		return v
	case []any:
		for _, item := range v {
			if s, ok := item.(string); ok {
				out = append(out, s)
			}
		}
	}
	return out
}
