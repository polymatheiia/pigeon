package core

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"time"

	"unifiedmessenger/engine/localmatrix"
)

// Connecting often is what an automated client does, so only connectLimit
// connects happen in one window, however often the app restarts.
const (
	connectsFile = "connects"
	connectLimit = 3
)

// reserveConnect records a connect at now and returns the zero time. When the
// window is full it records nothing and returns when there is room again. A
// record that cannot be read counts as full, and a time after now as now.
func reserveConnect(dataDir string, window time.Duration, now time.Time) (time.Time, error) {
	times, readable := readConnects(dataDir)
	if !readable {
		times = []time.Time{now, now, now}
	}
	for i, t := range times {
		if t.After(now) {
			times[i] = now
		}
	}
	times = slices.DeleteFunc(times, func(t time.Time) bool { return now.Sub(t) >= window })
	slices.SortFunc(times, time.Time.Compare)
	var retry time.Time
	if len(times) < connectLimit {
		times = append(times, now)
	} else {
		times = times[len(times)-connectLimit:]
		retry = times[0].Add(window)
	}
	// Written back even when full, so that a damaged or future record ends.
	var data bytes.Buffer
	for _, t := range times {
		fmt.Fprintln(&data, t.UnixMilli())
	}
	if err := writeDurably(dataDir, connectsFile, data.Bytes()); err != nil {
		return time.Time{}, fmt.Errorf("record connect: %w", err)
	}
	return retry, nil
}

func readConnects(dataDir string) (times []time.Time, readable bool) {
	data, err := os.ReadFile(filepath.Join(dataDir, connectsFile))
	if errors.Is(err, fs.ErrNotExist) {
		return nil, true
	} else if err != nil {
		return nil, false
	}
	for _, line := range bytes.Fields(data) {
		ms, err := strconv.ParseInt(string(line), 10, 64)
		if err != nil {
			return nil, false
		}
		times = append(times, time.UnixMilli(ms))
	}
	return times, len(times) > 0
}

// writeDurably replaces a file and returns once it is on disk.
func writeDurably(dir, name string, data []byte) (err error) {
	file, err := os.OpenFile(filepath.Join(dir, name), os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	_, err = file.Write(data)
	err = errors.Join(err, file.Sync(), file.Close())
	handle, dirErr := os.Open(dir)
	if dirErr != nil {
		return errors.Join(err, dirErr)
	}
	return errors.Join(err, handle.Sync(), handle.Close())
}

const clockStep = 30 * time.Second

// sleepUntil waits for the wall clock to reach until, looking at it in steps:
// Go timers stand still while Android sleeps. It never waits longer than the
// wait was at the start, however the clock is set. It reports false if it was
// cancelled.
func sleepUntil(ctx context.Context, until time.Time, now func() time.Time, step time.Duration) bool {
	// Without its monotonic reading, so that the wall clock is compared.
	until = until.Round(0)
	longest, start := until.Sub(now()), time.Now()
	for {
		left := min(until.Sub(now()), longest-time.Since(start))
		if left <= 0 {
			return true
		}
		select {
		case <-ctx.Done():
			return false
		case <-time.After(min(left, step)):
		}
	}
}

// waitForConnect waits until there is room for a connect and records it. It
// reports false if the wait was cancelled or the connect could not be recorded.
func (e *Engine) waitForConnect(ctx context.Context, until time.Time) bool {
	defer e.setWaiting(time.Time{})
	for !until.IsZero() {
		if !sleepUntil(ctx, until, time.Now, clockStep) {
			return false
		}
		var err error
		if until, err = reserveConnect(e.cfg.DataDir, e.cfg.ConnectWindow, time.Now()); err != nil {
			e.log.Err(err).Msg("Cannot connect")
			e.haltUntilRestart("connects-unrecorded")
			return false
		}
		e.setWaiting(until)
	}
	return true
}

func (e *Engine) setWaiting(until time.Time) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.waitingUntil = until
}

// WaitingUntil returns when the engine will connect, in unix milliseconds, or 0
// if it is not waiting for that.
func (e *Engine) WaitingUntil() int64 {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.waitingUntil.IsZero() || e.haltCode != "" {
		return 0
	}
	return e.waitingUntil.UnixMilli()
}

func (e *Engine) announceWaiting() {
	e.sink(localmatrix.Event{Type: "state", Status: "waiting"})
}
