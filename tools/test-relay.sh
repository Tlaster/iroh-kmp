#!/usr/bin/env bash
# Run the transport suite against an upstream iroh-relay on a local-only socket.
set -euo pipefail
relay="${1:-iroh-relay}"
scratch="$(mktemp -d)"
port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
cat > "$scratch/relay.toml" <<TOML
http_bind_addr = "127.0.0.1:$port"
enable_quic_addr_discovery = false
enable_metrics = false
TOML
"$relay" --dev --config-path "$scratch/relay.toml" >"$scratch/relay.log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true; wait "$server" 2>/dev/null || true; rm -rf "$scratch"' EXIT
export IROH_KMP_TEST_RELAY="http://127.0.0.1:$port/"
if ! curl --silent --output /dev/null --retry 12 --retry-connrefused --retry-delay 1 "$IROH_KMP_TEST_RELAY"; then
    cat "$scratch/relay.log" >&2
    exit 1
fi
cargo test --locked --manifest-path native/Cargo.toml -- --include-ignored
