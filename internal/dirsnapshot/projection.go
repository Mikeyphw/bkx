package dirsnapshot

import (
	"bkx/internal/dirtext"
	"encoding/json"
	"fmt"
	"io"
	"strconv"
	"strings"
	"unicode/utf8"
)

// Projection describes a directory-local query over captured listing metadata.
// It cannot request additional reads, widen a storage boundary, or grant access.
// The exact wire string is bound into Key; the resulting order is immutable.
type Projection struct {
	Query        string   `json:"query"`
	Kind         string   `json:"kind"`
	Sort         string   `json:"sort"`
	Descending   bool     `json:"descending"`
	FoldersFirst bool     `json:"folders_first"`
	Extensions   []string `json:"extensions"`
	MinSize      *int64   `json:"min_size"`
	MaxSize      *int64   `json:"max_size_exclusive"`
	MinModified  *int64   `json:"min_modified"`
	MaxModified  *int64   `json:"max_modified"`
}

// encoding/json accepts lone UTF-16 surrogates by replacing them with U+FFFD.
// A literal query must not silently change identity; reject only malformed pairs.
func validScalarEscapes(raw string) bool {
	for i := 0; i < len(raw); i++ {
		if raw[i] != '\\' {
			continue
		}
		i++
		if i >= len(raw) {
			return false
		}
		if raw[i] != 'u' {
			continue
		}
		if i+4 >= len(raw) {
			return false
		}
		cp, err := strconv.ParseUint(raw[i+1:i+5], 16, 16)
		if err != nil {
			return false
		}
		i += 4
		if cp >= 0xdc00 && cp <= 0xdfff {
			return false
		}
		if cp >= 0xd800 && cp <= 0xdbff {
			if i+6 >= len(raw) || raw[i+1:i+3] != "\\u" {
				return false
			}
			low, err := strconv.ParseUint(raw[i+3:i+7], 16, 16)
			if err != nil || low < 0xdc00 || low > 0xdfff {
				return false
			}
			i += 6
		}
	}
	return true
}

func ParseProjection(raw string) (*Projection, error) {
	if raw == "" {
		return nil, nil
	}
	if len(raw) > 4096 || !utf8.ValidString(raw) || !validScalarEscapes(raw) {
		return nil, fmt.Errorf("invalid directory projection")
	}
	var p *Projection
	dec := json.NewDecoder(strings.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&p); err != nil || p == nil {
		return nil, fmt.Errorf("invalid directory projection")
	}
	if dec.Decode(new(any)) != io.EOF {
		return nil, fmt.Errorf("invalid directory projection")
	}
	if len(p.Query) > 1024 || len(p.Extensions) > 16 {
		return nil, fmt.Errorf("directory projection exceeds capacity")
	}
	switch p.Kind {
	case "All", "Folders", "Files", "Other":
	default:
		return nil, fmt.Errorf("invalid projection kind")
	}
	switch p.Sort {
	case "Listing", "Name", "Modified", "Size", "Type":
	default:
		return nil, fmt.Errorf("invalid projection order")
	}
	for _, s := range p.Extensions {
		if len(s) == 0 || utf8.RuneCountInString(s) > 32 {
			return nil, fmt.Errorf("invalid extension")
		}
		for _, part := range strings.Split(s, ".") {
			if part == "" {
				return nil, fmt.Errorf("invalid extension")
			}
			for _, r := range part {
				if !dirtext.Alnum(r) && r != '_' && r != '-' {
					return nil, fmt.Errorf("invalid extension")
				}
			}
		}
	}
	for _, v := range []*int64{p.MinSize, p.MaxSize, p.MinModified, p.MaxModified} {
		if v != nil && *v < 0 {
			return nil, fmt.Errorf("negative projection bound")
		}
	}
	if p.MinSize != nil && p.MaxSize != nil && *p.MinSize >= *p.MaxSize || p.MinModified != nil && p.MaxModified != nil && *p.MinModified > *p.MaxModified {
		return nil, fmt.Errorf("invalid projection range")
	}
	p.Query = dirtext.Trim(p.Query)
	return p, nil
}
func (p *Projection) matches(r diskRecord) bool {
	o := r.Order
	if p.Query != "" && !containsFold(o.Name, p.Query) {
		return false
	}
	switch p.Kind {
	case "Folders":
		if o.Kind != "directory" {
			return false
		}
	case "Files":
		if o.Kind != "file" {
			return false
		}
	case "Other":
		if o.Kind == "file" || o.Kind == "directory" {
			return false
		}
	}
	if len(p.Extensions) > 0 {
		if o.Kind != "file" {
			return false
		}
		name := dirtext.Fold(o.Name)
		match := false
		for _, ext := range p.Extensions {
			suffix := "." + dirtext.Fold(ext)
			if len(name) > len(suffix) && strings.HasSuffix(name, suffix) {
				match = true
				break
			}
		}
		if !match {
			return false
		}
	}
	if p.MinSize != nil || p.MaxSize != nil {
		if o.Kind != "file" || o.Size == nil || *o.Size < 0 || p.MinSize != nil && *o.Size < *p.MinSize || p.MaxSize != nil && *o.Size >= *p.MaxSize {
			return false
		}
	}
	if p.MinModified != nil || p.MaxModified != nil {
		if (o.Kind != "file" && o.Kind != "directory") || o.Modified == nil || *o.Modified < 0 || p.MinModified != nil && *o.Modified < *p.MinModified || p.MaxModified != nil && *o.Modified > *p.MaxModified {
			return false
		}
	}
	return true
}

