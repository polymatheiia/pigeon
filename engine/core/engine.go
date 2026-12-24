// Package core runs the bridge against the local store.
package core

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/util/dbutil"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/bridgeconfig"
	"maunium.net/go/mautrix/bridgev2/commands"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"
	"maunium.net/go/mautrix/mediaproxy"

	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

const (
	owner    = id.UserID("@me:local")
	pageSize = 50
	// Longer than the database's busy timeout.
	releaseTimeout = 15 * time.Second
)

// ErrUnknownChat means there is no chat with that ID.
var ErrUnknownChat = errors.New("unknown chat")

type Config struct {
	DataDir string
	Key     []byte // database key, 32 bytes
	// FileKey seals the files the engine keeps, 32 bytes. Nil means one derived
	// from Key.
	FileKey []byte
	Network bridgev2.NetworkConnector
	Sink    func(localmatrix.Event)
	// HistoryDelaySeconds is the least time between two history requests.
	// Zero means 5.
	HistoryDelaySeconds int
	// ConnectWindow is the time in which at most three connects happen. Zero
	// means an hour.
	ConnectWindow time.Duration
	// Profile is what differs between networks. Nil is Messenger.
	Profile *Profile
	// PairingWait is how long a pairing code can be entered on the phone. Zero
	// means five minutes.
	PairingWait time.Duration
	// Now is the clock of the limit on pairing codes. Nil means time.Now.
	Now func() time.Time
}

type Engine struct {
	cfg  Config
	now  func() time.Time
	log  zerolog.Logger
	db   *dbutil.Database
	st   *store.Store
	reg  *Registry
	sink func(localmatrix.Event)

	mu       sync.Mutex // guards br, haltCode, haltInMemory, relogin, stopBridge and started
	br       *bridgev2.Bridge
	mx       *localmatrix.Connector // br's
	haltCode string
	// haltInMemory means the halt is not on disk and ends with a restart.
	haltInMemory bool
	// relogin means that the halt stays, on disk too, but its bridge runs with no
	// login connected, for the owner to log in again.
	relogin bool
	// leaving means that the owner logs out: nothing uses the bridge, and what the
	// network says about the login ending is no warning.
	leaving       bool
	leavingFailed bool // an error was logged meanwhile
	stopBridge    func()
	started       <-chan struct{} // closed once the bridge has connected or given up
	waitingUntil  time.Time       // zero unless waiting for room to connect

	haltUnwritten  bool       // guarded by mu: the halt is recorded in memory only, its write failed
	haltWriteTried time.Time  // guarded by mu: when that write was last tried again
	restarting     sync.Mutex // held while a stopped bridge is replaced, and to close

	close func()

	login loginState

	historyDelay time.Duration
	historySlot  chan struct{} // held during a history request
	historyDone  time.Time     // end of the last one, guarded by historySlot

	creating    sync.Mutex // held while a chat or group is created
	sendsMu     sync.Mutex
	sends       []time.Time // guarded by sendsMu: when the sends of the last minute were made
	actions     []time.Time // guarded by sendsMu: the same for reactions, edits and unsends
	keyChangeMu sync.Mutex  // one at a time notes a changed key
	receiptsMu  sync.Mutex
	receipted   map[string]string // guarded by receiptsMu: the message a read receipt was last sent for, by chat
	overLogged  atomic.Bool       // the media cache over its limit was already logged
	owed        map[string]bool   // guarded by receiptsMu: chats read here that the network was not yet told about; the store keeps them across a restart
	backupMu    sync.Mutex        // held for the whole of a backup setup, run or restore: two overlapping runs would lose a delete
	numbersMu   sync.Mutex
	numbers     numbers

	// download asks the network for a file.
	download   func(context.Context, networkid.MediaID, map[string]string) (mediaproxy.GetMediaResponse, error)
	mediaLimit int64 // most bytes of cached files

	mediaMu     sync.Mutex // guards fetches, their waiters and mediaClosed
	fetches     map[string]*mediaFetch
	mediaClosed bool
	mediaFiles  sync.Mutex // held while cached files are recorded, used or evicted

	pictures pictureFetcher
	due      scheduler

	stopping atomic.Bool // the bridge is being stopped
}

