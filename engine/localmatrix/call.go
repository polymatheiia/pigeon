package localmatrix

import (
	"regexp"
	"strconv"
	"strings"

	"maunium.net/go/mautrix/event"

	"unifiedmessenger/engine/store"
)

// callDuration is the time an ended call's line ends with: "Video call (2:13)" or "Audio call (1:02:03)".
var callDuration = regexp.MustCompile(`\((?:(\d+):)?(\d{1,2}):(\d{2})\)\s*$`)

// callOf reads what the connectors say of a call: an action message of the call type, whose words are the line of
// the message. It is nil for any other message.
func callOf(content *event.MessageEventContent) *store.Call {
	action := content.BeeperActionMessage
	if action == nil || action.Type != event.BeeperActionMessageCall {
		return nil
	}
	call := &store.Call{Video: action.CallType == event.BeeperActionMessageCallTypeVideo || action.CallType == "video"}
	line := strings.ToLower(strings.TrimSpace(content.Body))
	call.Missed = strings.HasPrefix(line, "missed")
	call.Incoming = strings.HasPrefix(line, "incoming")
	if m := callDuration.FindStringSubmatch(content.Body); m != nil {
		hours, _ := strconv.Atoi(m[1])
		minutes, _ := strconv.Atoi(m[2])
		seconds, _ := strconv.Atoi(m[3])
		call.DurationMS = int64(hours*3600+minutes*60+seconds) * 1000
	}
	return call
}
