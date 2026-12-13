package providerstream

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"regexp"
	"strings"
	"unicode"
)

const MaxDocuments = 128
const MaxBytes int64 = 8 << 30

// Ref identifies a picker selection, not a filesystem pathname or a durable
// permission. Only the app-owned session can associate it with a descriptor.
type Ref struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Size int64  `json:"size"`
}

var refID = regexp.MustCompile(`^[0-9a-f]{32}$`)

func (r Ref) Validate() error {
	if !refID.MatchString(r.ID) || r.Size < 0 || r.Size > MaxBytes || r.Name == "" || len(r.Name) > 255 || strings.TrimSpace(r.Name) != r.Name || r.Name == "." || r.Name == ".." || strings.ContainsAny(r.Name, "/\\") || strings.IndexFunc(r.Name, unicode.IsControl) >= 0 {
		return errors.New("invalid provider document selection")
	}
	return nil
}

// Input is a read-only descriptor owned by the operation session. No public
// API constructs an Input from an untrusted pathname or integer descriptor.
type Input interface {
	Size() int64
	Reader() *io.SectionReader
	CopyTo(context.Context, io.Writer) (int64, error)
	CheckSize() error
	Close() error
}

type Source struct {
	Ref       Ref
	Input     Input
	Cancelled func() bool
	SHA256    string // operation-bound content identity, never a persisted handle
}

func (s *Source) Validate() error {
	if s == nil || s.Input == nil {
		return errors.New("provider descriptor missing")
	}
	if err := s.Ref.Validate(); err != nil {
		return err
	}
	if s.Input.Size() != s.Ref.Size {
		return errors.New("provider document size changed; select it again")
	}
	return s.Input.CheckSize()
}
func (s *Source) check() error {
	if s.Cancelled != nil && s.Cancelled() {
		return context.Canceled
	}
	return nil
}

// Reader returns a seekable bounded reader. Large ReaderAt requests are split
// without changing ReaderAt semantics (important for ZIP central directories).
type chunkedReaderAt struct {
	source *Source
	reader *io.SectionReader
}

func (r chunkedReaderAt) ReadAt(p []byte, off int64) (int, error) {
	total := 0
	for len(p) > 0 {
		if err := r.source.check(); err != nil {
			return total, err
		}
		chunk := p
		if len(chunk) > 64*1024 {
			chunk = chunk[:64*1024]
		}
		n, err := r.reader.ReadAt(chunk, off)
		total += n
		off += int64(n)
		p = p[n:]
		if err != nil {
			return total, err
		}
		if n != len(chunk) {
			return total, io.ErrUnexpectedEOF
		}
	}
	return total, nil
}
func (s *Source) Reader() *io.SectionReader {
	return io.NewSectionReader(chunkedReaderAt{s, s.Input.Reader()}, 0, s.Ref.Size)
}
func (s *Source) Copy(out io.Writer) (int64, error) {
	if err := s.Validate(); err != nil {
		return 0, err
	}
	h := sha256.New()
	writer := io.MultiWriter(out, h)
	n, err := io.CopyBuffer(writer, struct{ io.Reader }{s.Reader()}, make([]byte, 64*1024))
	if err != nil {
		return n, err
	}
	if n != s.Ref.Size {
		return n, io.ErrUnexpectedEOF
	}
	if err = s.check(); err != nil {
		return n, err
	}
	if err = s.Input.CheckSize(); err != nil {
		return n, err
	}
	if s.SHA256 != "" && hex.EncodeToString(h.Sum(nil)) != s.SHA256 {
		return n, errors.New("provider content changed after preview")
	}
	return n, nil
}
func (s *Source) Seal() error {
	h := sha256.New()
	_, err := s.Copy(h)
	if err != nil {
		return err
	}
	s.SHA256 = hex.EncodeToString(h.Sum(nil))
	return nil
}
