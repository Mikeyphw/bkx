package models

import (
	"fmt"
	"net/url"
	"regexp"
	"strings"
	"unicode"
)

// SavedStorageReference is durable identity, not a live path, permission or mount.
const SavedVolumePrefix = "bkx-volume://"

var savedVolumeUUID = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,127}$`)

type SavedStorageReference struct {
	Value          string
	Destination    bool
	UUID, Relative string
	Provider       bool
}

func savedReference(value string, destination bool) (*SavedStorageReference, error) {
	if !strings.HasPrefix(value, "content://") && !strings.HasPrefix(value, SavedVolumePrefix) {
		if strings.HasPrefix(strings.ToLower(strings.TrimSpace(value)), "content:") || strings.HasPrefix(strings.ToLower(strings.TrimSpace(value)), "bkx-volume:") {
			return nil, fmt.Errorf("invalid saved storage scheme")
		}
		return nil, nil
	}
	if len(value) > 4096 || value != strings.TrimSpace(value) || strings.ContainsRune(value, '\\') || strings.IndexFunc(value, unicode.IsControl) >= 0 {
		return nil, fmt.Errorf("invalid saved storage identity")
	}
	r := &SavedStorageReference{Value: value, Destination: destination}
	if strings.HasPrefix(value, "content://") {
		u, e := url.Parse(value)
		if e != nil || u.Host == "" || u.User != nil || strings.Contains(value, "#") || u.ForceQuery || u.RawQuery != "" || u.Path == "" {
			return nil, fmt.Errorf("invalid saved provider identity")
		}
		raw := strings.Split(u.EscapedPath(), "/")
		tree := len(raw) == 3 && raw[1] == "tree" && raw[2] != ""
		if destination && !tree {
			return nil, fmt.Errorf("saved provider destination must be a tree")
		}
		r.Provider = true
		return r, nil
	}
	body := strings.TrimPrefix(value, SavedVolumePrefix)
	uuid, relative, ok := strings.Cut(body, "/")
	if !ok || !savedVolumeUUID.MatchString(uuid) || strings.ContainsAny(relative, "%?#") {
		return nil, fmt.Errorf("invalid saved volume identity")
	}
	if relative != "" {
		for _, part := range strings.Split(relative, "/") {
			if part == "" || part == "." || part == ".." {
				return nil, fmt.Errorf("invalid saved volume relative path")
			}
		}
	}
	r.UUID = uuid
	r.Relative = relative
	return r, nil
}

// SavedStorageReferences inspects only execution operands, not labels, filters,
// credentials or arbitrary extension fields. Legacy native paths stay readable.
func SavedStorageReferences(spec OperationSpecV2) ([]SavedStorageReference, error) {
	var out []SavedStorageReference
	seen := map[string]bool{}
	add := func(v any, dest bool) error {
		value, ok := v.(string)
		if !ok {
			return nil
		}
		r, e := savedReference(value, dest)
		if e != nil {
			return e
		}
		if r == nil {
			return nil
		}
		if seen[value] {
			return fmt.Errorf("duplicate saved storage reference")
		}
		seen[value] = true
		if spec.Operation != "backup.create" && spec.Operation != "backup.snapshot" && spec.Operation != "transfer.run" {
			return fmt.Errorf("saved storage identity is unsupported for this operation")
		}
		if r.Provider && ((dest && spec.Operation != "backup.create") || (!dest && spec.Operation == "backup.snapshot")) {
			return fmt.Errorf("this saved operation cannot safely use the selected provider route")
		}
		if r.Provider && spec.Operation == "transfer.run" && optionalSavedDirection(spec.Parameters["direction"]) != "push" {
			return fmt.Errorf("provider sources require a non-destructive push transfer")
		}
		out = append(out, *r)
		return nil
	}
	switch sources := spec.Parameters["sources"].(type) {
	case []any:
		for _, v := range sources {
			if e := add(v, false); e != nil {
				return nil, e
			}
		}
	case []string:
		for _, v := range sources {
			if e := add(v, false); e != nil {
				return nil, e
			}
		}
	}
	if e := add(spec.Parameters["destination"], true); e != nil {
		return nil, e
	}
	if len(out) > 128 {
		return nil, fmt.Errorf("too many saved storage references")
	}
	return out, nil
}

func optionalSavedDirection(v any) string { s, _ := v.(string); return s }
