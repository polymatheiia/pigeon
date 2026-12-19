package store

import (
	"context"
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

// TestMeasureSearchOn200kMessages records how long a typical search takes on a large store (owner decision 4:
// move to FTS5 only if it takes over 200 ms). It is slow to set up, so it runs only with UM_MEASURE_SEARCH=1:
//
//	UM_MEASURE_SEARCH=1 go test ./store -run MeasureSearch -v -timeout 20m
func TestMeasureSearchOn200kMessages(t *testing.T) {
	if os.Getenv("UM_MEASURE_SEARCH") == "" {
		t.Skip("set UM_MEASURE_SEARCH=1")
	}
	s := openAt(t, filepath.Join(t.TempDir(), "um.db"))
	words := strings.Fields("hello there dinner tomorrow meeting later photo thanks sorry running late coffee weekend train station birthday lunch money tickets home work call please maybe tonight movie game office project report budget holiday flight hotel doctor garden")
	rng := rand.New(rand.NewSource(1))
	const chats, messages = 400, 200_000
	require.NoError(t, s.DB().DoTxn(ctx, nil, func(ctx context.Context) error {
		for c := 0; c < chats; c++ {
			_, err := s.DB().Exec(ctx, `INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms, folded_name) VALUES ($1, $2, '', 'messenger', 'me', false, 1, $3)`,
				fmt.Sprintf("c%d", c), fmt.Sprintf("Person %d", c), fmt.Sprintf("person %d", c))
			if err != nil {
				return err
			}
		}
		for i := 0; i < messages; i++ {
			var b strings.Builder
			for w := 0; w < 4+rng.Intn(10); w++ {
				b.WriteString(words[rng.Intn(len(words))])
				b.WriteByte(' ')
			}
			body := b.String()
			if i%5000 == 0 {
				body += "zanzibar"
			}
			_, err := s.DB().Exec(ctx, `INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me, folded) VALUES ($1, $2, 'x', 'X', $3, 'sent', $4, false, $5)`,
				fmt.Sprintf("m%d", i), fmt.Sprintf("c%d", i%chats), body, int64(i), Fold(body))
			if err != nil {
				return err
			}
		}
		return nil
	}))
	for _, q := range []string{"zanzibar", "dinner", "dinner tomorrow", "hel", "sorry running late", "nomatchatall"} {
		var took []time.Duration
		for i := 0; i < 5; i++ {
			start := time.Now()
			hits, err := s.Search(ctx, q, 50)
			require.NoError(t, err)
			took = append(took, time.Since(start))
			_ = hits
		}
		sort.Slice(took, func(i, j int) bool { return took[i] < took[j] })
		t.Logf("search %-20q median %v worst %v", q, took[2], took[4])
	}
}