func bridgeConfig(historyDelaySeconds int, profile *Profile) *bridgeconfig.BridgeConfig {
	cfg := &bridgeconfig.BridgeConfig{
		// Every outgoing text is checked against this prefix. An empty one
		// would turn all messages into commands; NUL cannot be typed.
		CommandPrefix: "\x00um",
		Permissions: bridgeconfig.PermissionConfig{
			"*": {SendEvents: true, Login: true},
		},
		// Without this, direct chats get no name.
		PrivateChatPortalMeta: true,
		// Chats muted on the network are muted here: off unless asked for.
		BridgeMute: true,
		// Old history loads only through LoadOlder: no initial fetch (newBridge
		// allows Messenger one message once its chats are listed), and with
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
	// A network that hands over history gets its own settings: the queue's delay
	// is still the engine's.
	if profile != nil && profile.Backfill != nil {
		cfg.Backfill = *profile.Backfill
		cfg.Backfill.Queue.BatchDelay = historyDelaySeconds
	}
	// Without it Signal's connector adds its own line about a view-once message
	// and has both gone in five minutes.
	cfg.ViewLimitedMedia = profile != nil && profile.HideViewOnce
	return cfg
}

// Open starts the engine on the data in cfg.DataDir. A halted engine opens too,
// but does not connect.
func Open(ctx context.Context, cfg Config) (_ *Engine, err error) {
	if err = os.MkdirAll(cfg.DataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create data directory: %w", err)
	}
	if cfg.HistoryDelaySeconds == 0 {
		cfg.HistoryDelaySeconds = 5
	}
	if cfg.ConnectWindow == 0 {
		cfg.ConnectWindow = time.Hour
	}
	if cfg.PairingWait == 0 {
		cfg.PairingWait = pairingWait
	}
	now := cfg.Now
	if now == nil {
		now = time.Now
	}
	idle := make(chan struct{})
	close(idle)
	// Not the result, which a failing return sets to nil before the cleanup runs.
	e := &Engine{
		started:      idle,
		cfg:          cfg,
		now:          now,
		sink:         cfg.Sink,
		stopBridge:   func() {},
		historyDelay: time.Duration(cfg.HistoryDelaySeconds) * time.Second,
		historySlot:  make(chan struct{}, 1),
		due:          scheduler{gap: dueGap},
		mediaLimit:   maxCacheBytes,
		fetches:      map[string]*mediaFetch{},
	}
	// Messenger's and WhatsApp's connectors both serve their files this way.
	if network, ok := cfg.Network.(interface {
		Download(context.Context, networkid.MediaID, map[string]string) (mediaproxy.GetMediaResponse, error)
	}); ok {
		e.download = network.Download
	}
	if e.sink == nil {
		e.sink = func(localmatrix.Event) {}
	}
	// Once, here: everything the engine reports goes through e.sink.
	e.sink = cfg.Profile.stamped(e.sink)
	if e.haltCode, err = readHalt(cfg.DataDir); err != nil {
		return nil, err
	}
	log, closeLog := openLog(cfg.DataDir, e.haltIfAccountLog, cfg.Profile != nil && cfg.Profile.SharedProcess)
	e.log = log
	if e.db, err = store.OpenDB(filepath.Join(cfg.DataDir, "um.db"), cfg.Key); err != nil {
		closeLog()
		return nil, err
	}
	closeAll := func() {
		if err := e.db.Close(); err != nil {
			log.Err(err).Msg("Failed to close database")
		}
		// The bridge does not wait for all its goroutines. A connection that
		// one of them is using closes only when its query ends.
		for deadline := time.Now().Add(releaseTimeout); e.db.RawDB.Stats().OpenConnections > 0; {
			if time.Now().After(deadline) {
				log.Warn().Msg("Database is still in use after closing")
				break
			}
			time.Sleep(time.Millisecond)
		}
		closeLog()
	}
	defer func() {
		if err != nil {
			closeAll()
		}
	}()
	if e.st, err = store.Open(ctx, e.db); err != nil {
		return nil, err
	}
	box, err := fileBox(cfg)
	if err != nil {
		return nil, err
	}
	e.st.SetFiles(box)
	e.reg = NewRegistry(e.st, e.localMembers)
	// Before anything can write there. Failing leaves files, which harms less than
	// not opening.
	if err := sweepMedia(ctx, e.st, cfg.DataDir); err != nil {
		log.Err(err).Msg("Failed to remove unused files")
	}
	// Here nothing reads a file yet. What fails stays as it was, readable, and is
	// tried again at the next open.
	if err := sealMedia(ctx, e.st, cfg.DataDir); err != nil {
		log.Err(err).Msg("Failed to seal some files kept by an earlier version")
	}
	e.removeTempFiles()
	if e.br, e.mx, err = e.newBridge(ctx); err != nil {
		return nil, err
	}
	stopAndClose := func() {
		e.restarting.Lock()
		defer e.restarting.Unlock()
		e.closeFetches()
		e.mu.Lock()
		stop := e.stopBridge
		e.mu.Unlock()
		stop()
		closeAll()
	}
	if e.haltCode == "" {
		if err = e.start(); err != nil && !errors.Is(err, ErrHalted) {
			e.stopBridge()
			return nil, err
		}
	}
	expiring, stopExpiring := context.WithCancel(context.Background())
	var expiry sync.WaitGroup
	expiry.Go(func() { e.expireMessages(expiring) })
	e.close = sync.OnceFunc(func() {
		stopExpiring()
		expiry.Wait()
		stopAndClose()
	})
	return e, nil
}

// Context is what a call to this engine runs in: what the libraries log while
// serving it is this account's.
func (e *Engine) Context() context.Context {
	return e.log.WithContext(context.Background())
}

// matrix returns the connector of the current bridge.
func (e *Engine) matrix() *localmatrix.Connector {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.mx
}

// newBridge builds a bridge on the open database without starting it, and the
// connector it answers through. The caller installs both together.
func (e *Engine) newBridge(ctx context.Context) (*bridgev2.Bridge, *localmatrix.Connector, error) {
	if err := e.finishLogOut(ctx); err != nil {
		return nil, nil, fmt.Errorf("finish the log out: %w", err)
	}
	matrix := localmatrix.New(e.st, owner, e.onEvent)
	matrix.OnSendError = e.haltIfSendWarning
	matrix.MediaDir = filepath.Join(e.cfg.DataDir, mediaDir)
	matrix.Files = e.st.Files()
	matrix.SharePreviews = e.cfg.Profile != nil && e.cfg.Profile.SharePreviews
	matrix.HideViewOnce = e.cfg.Profile != nil && e.cfg.Profile.HideViewOnce
	matrix.UnsendLine = e.cfg.Profile == nil || !e.cfg.Profile.RemoveUnsent
	br := bridgev2.NewBridge("um", e.db, e.log, bridgeConfig(e.cfg.HistoryDelaySeconds, e.cfg.Profile), matrix, e.cfg.Network, commands.NewProcessor)
	if e.requestsByPolicy() {
		matrix.RequestPolicy = e.cfg.Profile.Requests(br)
	}
	// The network otherwise requests every attachment, and the engine keeps none.
	// Here, after NewBridge: initializing the network makes a new converter.
	if network, ok := e.cfg.Network.(bridgev2.DirectMediableNetwork); ok {
		network.SetUseDirectMedia()
	}
	if network, ok := e.cfg.Network.(bridgev2.MaxFileSizeingNetwork); ok {
		network.SetMaxFileSize(maxFileBytes) // MsgConv.MaxFileSize
	}
	if network, ok := e.cfg.Network.(readStateNetwork); ok {
		network.SetOnThreadReadState(e.threadReadState)
	}
	if network, ok := e.cfg.Network.(keyChangeNetwork); ok {
		network.SetOnKeyChange(e.keyChanged)
	}
	if network, ok := e.cfg.Network.(HistoryNetwork); ok {
		network.SetOnHistory(e.historyChanged)
	}
	// Otherwise stopping the bridge would close the database under the app.
	br.ExternallyManagedDB = true
	if err := br.DB.Upgrade(ctx); err != nil {
		return nil, nil, fmt.Errorf("upgrade bridge database: %w", err)
	}
	if err := e.adoptRequests(ctx); err != nil {
		return nil, nil, err
	}
	if e.takesMissed() {
		if listed, err := chatsListed(ctx, br); err != nil {
			return nil, nil, err
		} else if listed {
			takeMissed(br)
		}
	}
	return br, matrix, nil
}

// listedEvery is how often a running first login is checked for having listed
// all its chats.
var listedEvery = time.Minute

// takeMissed lets a chat with nothing stored here take what it missed. Messenger
// hands that over together with the chat, and with 0 the bridge drops it. An
// encrypted chat costs one request when it first appears, so this waits until a
// first login has listed all of them.
//
// The bridge may be running and reads the number without a lock. It is one word,
// so a reader gets the old or the new one, and either is right at that moment.
//
//go:norace
func takeMissed(br *bridgev2.Bridge) {
	br.Config.Backfill.MaxInitialMessages = 1
}

// takeMissedOnceListed does it for a first login that lists its chats while the
// bridge runs. It returns when that is done or ctx ends.
func (e *Engine) takeMissedOnceListed(ctx context.Context, br *bridgev2.Bridge) {
	ticker := time.NewTicker(listedEvery)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if listed, err := chatsListed(ctx, br); err != nil {
			if ctx.Err() == nil {
				e.log.Err(err).Msg("Failed to check whether the chats are listed")
			}
		} else if listed {
			takeMissed(br)
			return
		}
	}
}