// Match literal names using Unicode simple case folding, without regex work or
// locale-specific filesystem access. The backend is authoritative for projections.
func containsFold(s, q string) bool {
	return strings.Contains(dirtext.Fold(s), dirtext.Fold(q))
}
func cmpInt(a, b int64) int {
	if a < b {
		return -1
	}
	if a > b {
		return 1
	}
	return 0
}
func compareKnown(a, b *int64, desc bool) int {
	if a != nil && *a < 0 {
		a = nil
	}
	if b != nil && *b < 0 {
		b = nil
	}
	if a == nil && b == nil {
		return 0
	}
	if a == nil {
		return 1
	}
	if b == nil {
		return -1
	}
	n := cmpInt(*a, *b)
	if desc {
		return -n
	}
	return n
}
func typeKey(o Order) string {
	kind := map[string]string{"directory": "Directory", "file": "File", "symlink": "Symlink", "special": "Special"}[o.Kind]
	if kind == "" {
		kind = "Unreadable"
	}
	ext := ""
	if o.Kind == "file" {
		if i := strings.LastIndex(o.Name, "."); i >= 0 {
			ext = dirtext.Fold(o.Name[i+1:])
		}
	}
	return kind + ":" + ext
}
func (p *Projection) less(a, b diskRecord) bool {
	x, y := a.Order, b.Order
	if p.FoldersFirst && (x.Kind == "directory") != (y.Kind == "directory") {
		return x.Kind == "directory"
	}
	n := 0
	switch p.Sort {
	case "Listing":
		return orderLess(a, b)
	case "Name":
		n = strings.Compare(dirtext.Fold(x.Name), dirtext.Fold(y.Name))
		if p.Descending {
			n = -n
		}
	case "Type":
		n = strings.Compare(typeKey(x), typeKey(y))
		if p.Descending {
			n = -n
		}
	case "Size":
		xs, ys := x.Size, y.Size
		if x.Kind != "file" {
			xs = nil
		}
		if y.Kind != "file" {
			ys = nil
		}
		n = compareKnown(xs, ys, p.Descending)
	case "Modified":
		xm, ym := x.Modified, y.Modified
		if x.Kind != "file" && x.Kind != "directory" {
			xm = nil
		}
		if y.Kind != "file" && y.Kind != "directory" {
			ym = nil
		}
		n = compareKnown(xm, ym, p.Descending)
	}
	if n != 0 {
		return n < 0
	}
	if n = strings.Compare(dirtext.Fold(x.Name), dirtext.Fold(y.Name)); n != 0 {
		return n < 0
	}
	if x.Name != y.Name {
		return x.Name < y.Name
	}
	return a.ID < b.ID
}
