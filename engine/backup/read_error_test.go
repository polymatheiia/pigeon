package backup

import (
	"errors"
	"slices"
	"testing"
)

// failingGet makes the nth Get fail, as a folder that is offline for a moment does.
type failingGet struct {
	Folder
	at, gets int
}

func (f *failingGet) Get(name, dst string) error {
	f.gets++
	if f.gets == f.at {
		return errors.New("offline")
	}
	return f.Folder.Get(name, dst)
}

// What the folder holds and the store does not must outlive a read that failed.
func TestAReadThatFailsLosesNothing(t *testing.T) {
	for at := 1; at <= 6; at++ {
		e := newEnv(t)
		e.chat("c1", "A")
		e.msg("m1", "c1", "first", dec2026)
		e.run(nil)
		// A phone that has not restored: it lacks the older message.
		e.st = newStore(t)
		e.chat("c1", "A")
		e.msg("m2", "c1", "second", dec2026+1)
		_, _ = e.runErr(&failingGet{Folder: e.folder, at: at}, nil)
		e.run(nil)
		if got := e.bodies("c1", dec2026); !slices.Equal(got, []string{"first", "second"}) {
			t.Fatalf("Get %d failing: %v", at, got)
		}
	}
}
