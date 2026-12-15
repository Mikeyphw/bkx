// Package dirtext defines the versioned display comparison policy shared with Android.
// It must never be used to compare storage identities or rewrite paths.
package dirtext

import "strings"

func Fold(s string) string {
	return strings.Map(func(r rune) rune {
		lo, hi := 0, len(foldTable)/2
		for lo < hi {
			mid := (lo + hi) / 2
			if foldTable[mid*2] < r {
				lo = mid + 1
			} else {
				hi = mid
			}
		}
		if lo < len(foldTable)/2 && foldTable[lo*2] == r {
			return foldTable[lo*2+1]
		}
		return r
	}, s)
}
func inRanges(r rune, table []rune) bool {
	lo, hi := 0, len(table)/2
	for lo < hi {
		m := (lo + hi) / 2
		if table[m*2+1] < r {
			lo = m + 1
		} else {
			hi = m
		}
	}
	return lo < len(table)/2 && table[lo*2] <= r
}
func Alnum(r rune) bool    { return inRanges(r, alnumTable[:]) }
func Space(r rune) bool    { return inRanges(r, spaceTable[:]) }
func Trim(s string) string { return strings.TrimFunc(s, Space) }
