#!/bin/bash
# The binary before the last scripts/update.sh back, the service restarted.
set -e
BIN="$HOME/.okay-mlx/bin/okay-mlx"
[ -f "$BIN.backup" ] || { echo "no $BIN.backup"; exit 1; }
cp "$BIN.backup" "$BIN" && chmod +x "$BIN"
launchctl kickstart -k "gui/$(id -u)/io.github.okay-effects.okay-mlx"
for _ in $(seq 1 30); do
  curl -sf "http://127.0.0.1:${PORT:-8090}/health" >/dev/null && { echo "rolled back"; exit 0; }
  sleep 1
done
echo "the service does not answer"; exit 1
