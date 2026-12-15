package dirtext

import (
	"strconv"
	"strings"
	"unicode/utf8"
)

// encoding/json accepts lone UTF-16 surrogates by replacing them with U+FFFD.
// Reject malformed scalar representations before decoding identity-bearing JSON.
// JSON syntax itself is checked by the caller’s decoder.
func ValidJSONScalars(raw string) bool {
	if !utf8.ValidString(raw) {
		return false
	}
	for i := 0; i < len(raw); i++ {
		// The overwhelmingly common case is a run of ordinary UTF-8 bytes.
		// Jump to escapes without a second per-byte Go loop.
		next := strings.IndexByte(raw[i:], '\\')
		if next < 0 {
			return true
		}
		i += next + 1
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