// chatsListed says that a login is stored and that every stored login has
// listed all its chats, so that the ones still to appear come one by one.
func chatsListed(ctx context.Context, br *bridgev2.Bridge) (bool, error) {
	logins, err := br.DB.UserLogin.GetAllForUser(ctx, owner)
	if err != nil {
		return false, fmt.Errorf("read logins: %w", err)
	}
	for _, login := range logins {
		meta, ok := login.Metadata.(*metaid.UserLoginMetadata)
		if !ok || !meta.BackfillCompleted || !meta.E2EEBackfillCompleted {
			return false, nil
		}
	}
	return len(logins) > 0, nil
}

func (e *Engine) Close() {
	e.close()
}

// defaultLogin returns the owner's login on the network.
func defaultLogin(ctx context.Context, br *bridgev2.Bridge) (*bridgev2.UserLogin, error) {
	user, err := br.GetUserByMXID(ctx, owner)
	if err != nil {
		return nil, fmt.Errorf("find user: %w", err)
	}
	login := user.GetDefaultLogin()
	if login == nil {
		return nil, errors.New("not logged in")
	}
	return login, nil
}

// chatCaps returns what the network lets the owner do in the portal's chat.
func chatCaps(ctx context.Context, portal *bridgev2.Portal) (*event.RoomFeatures, error) {
	login, err := defaultLogin(ctx, portal.Bridge)
	if err != nil {
		return nil, err
	}
	return login.Client.GetCapabilities(ctx, portal), nil
}

