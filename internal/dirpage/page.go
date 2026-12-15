// Package dirpage defines the opt-in filesystem.list pagination wire contract.
// Human-readable summaries are presentation only and may contain arbitrary names.
package dirpage

import "fmt"

const Field = "directory_page_metadata"
const AdaptiveField = "directory_adaptive_pages"
const ProjectionField = "directory_projection"
const ReplayField = "directory_replay"

// Request binds the metadata to the original operation, not a display path.
type Request struct {
	Path, SnapshotID, MountIdentity string
	Hidden                          bool
	Limit, Offset                   int
	Enabled                         bool
	Adaptive, Replay                bool
	Projection                      string
}

// Page is emitted only for opted-in successful directory listings. Version 1 is
// independent of the frozen bridge envelope version. ResolvedPath describes the
// enumerated directory; it is not an authorization grant or alias resolver.
type Page struct {
	Version        int    `json:"version"`
	RequestedPath  string `json:"requested_path"`
	ResolvedPath   string `json:"resolved_path"`
	Route          string `json:"route"`
	SnapshotID     string `json:"snapshot_id"`
	MountIdentity  string `json:"mount_identity"`
	ShowHidden     bool   `json:"show_hidden"`
	RequestedLimit int    `json:"requested_limit"`
	EffectiveLimit int    `json:"effective_limit"`
	Offset         int    `json:"offset"`
	Returned       int    `json:"returned"`
	Total          int    `json:"total"`
	HasMore        bool   `json:"has_more"`
	Projection     string `json:"projection,omitempty"`
}

// Build validates the producer's actual page before exposing it. Legacy callers
// retain their existing behavior, including offset clamping, without new fields.
func (r Request) Build(resolved, route string, limit, returned, total int, more bool) (*Page, error) {
	if !r.Enabled {
		return nil, nil
	}
	if r.Path == "" || resolved == "" || r.Limit < 1 || r.Limit > 2000 || limit < 1 || limit > r.Limit ||
		r.Offset < 0 || r.Offset > total || (r.Offset > 0 && r.Offset == total) || returned < 0 || total < 0 ||
		returned > min(limit, total-r.Offset) || (!r.Adaptive && returned != min(limit, total-r.Offset)) || (returned == 0 && total > r.Offset) || more != (returned < total-r.Offset) || (r.Adaptive && r.SnapshotID == "") || (!r.Adaptive && (r.Projection != "" || r.Replay)) {
		return nil, fmt.Errorf("inconsistent directory page; refresh the folder")
	}
	switch route {
	case "native", "remote":
		if r.MountIdentity != "" {
			return nil, fmt.Errorf("unexpected privileged mount binding")
		}
	case "privileged":
		if r.MountIdentity == "" || resolved != r.Path {
			return nil, fmt.Errorf("invalid privileged page binding")
		}
	default:
		return nil, fmt.Errorf("invalid directory page route")
	}
	version := 1
	if r.Adaptive {
		version = 2
	}
	return &Page{Version: version, RequestedPath: r.Path, ResolvedPath: resolved, Route: route, SnapshotID: r.SnapshotID,
		MountIdentity: r.MountIdentity, ShowHidden: r.Hidden, RequestedLimit: r.Limit, EffectiveLimit: limit,
		Offset: r.Offset, Returned: returned, Total: total, HasMore: more, Projection: r.Projection}, nil
}

// KnownMetadata keeps the directory wire contract nonnegative. Historical timestamps
// or unknown sizes must remain unknown, not become misleading zero values.
func KnownMetadata(value *int64) *int64 {
	if value != nil && *value < 0 {
		return nil
	}
	return value
}
