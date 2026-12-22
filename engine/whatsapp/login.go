package whatsapp

import (
	"errors"
	"regexp"
	"slices"
	"strings"
	"unicode"

	"maunium.net/go/mautrix/bridgev2/database"

	"pigeon/engine/core"
)

// ErrBadNumber means the phone number is not one that can be linked. Its message
// is for the owner. It never repeats what was typed.
var ErrBadNumber = errors.New("enter the number with its country code, like +48123456789")

// numberPattern is a number with its country code: no leading zero, 7 to 15
// digits, as E.164 has it.
var numberPattern = regexp.MustCompile(`^\+[1-9][0-9]{6,14}$`)

// phoneField is the one field of the step that asks for the number.
const phoneField = "phone_number"

// checkInput keeps anything but a phone number from reaching WhatsApp, which
// counts every ask for a code. It hands over the number as +digits.
func checkInput(step core.Step, input map[string]string) (map[string]string, error) {
	if !slices.ContainsFunc(step.Fields, func(f core.Field) bool { return f.ID == phoneField }) {
		return nil, errors.New("no input is expected now")
	}
	number := strings.Map(func(r rune) rune {
		if unicode.IsSpace(r) || strings.ContainsRune("-()", r) {
			return -1
		}
		return r
	}, input[phoneField])
	if !numberPattern.MatchString(number) {
		return nil, ErrBadNumber
	}
	return map[string]string{phoneField: number}, nil
}

// isAccountOf compares the number with the one the login was linked as.
func isAccountOf(login *database.UserLogin, values map[string]string) bool {
	return values[phoneField] == "+"+string(login.ID)
}
