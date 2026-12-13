// Package core runs the bridge against the local store.
package core

import (
	"cmp"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"time"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/bridgeconfig"
	"maunium.net/go/mautrix/bridgev2/commands"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

const (
	owner    = id.UserID("@me:local")
	pageSize = 50
)

// ErrUnknownChat means there is no chat with that ID.
var ErrUnknownChat = errors.New("unknown chat")

type Config struct {
	DataDir string
	Key     []byte // database key, 32 bytes
	Network bridgev2.NetworkConnector
	Sink    func(localmatrix.Event)
	// HistoryDelaySeconds is the least time between two history requests.
	// Zero means 5.
	HistoryDelaySeconds int
}

type Engine struct {
	br    *bridgev2.Bridge
	st    *store.Store
	sink  func(localmatrix.Event)
	close func()

	historyDelay time.Duration
	historySlot  chan struct{} // held during a history request
	historyDone  time.Time     // end of the last one, guarded by historySlot
}

func bridgeConfig(historyDelaySeconds int) *bridgeconfig.BridgeConfig {
	return &bridgeconfig.BridgeConfig{
		// Every outgoing text is checked against this prefix. An empty one
		// would turn all messages into commands; NUL cannot be typed.
		CommandPrefix: "\x00um",
		Permissions: bridgeconfig.PermissionConfig{
			"*": {SendEvents: true, Login: true},
		},
		// Without this, direct chats get no name.
		PrivateChatPortalMeta: true,
		// Old history loads only through LoadOlder: no initial fetch, and with
		// no batches allowed the queue itself fetches nothing. The queue stays
		// on because it paces the fetches the network asks for.
		Backfill: bridgeconfig.BackfillConfig{
			Enabled:            true,
			MaxInitialMessages: 0,
			MaxCatchupMessages: 50,
			Queue: bridgeconfig.BackfillQueueConfig{
				Enabled:    true,
				Manual:     true,
				BatchSize:  30,
				BatchDelay: historyDelaySeconds,
				MaxBatches: 0,
			},
		},
	}
}

// Open starts the engine on the data in cfg.DataDir.
func Open(ctx context.Context, cfg Config) (e *Engine, err error) {
	if err = os.MkdirAll(cfg.DataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create data directory: %w", err)
	}
	log, closeLog := openLog(cfg.DataDir)
	db, err := store.OpenDB(filepath.Join(cfg.DataDir, "um.db"), cfg.Key)
	if err != nil {
		closeLog()
		return nil, err
	}
	closeAll := func() {
		if err := db.Close(); err != nil {
			log.Err(err).Msg("Failed to close database")
		}
		closeLog()
	}
	defer func() {
		if err != nil {
			closeAll()
		}
	}()
	st, err := store.Open(ctx, db)
	if err != nil {
		return nil, err
	}
	sink := cfg.Sink
	if sink == nil {
		sink = func(localmatrix.Event) {}
	}
	matrix := localmatrix.New(st, owner, sink)
	delay := cmp.Or(cfg.HistoryDelaySeconds, 5)
	br := bridgev2.NewBridge("um", db, log, bridgeConfig(delay), matrix, cfg.Network, commands.NewProcessor)
	// Otherwise stopping the bridge would close the database under the app.
	br.ExternallyManagedDB = true
	if err = br.DB.Upgrade(ctx); err != nil {
		return nil, fmt.Errorf("upgrade bridge database: %w", err)
	}
	if err = br.Start(ctx); err != nil {
		br.Stop()
		return nil, fmt.Errorf("start bridge: %w", err)
	}
	return &Engine{
		br:           br,
		st:           st,
		sink:         sink,
		historyDelay: time.Duration(delay) * time.Second,
		historySlot:  make(chan struct{}, 1),
		close: sync.OnceFunc(func() {
			br.Stop()
			closeAll()
		}),
	}, nil
}

func (e *Engine) Close() {
	e.close()
}

// Chats returns all chats, newest first.
func (e *Engine) Chats(ctx context.Context) ([]store.Chat, error) {
	return e.st.Chats(ctx)
}

// Messages returns a page of stored messages older than beforeMS, oldest first.
// Zero or less means the newest page.
func (e *Engine) Messages(ctx context.Context, chatID string, beforeMS int64) ([]store.Message, error) {
	if beforeMS <= 0 {
		beforeMS = math.MaxInt64
	}
	return e.st.Messages(ctx, chatID, beforeMS, pageSize)
}

func (e *Engine) portal(ctx context.Context, chatID string) (*bridgev2.Portal, error) {
	portal, err := e.br.GetPortalByMXID(ctx, id.RoomID(chatID))
	if err != nil {
		return nil, fmt.Errorf("find chat: %w", err)
	} else if portal == nil {
		return nil, ErrUnknownChat
	}
	return portal, nil
}

// Send sends a text once. The stored message shows how it went: "sent",
// "failed" or "unknown". It is never sent again by itself.
func (e *Engine) Send(ctx context.Context, chatID, text string) (string, error) {
	if _, err := e.portal(ctx, chatID); err != nil {
		return "", err
	}
	eventID := id.EventID("$" + rand.Text())
	now := time.Now().UnixMilli()
	err := e.st.UpsertMessage(ctx, store.Message{
		ID:          string(eventID),
		ChatID:      chatID,
		SenderID:    string(owner),
		Body:        text,
		Status:      "pending",
		TimestampMS: now,
		FromMe:      true,
	})
	if err != nil {
		return "", fmt.Errorf("store message: %w", err)
	}
	e.sink(localmatrix.Event{Type: "message", ChatID: chatID, MessageID: string(eventID)})
	e.br.QueueMatrixEvent(ctx, &event.Event{
		ID:        eventID,
		Type:      event.EventMessage,
		Sender:    owner,
		RoomID:    id.RoomID(chatID),
		Timestamp: now,
		Content:   event.Content{Parsed: &event.MessageEventContent{MsgType: event.MsgText, Body: text}},
	})
	return string(eventID), nil
}

// MarkRead tells the network that the chat was read up to its newest incoming
// message.
func (e *Engine) MarkRead(ctx context.Context, chatID string) error {
	if _, err := e.portal(ctx, chatID); err != nil {
		return err
	}
	messages, err := e.Messages(ctx, chatID, 0)
	if err != nil {
		return err
	}
	for _, m := range slices.Backward(messages) {
		if m.FromMe {
			continue
		}
		e.br.QueueMatrixEvent(ctx, &event.Event{
			Type:   event.EphemeralEventReceipt,
			RoomID: id.RoomID(chatID),
			Content: event.Content{Parsed: &event.ReceiptEventContent{
				id.EventID(m.ID): {event.ReceiptTypeRead: {owner: {Timestamp: time.Now()}}},
			}},
			Mautrix: event.MautrixInfo{EventSource: event.SourceEphemeral},
		})
		break
	}
	return nil
}