// Chats returns all chats, newest first.
func (e *Engine) Chats(ctx context.Context) ([]store.Chat, error) {
	chats, err := e.st.Chats(ctx)
	if err != nil {
		return nil, err
	}
	muted, err := e.muted(ctx)
	if err != nil {
		return nil, err
	}
	encrypted, err := e.encrypted(ctx)
	if err != nil {
		return nil, err
	}
	for i := range chats {
		chats[i].Muted = muted[chats[i].ID]
		chats[i].Encrypted = encrypted[chats[i].ID]
	}
	return chats, nil
}

// Messages returns a page of stored messages before the one with time beforeMS and
// ID beforeID (an empty ID: strictly older than beforeMS), oldest first.
// Zero or less means the newest page.
func (e *Engine) Messages(ctx context.Context, chatID string, beforeMS int64, beforeID string) ([]store.Message, error) {
	if beforeMS <= 0 {
		beforeMS = math.MaxInt64
	}
	page, err := e.st.Messages(ctx, chatID, beforeMS, beforeID, pageSize)
	if err != nil {
		return nil, err
	}
	return e.annotate(ctx, page)
}

func (e *Engine) portal(ctx context.Context, chatID string) (*bridgev2.Portal, error) {
	br, err := e.connected()
	if err != nil {
		return nil, err
	}
	portal, err := br.GetPortalByMXID(ctx, id.RoomID(chatID))
	if err != nil {
		return nil, fmt.Errorf("find chat: %w", err)
	} else if portal == nil {
		return nil, ErrUnknownChat
	}
	return portal, nil
}

