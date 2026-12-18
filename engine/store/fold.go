package store

import (
	"strings"
	"unicode"

	"golang.org/x/text/unicode/norm"
)

// letters that do not decompose into a letter and a mark
var foldLetters = strings.NewReplacer("ł", "l", "ø", "o", "đ", "d", "ß", "ss", "æ", "ae", "œ", "oe", "ð", "d", "þ", "th", "ı", "i")

// Fold is how search sees text: lower case, no accents, and every run of
// anything but letters and digits is one space. "Żółw!" folds to "zolw".
func Fold(text string) string {
	text = foldLetters.Replace(strings.ToLower(norm.NFD.String(text)))
	var out strings.Builder
	space := true
	for _, r := range text {
		switch {
		case unicode.Is(unicode.Mn, r):
		case unicode.IsLetter(r) || unicode.IsDigit(r):
			out.WriteRune(r)
			space = false
		case !space:
			out.WriteByte(' ')
			space = true
		}
	}
	return strings.TrimSuffix(out.String(), " ")
}
