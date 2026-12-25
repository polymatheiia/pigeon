// Package core runs the bridge against the local store.
package core

import (
	"context"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"github.com/rs/zerolog"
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
	// Profile is what differs between networks. Nil is Messenger: Open puts
	// that in its place.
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

	lifecycle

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
	if profile.Backfill != nil {
		cfg.Backfill = *profile.Backfill
		cfg.Backfill.Queue.BatchDelay = historyDelaySeconds
	}
	// Without it Signal's connector adds its own line about a view-once message
	// and has both gone in five minutes.
	cfg.ViewLimitedMedia = profile.HideViewOnce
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
	if cfg.Profile == nil {
		cfg.Profile = messenger()
	}
	now := cfg.Now
	if now == nil {
		now = time.Now
	}
	idle := make(chan struct{})
	close(idle)
	// Not the result, which a failing return sets to nil before the cleanup runs.
	e := &Engine{
		lifecycle:    lifecycle{started: idle, stopBridge: func() {}},
		cfg:          cfg,
		now:          now,
		sink:         cfg.Sink,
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
	log, closeLog := openLog(cfg.DataDir, e.haltIfAccountLog, cfg.Profile.SharedProcess)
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
	// Before there is a bridge, and before the halt is looked at: this ends it.
	if err = e.finishLogOut(ctx); err != nil {
		return nil, err
	}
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
// connector it answers through. The caller installs both together, and calls
// finishLogOut first.
func (e *Engine) newBridge(ctx context.Context) (*bridgev2.Bridge, *localmatrix.Connector, error) {
	matrix := localmatrix.New(e.st, owner, e.onEvent)
	matrix.OnSendError = e.haltIfSendWarning
	matrix.MediaDir = filepath.Join(e.cfg.DataDir, mediaDir)
	matrix.Files = e.st.Files()
	matrix.SharePreviews = e.cfg.Profile.SharePreviews
	matrix.HideViewOnce = e.cfg.Profile.HideViewOnce
	matrix.UnsendLine = !e.cfg.Profile.RemoveUnsent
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
	if e.cfg.Profile.TakeMissed {
		if listed, err := e.chatsListed(ctx, br); err != nil {
			return nil, nil, err
		} else if listed {
			takeMissed(br)
		}
	}
	return br, matrix, nil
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