// sendsPerMinute is the most messages the engine sends in a minute, across all
// chats. A person does not type this fast: it stops a loop in the app from
// becoming a flood the network takes for a bot.
const sendsPerMinute = 30

// actionsPerMinute is the same for what is not a new message: reactions,
// takings back, edits and unsends, across all chats.
const actionsPerMinute = 60

// The codes the app reads in an error's text across the gomobile boundary, which drops everything but the text. A code
// leads the text it belongs to; the app parses it in one place (EngineFault).
const (
	CodeSendRate    = "um:send-rate"
	CodePictureRate = "um:picture-rate"
)

// ErrSendRate means too many messages were sent in the last minute.
var ErrSendRate = errors.New(CodeSendRate + ": sending too fast: wait a moment")

// takeSend counts a send, or refuses it when the last minute was full. give
// takes the count back for a send that turned out not to happen, such as an
// unreadable file: only what leaves counts.
func (e *Engine) takeSend() (give func(), err error) {
	return e.takeIn(&e.sends, sendsPerMinute)
}

// takeIn counts one more in a list of the last minute's times, or refuses it
// when the list holds limit.
func (e *Engine) takeIn(list *[]time.Time, limit int) (give func(), err error) {
	e.sendsMu.Lock()
	defer e.sendsMu.Unlock()
	now := e.now()
	*list = slices.DeleteFunc(*list, func(t time.Time) bool { return now.Sub(t) >= time.Minute })
	if len(*list) >= limit {
		return nil, ErrSendRate
	}
	*list = append(*list, now)
	return sync.OnceFunc(func() {
		e.sendsMu.Lock()
		defer e.sendsMu.Unlock()
		if i := slices.Index(*list, now); i >= 0 {
			*list = slices.Delete(*list, i, i+1)
		}
	}), nil
}

// Send sends a text once. The stored message shows how it went: "sent",
// "failed" or "unknown". It is never sent again by itself.
func (e *Engine) Send(ctx context.Context, chatID, text string) (string, error) {
	portal, err := e.sendable(ctx, chatID)
	if err != nil {
		return "", err
	}
	if err = e.checkLength(ctx, portal, text); err != nil {
		return "", err
	}
	give, err := e.takeSend()
	if err != nil {
		return "", err
	}
	m := outgoing(newMessageID(), chatID, text)
	if err = e.send(ctx, portal, m); err != nil {
		give()
		return "", err
	}
	return m.ID, nil
}

// ErrTooLong means the text is longer than the chat takes. The library does not
// check, and a network may count a refusal against the account.
var ErrTooLong = errors.New("the message is too long for this chat")

// checkLength refuses a text that the chat does not take.
func (e *Engine) checkLength(ctx context.Context, portal *bridgev2.Portal, text string) error {
	caps, err := chatCaps(ctx, portal)
	if err != nil {
		return err
	}
	if limit := caps.MaxTextLength; limit > 0 && utf8.RuneCountInString(text) > limit {
		return fmt.Errorf("%w: at most %d characters", ErrTooLong, limit)
	}
	return nil
}

// ErrNotFailed means there is no failed send to try again.
var ErrNotFailed = errors.New("only a failed message can be sent again")

