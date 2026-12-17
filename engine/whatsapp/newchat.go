package whatsapp

import (
	"errors"
	"strings"
	"unicode"

	"go.mau.fi/whatsmeow"
)

// Phone numbers have at most 15 digits, and fewer than 7 is no international
// number.
const (
	minDigits = 7
	maxDigits = 15
)

// lookup recognises a query that is a phone number: digits, with a leading plus
// and spaces, dashes, dots and brackets between them. It returns the number the
// way WhatsApp is asked for it, "+" and the digits. Anything else, letters
// included, is not one: it would be a name that nobody in the contacts has, and
// asking the network about it would only be guessing.
func lookup(query string) (personID string, ok bool) {
	query = strings.TrimSpace(query)
	digits := make([]rune, 0, maxDigits)
	for i, r := range query {
		switch {
		case r >= '0' && r <= '9':
			digits = append(digits, r)
		case r == '+' && i == 0:
		case r == ' ' || r == '-' || r == '.' || r == '(' || r == ')':
		case unicode.IsDigit(r):
			// Digits of other scripts are not what the network is asked with.
			return "", false
		default:
			return "", false
		}
		if len(digits) > maxDigits {
			return "", false
		}
	}
	if len(digits) < minDigits {
		return "", false
	}
	return "+" + string(digits), true
}

// neverLeft says that creating a group failed before anything was sent: the
// client was not connected.
func neverLeft(err error) bool {
	return errors.Is(err, whatsmeow.ErrNotConnected) || errors.Is(err, whatsmeow.ErrClientIsNil)
}
