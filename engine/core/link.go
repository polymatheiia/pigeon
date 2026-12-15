package core

import "context"

// LinkChat gives a one-to-one chat of a network that keeps its messages
// elsewhere (Telegram) a person here. Groups have none.
func (e *Engine) LinkChat(ctx context.Context, network, chatID string, isGroup bool) error {
	_, err := e.st.LinkChat(ctx, network, chatID, isGroup)
	return err
}

// UnlinkChat removes the link, and the person when it was their last chat.
func (e *Engine) UnlinkChat(ctx context.Context, network, chatID string) error {
	return e.st.UnlinkChat(ctx, network, chatID)
}