// Retry sends a failed message once more, and only when asked to. The new message
// takes the failed one's place. A message that is "unknown" may have arrived, so
// it is not sent again.
func (e *Engine) Retry(ctx context.Context, messageID string) (string, error) {
	failed, found, err := e.st.Message(ctx, messageID)
	if err != nil {
		return "", fmt.Errorf("read message: %w", err)
	} else if !found || failed.Status != "failed" {
		return "", ErrNotFailed
	}
	portal, err := e.sendable(ctx, failed.ChatID)
	if err != nil {
		return "", err
	}
	if failed.Media != nil {
		if _, err = os.Stat(failed.Media.Path); err != nil {
			return "", ErrMediaGone
		}
	}
	give, err := e.takeSend()
	if err != nil {
		return "", err
	}
	m := outgoing(newMessageID(), failed.ChatID, failed.Body)
	m.Media = failed.Media
	if quoted, err := e.st.Annotate(ctx, []store.Message{failed}); err == nil && quoted[0].ReplyTo != nil {
		m.ReplyTo = &store.Quote{MessageID: quoted[0].ReplyTo.MessageID}
	}
	// Of two retries only one gets the message, and only that one sends.
	claimed, err := e.st.ReplaceFailed(ctx, messageID, m.ID, m.TimestampMS)
	if err != nil {
		give()
		return "", fmt.Errorf("replace the failed message: %w", err)
	} else if !claimed {
		give()
		return "", ErrNotFailed
	}
	e.sink(localmatrix.Event{Type: "message", ChatID: m.ChatID, MessageID: messageID})
	e.queue(ctx, portal, m)
	return m.ID, nil
}

// sendable returns a chat that a message can be sent to now.
func (e *Engine) sendable(ctx context.Context, chatID string) (*bridgev2.Portal, error) {
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return nil, err
	}
	if chat, _, err := e.st.Chat(ctx, chatID); err != nil {
		return nil, err
	} else if chat.Request {
		return nil, ErrRequest
	}
	return portal, nil
}

func newMessageID() string {
	return "$" + rand.Text()
}

// outgoing is a message of ours that is about to be sent.
func outgoing(messageID, chatID, body string) store.Message {
	return store.Message{
		ID:          messageID,
		ChatID:      chatID,
		SenderID:    string(owner),
		Body:        body,
		Status:      "pending",
		TimestampMS: time.Now().UnixMilli(),
		FromMe:      true,
	}
}

// send stores an outgoing message and queues it.
func (e *Engine) send(ctx context.Context, portal *bridgev2.Portal, m store.Message) error {
	if _, err := e.st.UpsertMessage(ctx, m); err != nil {
		return fmt.Errorf("store message: %w", err)
	}
	e.queue(ctx, portal, m)
	return nil
}

// queue hands a stored pending message to the bridge. This is the one place where
// a message leaves, once per call. After a halt or a stop it is left "failed"
// instead.
func (e *Engine) queue(ctx context.Context, portal *bridgev2.Portal, m store.Message) {
	e.sink(localmatrix.Event{Type: "message", ChatID: m.ChatID, MessageID: m.ID})
	// The chat may have been checked before a halt or a stop. A bridge that was
	// stopped since stays unusable after another has started.
	if br, err := e.bridge(); err != nil || br != portal.Bridge {
		e.notSent(ctx, m)
		return
	}
	portal.Bridge.QueueMatrixEvent(ctx, &event.Event{
		ID:        id.EventID(m.ID),
		Type:      event.EventMessage,
		Sender:    owner,
		RoomID:    id.RoomID(m.ChatID),
		Timestamp: e.eventTime(ctx, m),
		Content:   content(m),
	})
}

// eventTime is the time a sent message carries to the bridge. Before it handles
// an event the bridge tells the network that everything older was read, so in a
// chat with unread messages the time is held just before the oldest of them: a
// message sent without looking at the chat, such as a scheduled one, must not
// read what the owner has not seen.
func (e *Engine) eventTime(ctx context.Context, m store.Message) int64 {
	if chat, found, err := e.st.Chat(ctx, m.ChatID); err != nil || !found || !chat.Unread {
		return m.TimestampMS
	}
	floor, ok, err := e.st.UnseenFloorMS(ctx, m.ChatID, m.ID)
	if err != nil || !ok || floor > m.TimestampMS {
		return m.TimestampMS
	}
	return floor - 1
}

