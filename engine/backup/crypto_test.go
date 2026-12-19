package backup

import (
	"bytes"
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

// fast keeps the tests quick; the real cost is defaultKDF.
var fast = kdf{Time: 1, MemoryKiB: 64, Lanes: 1}

func newKeys(t *testing.T) *Keys {
	t.Helper()
	_, keys, err := newHeader("correct horse", fast)
	if err != nil {
		t.Fatal(err)
	}
	return keys
}

func TestSealRoundTrip(t *testing.T) {
	keys := newKeys(t)
	for _, size := range []int{0, 1, chunkSize - 1, chunkSize, chunkSize + 1, 3*chunkSize + 17} {
		plain := bytes.Repeat([]byte{7}, size)
		sealed, err := keys.sealBytes(plain, "name")
		if err != nil {
			t.Fatal(err)
		}
		got, err := keys.openBytes(sealed, "name")
		if err != nil || !bytes.Equal(got, plain) {
			t.Fatalf("size %d: err %v, equal %v", size, err, bytes.Equal(got, plain))
		}
	}
}

func TestSealTwiceDiffers(t *testing.T) {
	keys := newKeys(t)
	a, _ := keys.sealBytes([]byte("same"), "n")
	b, _ := keys.sealBytes([]byte("same"), "n")
	if bytes.Equal(a, b) {
		t.Fatal("two seals are identical")
	}
}

func TestOpenRejectsChangeCutAndMove(t *testing.T) {
	keys := newKeys(t)
	plain := bytes.Repeat([]byte{1}, 2*chunkSize+5)
	sealed, _ := keys.sealBytes(plain, "name")
	flipped := bytes.Clone(sealed)
	flipped[len(flipped)/2] ^= 1
	cutAtChunk := sealed[:noncePrefix+chunkSize+16] // whole chunks only: the end is missing
	cases := map[string][]byte{"flipped": flipped, "cut at a chunk": cutAtChunk,
		"cut inside": sealed[:len(sealed)-3], "empty": nil, "prefix only": sealed[:noncePrefix]}
	for label, data := range cases {
		if _, err := keys.openBytes(data, "name"); !errors.Is(err, ErrDamaged) {
			t.Errorf("%s: err %v", label, err)
		}
	}
	if _, err := keys.openBytes(sealed, "other"); !errors.Is(err, ErrDamaged) {
		t.Errorf("moved: err %v", err)
	}
}

func TestHeaderWrongPassphraseAndOpen(t *testing.T) {
	h, keys, err := newHeader("right", fast)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err = OpenHeader(h.Marshal(), "wrong"); !errors.Is(err, ErrWrongPassphrase) {
		t.Fatalf("wrong passphrase: %v", err)
	}
	if _, _, err = OpenHeader(h.Marshal(), ""); !errors.Is(err, ErrWrongPassphrase) {
		t.Fatalf("empty passphrase: %v", err)
	}
	if _, _, err = OpenHeader([]byte("garbage"), "right"); !errors.Is(err, ErrWrongPassphrase) {
		t.Fatalf("garbage: %v", err)
	}
	_, opened, err := OpenHeader(h.Marshal(), "right")
	if err != nil || opened.Name("x") != keys.Name("x") {
		t.Fatalf("right passphrase: %v", err)
	}
	if _, _, err = OpenHeaderWithMaster(h.Marshal(), opened.Master()); err != nil {
		t.Fatalf("master: %v", err)
	}
	other := bytes.Repeat([]byte{9}, 32)
	if _, _, err = OpenHeaderWithMaster(h.Marshal(), other); !errors.Is(err, ErrWrongPassphrase) {
		t.Fatalf("wrong master: %v", err)
	}
}

func TestNamesTellNothing(t *testing.T) {
	keys := newKeys(t)
	name := keys.Name("chat/secret-chat/2026-12")
	if strings.Contains(name, "chat") || strings.Contains(name, "secret") || !strings.HasSuffix(name, ".um") {
		t.Fatalf("name %q", name)
	}
	if name == keys.Name("chat/secret-chat/2026-11") || name != keys.Name("chat/secret-chat/2026-12") {
		t.Fatal("names must be stable and distinct")
	}
	if keys.Name("a") == newKeys(t).Name("a") {
		t.Fatal("another folder gives the same name")
	}
}

func TestHeaderHoldsNoKey(t *testing.T) {
	h, keys, _ := newHeader("right", fast)
	raw := h.Marshal()
	if bytes.Contains(raw, keys.Master()) || bytes.Contains(raw, []byte("right")) || bytes.Contains(raw, []byte(checkText)) {
		t.Fatal("header leaks")
	}
}

// A header comes from a folder anyone may have written to: its cost settings are bounded before they are used.
func TestHeaderWithHostileCostSettingsIsRefusedBeforeAnyKeyWork(t *testing.T) {
	h, _, err := newHeader("correct horse", fast)
	must(t, err)
	for name, change := range map[string]func(*Header){
		"1 GiB of memory": func(h *Header) { h.MemoryKiB = 1 << 20 },
		"time 100":        func(h *Header) { h.Time = 100 },
		"200 lanes":       func(h *Header) { h.Lanes = 200 },
		"time 0":          func(h *Header) { h.Time = 0 },
		"a short salt":    func(h *Header) { h.Salt = h.Salt[:4] },
	} {
		bad := h
		change(&bad)
		raw, err := json.Marshal(bad)
		must(t, err)
		if _, err := parseHeader(raw); !errors.Is(err, ErrWrongPassphrase) {
			t.Errorf("%s: %v", name, err)
		}
	}
	raw, _ := json.Marshal(h)
	if _, err := parseHeader(raw); err != nil {
		t.Fatal(err)
	}
	def := h
	def.Time, def.MemoryKiB, def.Lanes = defaultKDF.Time, defaultKDF.MemoryKiB, defaultKDF.Lanes
	raw, _ = json.Marshal(def)
	if _, err := parseHeader(raw); err != nil {
		t.Fatalf("the settings a real backup uses: %v", err)
	}
}
