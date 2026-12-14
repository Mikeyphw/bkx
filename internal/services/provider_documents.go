package services

import (
	"bkx/internal/berror"
	"bkx/internal/providerstream"
	"bytes"
	"encoding/json"
)

func providerRef(m map[string]any) (*providerstream.Ref, error) {
	v, ok := m["provider_document"]
	if !ok {
		return nil, nil
	}
	for _, k := range []string{"path", "staged_path", "uri", "original_uri"} {
		if _, ok := m[k]; ok {
			return nil, berror.Validation("Provider document cannot also specify a path or URI", nil)
		}
	}
	fields, ok := v.(map[string]any)
	if !ok || len(fields) != 3 || fields["id"] == nil || fields["name"] == nil || fields["size"] == nil {
		return nil, berror.Validation("Invalid provider document reference", nil)
	}
	data, err := json.Marshal(v)
	if err != nil {
		return nil, err
	}
	var ref providerstream.Ref
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if err = dec.Decode(&ref); err != nil {
		return nil, berror.Validation("Invalid provider document reference", nil)
	}
	if err = ref.Validate(); err != nil {
		return nil, berror.Validation(err.Error(), nil)
	}
	return &ref, nil
}

// ProviderRefs parses only the exact supported bridge operands. An opaque ref
// alone never authorizes filesystem reads; a session must admit its descriptor.
func ProviderRefs(operation string, raw json.RawMessage) ([]providerstream.Ref, error) {
	p, err := decodePayload(raw)
	if err != nil {
		return nil, err
	}
	return providerRefs(operation, p)
}
func providerRefs(op string, p map[string]any) ([]providerstream.Ref, error) {
	var values []any
	switch op {
	case "backup.plan", "backup.create", "backup.snapshot":
		if v, ok := p["sources"].([]any); ok {
			values = append(values, v...)
		}
		if v, ok := p["source"]; ok {
			values = append(values, v)
		}
	case "archive.info", "archive.browse", "archive.verify", "restore.preview", "restore.extract":
		values = append(values, p["archive"])
	default:
		return nil, nil
	}
	refs := []providerstream.Ref{}
	seen := map[string]bool{}
	var size int64
	for _, v := range values {
		m, ok := v.(map[string]any)
		if !ok {
			continue
		}
		ref, err := providerRef(m)
		if err != nil {
			return nil, err
		}
		if ref == nil {
			continue
		}
		switch op {
		case "backup.plan", "backup.create", "archive.info", "archive.browse", "archive.verify":
		default:
			return nil, berror.Validation("This operation requires a staged provider document", nil)
		}
		if seen[ref.ID] || len(refs) >= providerstream.MaxDocuments || size > providerstream.MaxBytes-ref.Size {
			return nil, berror.Validation("Provider selection is duplicated or exceeds the operation budget", nil)
		}
		seen[ref.ID] = true
		size += ref.Size
		refs = append(refs, *ref)
	}
	return refs, nil
}
func attachProviderSources(ctx OperationContext, op string, p map[string]any) ([]*providerstream.Source, error) {
	refs, err := providerRefs(op, p)
	if err != nil {
		return nil, err
	}
	if len(refs) != len(ctx.ProviderSources) {
		return nil, berror.Validation("Provider descriptor admission does not match selection", nil)
	}
	docs := make([]*providerstream.Source, 0, len(refs))
	for _, r := range refs {
		d := ctx.ProviderSources[r.ID]
		if d == nil || d.Ref != r {
			return nil, berror.Validation("Provider document selection expired", nil)
		}
		d.Cancelled = ctx.Cancelled
		docs = append(docs, d)
	}
	return docs, nil
}