// notSent marks a message that the bridge never got, so it can be sent again.
func (e *Engine) notSent(ctx context.Context, m store.Message) {
	// Left "pending", it reads as "unknown" after a restart, which is safe too.
	if err := e.st.SetStatus(context.WithoutCancel(ctx), m.ID, "failed"); err != nil {
		e.log.Err(err).Msg("Failed to store send status")
		return
	}
	e.sink(localmatrix.Event{Type: "send_status", ChatID: m.ChatID, MessageID: m.ID, Status: "failed"})
}

// setOwed notes whether the network still has to be told that a chat was read
// here. The store keeps it, so a restart does not lose it; the map answers when
// the store could not be written.
func (e *Engine) setOwed(chatID string, owed bool) {
	e.receiptsMu.Lock()
	defer e.receiptsMu.Unlock()
	e.setOwedLocked(chatID, owed)
}

func (e *Engine) setOwedLocked(chatID string, owed bool) {
	if err := e.st.SetReceiptOwed(context.Background(), chatID, owed); err != nil {
		e.log.Err(err).Msg("Failed to store read receipt owed")
	}
	if !owed {
		delete(e.owed, chatID)
		return
	}
	if e.owed == nil {
		e.owed = map[string]bool{}
	}
	e.owed[chatID] = true
}

func (e *Engine) isOwed(chatID string) bool {
	e.receiptsMu.Lock()
	defer e.receiptsMu.Unlock()
	if e.owed[chatID] {
		return true
	}
	owed, err := e.st.ReceiptOwed(context.Background(), chatID)
	if err != nil {
		e.log.Err(err).Msg("Failed to read read receipt owed")
	}
	return owed
}

// MarkRead marks the chat read here and tells the network that it was read up to
// its newest incoming message. The network is told once for each message, and
// only when something was unread here: opening a chat again sends nothing. If
// the network could not be reached then, the next opening tells it. On a
// message request the network is not told.
func (e *Engine) MarkRead(ctx context.Context, chatID string) error {
	changed, err := e.st.SetUnread(ctx, chatID, false)
	if err != nil {
		return fmt.Errorf("mark chat read: %w", err)
	} else if changed {
		e.sink(localmatrix.Event{Type: "read", ChatID: chatID})
		// Owed until it is queued: a refusal below must not lose it.
		e.setOwed(chatID, true)
	}
	if chat, _, err := e.st.Chat(ctx, chatID); err != nil || chat.Request {
		if err == nil {
			e.setOwed(chatID, false)
		}
		return err
	}
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return err
	} else if !e.isOwed(chatID) {
		return nil
	}
	newest, err := e.st.NewestIncomingID(ctx, chatID)
	if err != nil {
		return err
	} else if newest == "" {
		e.setOwed(chatID, false)
		// Nothing to name in a receipt. Noted, so that the network listing the chat
		// again does not make it unread again.
		return e.st.SetSeenMS(ctx, chatID, time.Now().UnixMilli())
	}
	// The bridge that took the portal may have been stopped since.
	if br, err := e.bridge(); err != nil || br != portal.Bridge {
		if err == nil {
			err = ErrStopped
		}
		return err
	}
	e.receiptsMu.Lock()
	e.setOwedLocked(chatID, false)
	if e.receipted[chatID] == newest {
		e.receiptsMu.Unlock()
		return nil
	}
	if e.receipted == nil {
		e.receipted = map[string]string{}
	}
	e.receipted[chatID] = newest
	e.receiptsMu.Unlock()
	portal.Bridge.QueueMatrixEvent(ctx, &event.Event{
		Type:   event.EphemeralEventReceipt,
		RoomID: id.RoomID(chatID),
		Content: event.Content{Parsed: &event.ReceiptEventContent{
			id.EventID(newest): {event.ReceiptTypeRead: {owner: {Timestamp: time.Now()}}},
		}},
		Mautrix: event.MautrixInfo{EventSource: event.SourceEphemeral},
	})
	return nil
}
