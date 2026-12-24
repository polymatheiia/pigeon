package core

import (
	"bytes"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	stdlog "log"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"

	"github.com/rs/zerolog"
	zlog "github.com/rs/zerolog/log"
	"gopkg.in/natefinch/lumberjack.v2"
)

// logName is the log's file. The app's log screen reads it by this name.
const logName = "masked.log"

// plainFields say what happened, never to whom or in what words: only these keep
// their text. It is an allow-list, so a field nobody thought of cannot leak.
var plainFields = map[string]bool{
	"level": true, "time": true, "component": true, "db_section": true, "sublogger": true,
	"action": true, "action_type": true, "subaction": true, "bridge_evt_type": true, "event_type": true,
	"content_type": true, "payload_type": true, "message_type": true, "item_type": true, "val_type": true,
	"handler_type": true, "struct_name": true, "field_name": true, "rpc_type": true, "graphql_method": true,
	"state": true, "cur_state": true, "prev_state": true, "status": true, "code": true, "reason": true,
	"challenge_type": true, "checkpoint_url_kind": true, "mfa_method": true, "login_protocol": true,
	"step": true, "step_id": true, "socket": true, "caller": true,
	// Numbers that are counts, however long.
	"over_bytes": true, "content_length": true, "rows_affected": true,
}

// proseFields are sentences of the libraries. They stay readable, but what can
// name someone in them is masked.
var proseFields = map[string]bool{"message": true, "error": true}

// maxErrorLen is the longest text a field keeps: library errors sometimes echo
// the payload they could not read.
const maxErrorLen = 300

// maxPlainLen is the longest text of a plain field. They are all short words.
const maxPlainLen = 80

// naming finds what can name a person, a chat or a message in a sentence: a web
// address, an address with an @, a long number, a phone number written with
// spaces or dashes, a long ID, and what is quoted.
var naming = regexp.MustCompile(`[a-zA-Z][a-zA-Z0-9+.-]*://\S+` +
	`|[^\s"'<>(){}\[\],;=]*@[^\s"'<>(){}\[\],;]+` +
	`|"(?:[^"\\]|\\.)*"` +
	`|\+?\d(?:[\s().-]?\d){4,}` +
	`|\b[A-Za-z0-9_-]*\d[A-Za-z0-9_-]{15,}\b|\b[A-Fa-f0-9]{16,}\b`)

// masker replaces names with short codes. The same name gets the same code until
// the process ends, so lines can still be matched up, and no code can be turned
// back by trying every phone number: the key is never stored.
type masker struct{ key []byte }

func newMasker() masker {
	key := make([]byte, 32)
	_, _ = rand.Read(key) // never fails
	return masker{key}
}

func (m masker) code(text string) string {
	mac := hmac.New(sha256.New, m.key)
	mac.Write([]byte(text))
	return "#" + hex.EncodeToString(mac.Sum(nil)[:4])
}

func (m masker) prose(text string) string {
	masked := naming.ReplaceAllStringFunc(text, m.code)
	if len(masked) > maxErrorLen {
		masked = strings.ToValidUTF8(masked[:maxErrorLen], "") + "..."
	}
	return masked
}

// line returns a log line with everything masked that is not known to be
// harmless. A line that cannot be read is dropped whole.
func (m masker) line(p []byte) []byte {
	dec := json.NewDecoder(bytes.NewReader(p))
	dec.UseNumber()
	var line map[string]any
	if dec.Decode(&line) != nil {
		return nil
	}
	for name, value := range line {
		line[name] = m.value(name, value)
	}
	out, err := json.Marshal(line)
	if err != nil {
		return nil
	}
	return append(out, '\n')
}

func (m masker) value(name string, value any) any {
	switch value := value.(type) {
	case nil, bool:
		return value
	case json.Number:
		// Counts and status codes are short; IDs and times of messages are not.
		if len(value) <= 5 || plainFields[name] {
			return value
		}
		return m.code(value.String())
	case string:
		switch {
		// A stack holds names of functions and addresses, no text.
		case value == "", name == "time", name == "stack":
			return value
		case proseFields[name]:
			return m.prose(value)
		case plainFields[name] && len(value) <= maxPlainLen:
			return m.prose(value)
		default:
			return m.code(value)
		}
	default:
		// An object or a list: what is in it has names of its own.
		return "..."
	}
}

// logFile drops what is written after Close. lumberjack would reopen the file,
// and goroutines of the bridge can outlive the engine.
type logFile struct {
	mu     sync.Mutex
	out    io.WriteCloser
	mask   masker
	closed bool
	// onError gets the error field of every line that has one, and the event the
	// line is about, if it names one.
	onError func(text, eventID string)
}

// processWide writes to the engine's file for the loggers the whole process
// shares. A line there does not say which account it is about, so it stops
// nothing: an engine's own lines come through its own logger.
type processWide struct{ file *logFile }

func (w processWide) Write(p []byte) (int, error) { return w.file.write(p) }

func (f *logFile) Write(p []byte) (int, error) {
	// Before taking the lock: reacting to an error logs more.
	var line struct {
		Error   string `json:"error"`
		EventID string `json:"event_id"`
	}
	if bytes.Contains(p, []byte(`"error":`)) && json.Unmarshal(p, &line) == nil && line.Error != "" {
		f.onError(line.Error, line.EventID)
	}
	return f.write(p)
}

func (f *logFile) write(p []byte) (int, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return len(p), nil
	}
	if _, err := f.out.Write(f.mask.line(p)); err != nil {
		return 0, err
	}
	// The caller's line counts as written, however much of it was kept.
	return len(p), nil
}

func (f *logFile) Close() error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.closed = true
	return f.out.Close()
}

// openLog returns the engine's logger, which writes to DataDir/masked.log and
// hands errors to onError, and sends every logger in the process there too.
// Nothing goes to stderr, which ends up in logcat. The level is fixed: debug logs carry
// message text. With shared set, other engines live in this process, so only the
// returned logger writes there: the process-wide logger, its level and the
// standard library's log are left to the first engine.
func openLog(dataDir string, onError func(text, eventID string), shared bool) (zerolog.Logger, func() error) {
	removeEarlierLogs(dataDir)
	file := &logFile{onError: onError, mask: newMasker(), out: &lumberjack.Logger{
		Filename:   filepath.Join(dataDir, logName),
		MaxSize:    1, // megabyte
		MaxBackups: 1,
	}}
	zerolog.SetGlobalLevel(zerolog.InfoLevel)
	logger := zerolog.New(file).Level(zerolog.InfoLevel).With().Timestamp().Logger()
	if shared {
		return logger, file.Close
	}
	process := zerolog.New(processWide{file}).Level(zerolog.InfoLevel).With().Timestamp().Logger()
	zlog.Logger = process
	zerolog.DefaultContextLogger = &process
	stdlog.SetOutput(process)
	stdlog.SetFlags(0)
	return logger, file.Close
}

// removeEarlierLogs removes the logs of versions that did not mask names.
func removeEarlierLogs(dataDir string) {
	old, _ := filepath.Glob(filepath.Join(dataDir, "engine-*.log"))
	for _, path := range append(old, filepath.Join(dataDir, "engine.log")) {
		_ = os.Remove(path) // tried again at the next open
	}
}
