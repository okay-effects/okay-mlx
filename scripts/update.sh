#!/bin/bash
# Build the native gateway, install it as the service's binary (the old one kept as okay-mlx.backup), restart the
# service, check it answers. `scripts/rollback.sh` puts the backup back. A model loaded is unloaded first (the build and
# a 35B model in a 36 GB machine page each other).
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BIN="$HOME/.okay-mlx/bin/okay-mlx"
SERVICE="io.github.okay-effects.okay-mlx"
PORT="${PORT:-8090}"
export MLX_SCALA_LIB="${MLX_SCALA_LIB:-$ROOT/../mlx-scala/native-lib/out/lib}"

curl -s -m 60 -X POST "http://127.0.0.1:$PORT/admin/unload" -d '{"force":false}' >/dev/null || true
cd "$ROOT" && sbt -batch "appNative/nativeLink"
NEW="$ROOT/app/.native/target/scala-3.3.8/okay-mlx"
[ -x "$NEW" ] || { echo "no binary at $NEW"; exit 1; }
[ -f "$BIN" ] && cp "$BIN" "$BIN.backup"
cp "$NEW" "$BIN" && chmod +x "$BIN"
launchctl kickstart -k "gui/$(id -u)/$SERVICE"
for _ in $(seq 1 30); do
  curl -sf "http://127.0.0.1:$PORT/health" >/dev/null && { echo "ok: $(curl -s "http://127.0.0.1:$PORT/admin/status" | head -c 200)"; exit 0; }
  sleep 1
done
echo "the service does not answer: scripts/rollback.sh"; exit 1
