package core

import (
	"bytes"
	"encoding/json"
	"io"
	stdlog "log"
	"path/filepath"
	"slices"
	"sync"

	"github.com/rs/zerolog"
	zlog "github.com/rs/zerolog/log"
	"gopkg.in/natefinch/lumberjack.v2"
)

// payloadFields hold responses and payloads in mautrix-meta's log lines, and
// those carry message text. It is a deny-list, so a field named for text is added
// here when found; "message" is not one, it is the field of every line's own words.
var payloadFields = []string{"response", "data", "step_data", "block_data", "body", "response_body", "text", "content", "msg", "caption", "preview", "snippet"}

// dropPayloads returns the line without those fields. A line that cannot be
// read is dropped whole.
func dropPayloads(p []byte) []byte {
	if !slices.ContainsFunc(payloadFields, func(name string) bool { return bytes.Contains(p, []byte(`"`+name+`":`)) }) {
		return p
	}
	var line map[string]json.RawMessage
	if json.Unmarshal(p, &line) != nil {
		return nil
	}
	for _, name := range payloadFields {
		delete(line, name)
	}
	out, err := json.Marshal(line)
	if err != nil {
		return nil
	}
	return append(out, '\n')
}

// logFile drops what is written after Close. lumberjack would reopen the file,
// and goroutines of the bridge can outlive the engine.
type logFile struct {
	mu     sync.Mutex
	out    io.WriteCloser
	closed bool
	// onError gets the error field of every line that has one.
	onError func(string)
}

func (f *logFile) Write(p []byte) (int, error) {
	// Before taking the lock: reacting to an error logs more.
	var line struct {
		Error string `json:"error"`
	}
	if bytes.Contains(p, []byte(`"error":`)) && json.Unmarshal(p, &line) == nil && line.Error != "" {
		f.onError(line.Error)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return len(p), nil
	}
	if _, err := f.out.Write(dropPayloads(p)); err != nil {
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

// openLog sends every logger in the process to DataDir/engine.log. Nothing goes
// to stderr, which ends up in logcat. The level is fixed: debug logs carry
// message text. With shared set, other engines live in this process, so only the
// returned logger writes there: the process-wide logger, its level and the
// standard library's log are left to the first engine.
func openLog(dataDir string, onError func(string), shared bool) (zerolog.Logger, func() error) {
	file := &logFile{onError: onError, out: &lumberjack.Logger{
		Filename:   filepath.Join(dataDir, "engine.log"),
		MaxSize:    1, // megabyte
		MaxBackups: 1,
	}}
	zerolog.SetGlobalLevel(zerolog.InfoLevel)
	logger := zerolog.New(file).Level(zerolog.InfoLevel).With().Timestamp().Logger()
	if shared {
		return logger, file.Close
	}
	zlog.Logger = logger
	zerolog.DefaultContextLogger = &logger
	stdlog.SetOutput(logger)
	stdlog.SetFlags(0)
	return logger, file.Close
}
