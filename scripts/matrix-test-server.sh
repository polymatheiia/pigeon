#!/usr/bin/env bash
# A throwaway Matrix homeserver for MatrixServerTest: Synapse with simplified sliding sync, no federation, reachable
# only from this machine. Its users and their password are for this test, and a run
# needs a fresh server: a user's first device is the one the SDK verifies by itself.
# The emulator reaches it after `adb reverse tcp:8008 tcp:8008` (10.0.2.2 does not on every setup); without that the
# test is skipped.
#   scripts/matrix-test-server.sh start | stop
set -euo pipefail

IMAGE=matrixdotorg/synapse:v1.167.1@sha256:7349ce7195d8154b9aa1ba683cbae695d94b8eae172819bd3b372b94f2eb0550
NAME=pigeon-matrix-test
PASSWORD=throwaway-password

if [ "${1:-}" = stop ]; then
	docker rm -f "$NAME" >/dev/null 2>&1 || true
	echo stopped
	exit
fi
[ "${1:-}" = start ] || { echo "usage: $0 start|stop" >&2; exit 2; }

config='
server_name: "localhost"
pid_file: /tmp/homeserver.pid
listeners:
  - port: 8008
    type: http
    tls: false
    bind_addresses: ["0.0.0.0"]
    resources: [{names: [client]}]
database: {name: sqlite3, args: {database: /tmp/homeserver.db}}
media_store_path: /tmp/media
signing_key_path: /tmp/signing.key
registration_shared_secret: "throwaway"
macaroon_secret_key: "throwaway"
form_secret: "throwaway"
report_stats: false
trusted_key_servers: []
federation_domain_whitelist: []
rc_message: {per_second: 1000, burst_count: 1000}
rc_login:
  address: {per_second: 1000, burst_count: 1000}
  account: {per_second: 1000, burst_count: 1000}
  failed_attempts: {per_second: 1000, burst_count: 1000}
rc_registration: {per_second: 1000, burst_count: 1000}
'
# The port is published on the loopback address only.
docker run -d --name "$NAME" --memory 512m --memory-swap 512m -p 127.0.0.1:8008:8008 -e CONFIG="$config" \
	--entrypoint sh "$IMAGE" -c 'printf "%s" "$CONFIG" > /tmp/hs.yaml &&
		python -m synapse.app.homeserver -c /tmp/hs.yaml --generate-keys && exec python -m synapse.app.homeserver -c /tmp/hs.yaml' >/dev/null

for _ in $(seq 60); do
	curl -sf http://127.0.0.1:8008/_matrix/client/versions >/dev/null && break
	sleep 1
done
for user in alice bob carol; do
	docker exec "$NAME" register_new_matrix_user -u "$user" -p "$PASSWORD" --no-admin -k throwaway http://localhost:8008 >/dev/null
done
echo "running on 127.0.0.1:8008 with @alice:localhost, @bob:localhost and @carol:localhost"
