package mobile

// React reacts to a message with an emoji, replacing the owner's earlier
// reaction where the network takes one per person. It returns once the network
// answered; an error says why it did not take it, and nothing changed.
func (s *Session) React(messageID, emoji string) error {
	return s.engine.React(s.ctx(), messageID, emoji)
}

// Unreact takes the owner's reaction with this emoji back.
func (s *Session) Unreact(messageID, emoji string) error {
	return s.engine.Unreact(s.ctx(), messageID, emoji)
}

// Reply sends a text as a reply to a message, in its chat, and returns the
// stored message's ID, as Send does.
func (s *Session) Reply(messageID, text string) (string, error) {
	return s.engine.Reply(s.ctx(), messageID, text)
}

// Edit replaces the text of one of the owner's messages. It returns once the
// network answered.
func (s *Session) Edit(messageID, text string) error {
	return s.engine.Edit(s.ctx(), messageID, text)
}

// Unsend takes one of the owner's messages back. It returns once the network
// answered.
func (s *Session) Unsend(messageID string) error {
	return s.engine.Unsend(s.ctx(), messageID)
}

// DeclineCall turns down the call whose line is messageID on the network, if it still rings and the network allows it.
// It returns once the network took it.
func (s *Session) DeclineCall(messageID string) error {
	return s.engine.DeclineCall(s.ctx(), messageID)
}
