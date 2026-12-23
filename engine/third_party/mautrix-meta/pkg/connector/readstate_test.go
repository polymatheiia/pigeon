package connector

import (
	"context"
	"testing"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"

	"go.mau.fi/mautrix-meta/pkg/messagix/table"
)

// tell runs what the bridge runs after it handled evt, and returns what was told.
func tell(t *testing.T, make func(m *MetaClient) bridgev2.RemoteEvent) (told []ThreadReadState) {
	t.Helper()
	main := &MetaConnector{}
	main.SetOnThreadReadState(func(_ context.Context, _ *bridgev2.Portal, state ThreadReadState) { told = append(told, state) })
	m := &MetaClient{Main: main, UserLogin: &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "42"}}}
	make(m).(bridgev2.RemotePostHandler).PostHandle(context.Background(), &bridgev2.Portal{Portal: &database.Portal{}})
	return told
}

func expect(t *testing.T, told []ThreadReadState, want ThreadReadState) {
	t.Helper()
	if len(told) != 1 || told[0] != want {
		t.Fatalf("told %+v, want %+v", told, want)
	}
}

func TestAListedThreadTellsItsReadState(t *testing.T) {
	expect(t, tell(t, func(m *MetaClient) bridgev2.RemoteEvent {
		return &FBChatResync{m: m, Raw: &table.LSDeleteThenInsertThread{LastActivityTimestampMs: 20, LastReadWatermarkTimestampMs: 10, SnippetSenderContactId: 7}}
	}), ThreadReadState{LastActivityMS: 20, ReadUpToMS: 10})
	expect(t, tell(t, func(m *MetaClient) bridgev2.RemoteEvent {
		return &FBChatResync{m: m, Update: &table.LSUpdateOrInsertThread{LastActivityTimestampMs: 20, LastReadWatermarkTimestampMs: 10, SnippetSenderContactId: 42}}
	}), ThreadReadState{LastActivityMS: 20, ReadUpToMS: 10, Quiet: true})
	expect(t, tell(t, func(m *MetaClient) bridgev2.RemoteEvent {
		return &FBChatResync{m: m, Raw: &table.LSDeleteThenInsertThread{LastActivityTimestampMs: 20, IsAdminSnippet: true, SnippetSenderContactId: 7}}
	}), ThreadReadState{LastActivityMS: 20, Quiet: true})
}

func TestAResyncWithoutAThreadTellsNothing(t *testing.T) {
	if told := tell(t, func(m *MetaClient) bridgev2.RemoteEvent { return &FBChatResync{m: m} }); len(told) != 0 {
		t.Fatalf("told %+v", told)
	}
}

func TestReadingElsewhereTellsHowFar(t *testing.T) {
	expect(t, tell(t, func(m *MetaClient) bridgev2.RemoteEvent {
		return m.markThreadReadEvent(handlerParams{}, &table.LSMarkThreadReadV2{LastReadWatermarkTimestampMs: 30})
	}), ThreadReadState{ReadUpToMS: 30})
}
