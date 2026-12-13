package core

import (
	"bytes"
	"encoding/json"
	"io"
	stdlog "log"
	"path/filepath"
	"sync"

	"github.com/rs/zerolog"
	zlog "github.com/rs/zerolog/log"
	"gopkg.in/natefinch/lumberjack.v2"
)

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
	return f.out.Write(p)
}

func (f *logFile) Close() error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.closed = true
	return f.out.Close()
}

// openLog sends every logger in the process to DataDir/engine.log. Nothing goes
// to stderr, which ends up in logcat. The level is fixed: debug logs carry
// message text.
func openLog(dataDir string, onError func(string)) (zerolog.Logger, func() error) {
	file := &logFile{onError: onError, out: &lumberjack.Logger{
		Filename:   filepath.Join(dataDir, "engine.log"),
		MaxSize:    1, // megabyte
		MaxBackups: 1,
	}}
	zerolog.SetGlobalLevel(zerolog.InfoLevel)
	logger := zerolog.New(file).Level(zerolog.InfoLevel).With().Timestamp().Logger()
	zlog.Logger = logger
	zerolog.DefaultContextLogger = &logger
	stdlog.SetOutput(logger)
	stdlog.SetFlags(0)
	return logger, file.Close
}
