module unifiedmessenger/engine

go 1.26.0

// Go ignores replace lines in dependencies; mautrix-meta needs this one.
// Re-check its go.mod on every upstream bump.
replace github.com/imroc/req/v3 => github.com/beeper/req/v3 v3.0.0-20261112020631-42bebc180e13

require (
	github.com/ncruces/go-sqlite3 v0.39.0
	github.com/stretchr/testify v1.12.1
	go.mau.fi/util v0.11.2-0.20261123232031-42f343a1bef8
)

require (
	github.com/mattn/go-colorable v0.1.14 // indirect
	github.com/mattn/go-isatty v0.0.20 // indirect
	github.com/ncruces/go-sqlite3-wasm/v6 v6.8.35500 // indirect
	github.com/ncruces/julianday v1.0.0 // indirect
	github.com/petermattis/goid v0.0.0-20261109124353-7cfa343ad0ab // indirect
	github.com/rs/zerolog v1.35.1 // indirect
	go.yaml.in/yaml/v3 v3.0.5 // indirect
	golang.org/x/crypto v0.60.0 // indirect
	golang.org/x/exp v0.0.0-20261113113407-e3970619a1a4 // indirect
	golang.org/x/sys v0.51.0 // indirect
	lukechampine.com/adiantum v1.1.1 // indirect
)
