package instagram_test

import "go.mau.fi/mautrix-meta/pkg/igconnector"

func igParams(display, username string) igconnector.DisplaynameParams {
	return igconnector.DisplaynameParams{DisplayName: display, Username: username}
}
