package core

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode"

	"go.mau.fi/util/exmime"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/localmatrix"
	"pigeon/engine/sealed"
	"pigeon/engine/store"
)

// sendKinds are the kinds of file that can be sent: the message type of each,
// and the name under which a chat says what it takes of it.
var sendKinds = map[string]struct{ message, capability event.MessageType }{
	"photo": {event.MsgImage, event.MsgImage},
	"video": {event.MsgVideo, event.MsgVideo},
	"audio": {event.MsgAudio, event.MsgAudio},
	"voice": {event.MsgAudio, event.CapMsgVoice},
	"file":  {event.MsgFile, event.MsgFile},
}

// SendFile sends a file once, like Send. kind is photo, video, voice, audio or
// file. info holds what the caller knows of the picture or recording. It sends a
// copy of its own, so the source may go once this returns.
func (e *Engine) SendFile(ctx context.Context, chatID, sourcePath, kind, mime, name string, info store.MediaInfo) (string, error) {
	if _, known := sendKinds[kind]; !known {
		return "", errUnknownKind
	}
	mime = headerSafe(mime)
	portal, err := e.sendable(ctx, chatID)
	if err != nil {
		return "", err
	}
	caps, err := chatCaps(ctx, portal)
	if err != nil {
		return "", err
	}
	kind, limit, err := fileKind(caps, kind, mime)
	if err != nil {
		return "", err
	}
	give, err := e.takeSend()
	if err != nil {
		return "", err
	}
	messageID := newMessageID()
	path := e.mediaPath(messageID)
	size, err := sealFile(e.st.Files(), sourcePath, path, limit)
	if err != nil {
		give()
		return "", err
	}
	name = sentName(name, kind, mime)
	m := outgoing(messageID, chatID, name)
	m.Media = &store.Media{Kind: kind, Name: name, MIME: mime, Size: size, Path: path, MediaInfo: info}
	// The copy took time, in which a warning may have come.
	if portal, err = e.sendable(ctx, chatID); err == nil {
		err = e.send(ctx, portal, m)
	}
	if err != nil {
		give()
		e.removeFiles([]string{path})
		return "", err
	}
	return messageID, nil
}

// fileKind returns the kind a file is sent as in a chat that takes these, and the
// largest size it may have: the chat's, but never over what the engine copies.
// A type the chat does not take as its kind is sent as a file.
func fileKind(features *event.RoomFeatures, kind, mime string) (string, int64, error) {
	feature := features.File[sendKinds[kind].capability]
	if feature == nil || feature.GetMimeSupport(mime).Reject() {
		kind, feature = "file", features.File[event.MsgFile]
	}
	if feature == nil {
		return "", 0, errors.New("this chat takes no files")
	}
	// A network may take more than the engine will copy and hold.
	return kind, min(feature.MaxSize, maxFileBytes), nil
}

// sentName is the name a file is sent under. It comes from whichever app shared
// the file.
func sentName(name, kind, mime string) string {
	if name = strings.TrimSpace(headerSafe(name)); name != "" {
		return name
	}
	return kind + cmp.Or(extensions[exmime.Trim(mime)], exmime.ExtensionFromMimetype(mime), ".bin")
}

// headerSafe drops what could end a header line or a quoted value in it. The
// library writes a file's name and type into its upload as they are.
func headerSafe(value string) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || strings.ContainsRune(`"'\`, r) {
			return -1
		}
		return r
	}, value)
}

// content is what the bridge gets for one of our messages.
func content(m store.Message) event.Content {
	message := &event.MessageEventContent{MsgType: event.MsgText, Body: m.Body}
	c := event.Content{Parsed: message}
	if m.ReplyTo != nil {
		message.RelatesTo = (&event.RelatesTo{}).SetReplyTo(id.EventID(m.ReplyTo.MessageID))
	}
	if m.Media == nil {
		return c
	}
	message.MsgType = sendKinds[m.Media.Kind].message
	// The same name in both means there is no caption.
	message.FileName, message.Body = m.Media.Name, m.Media.Name
	message.URL = localmatrix.OutgoingURI(filepath.Base(m.Media.Path))
	message.Info = &event.FileInfo{MimeType: m.Media.MIME, Size: int(m.Media.Size)}
	switch m.Media.Kind {
	case "photo":
		message.Info.Width, message.Info.Height = m.Media.Width, m.Media.Height
	case "video":
		message.Info.Width, message.Info.Height = m.Media.Width, m.Media.Height
		message.Info.Duration = int(m.Media.DurationMS)
	case "voice", "audio":
		// The library takes the duration from here before anywhere else.
		message.Info.Duration = int(m.Media.DurationMS)
	}
	if m.Media.Kind == "voice" {
		message.MSC3245Voice = &event.MSC3245Voice{}
		// In encrypted chats mautrix-meta looks for the mark here.
		c.Raw = map[string]any{"org.matrix.msc3245.voice": map[string]any{}}
	}
	return c
}

// sealFile seals the content of source, which may be sealed itself, as path, if it
// has at least one byte and at most limit. The errors name no file.
func sealFile(box *sealed.Box, source, path string, limit int64) (int64, error) {
	// Before opening: opening a pipe waits for a writer.
	info, err := os.Stat(source)
	switch {
	case err != nil:
		return 0, fmt.Errorf("read the file: %w", withoutPath(err))
	case !info.Mode().IsRegular():
		return 0, errors.New("not a file")
	}
	in, err := box.Open(source)
	if err != nil {
		return 0, fmt.Errorf("read the file: %w", withoutPath(err))
	}
	defer in.Close()
	switch {
	case in.Size() > limit:
		return 0, ErrTooLarge
	case in.Size() == 0:
		return 0, errEmptyFile
	}
	if err = os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return 0, fmt.Errorf("create the media directory: %w", withoutPath(err))
	}
	out, err := box.Create(path)
	if err != nil {
		return 0, fmt.Errorf("create a file: %w", withoutPath(err))
	}
	defer out.Close()
	// Not past the size measured above: a file that grows meanwhile is cut there.
	if _, err = io.Copy(out, in); err != nil {
		return 0, fmt.Errorf("copy the file: %w", withoutPath(err))
	}
	if err = out.Commit(); err != nil {
		return 0, fmt.Errorf("keep the file: %w", withoutPath(err))
	}
	return out.Size(), nil
}
