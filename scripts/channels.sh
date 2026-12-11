#!/bin/bash
# Two gateways side by side from versioned binaries: STABLE (port 8090, the service clients use) and NEXT (port 8091,
# rebuilt from the sources often). Promotion next -> stable is rare and can be undone.
#
#   channels.sh setup      once: adopt the installed binary as the first stable version, make the service run from
#                          channels/stable, add the next service (8091, small model, unloads when idle)
#   channels.sh build      build from the sources, store as a new version, point next at it, restart next, check
#   channels.sh promote    stable := next's version (the old one kept as previous), restart stable, check;
#                          if the new stable does not answer, the old one is put back at once
#   channels.sh rollback   stable := previous (they swap, so a second rollback undoes the first), restart, check
#   channels.sh status     versions, what each channel points at, whether each port answers
#   channels.sh prune [N]  delete all but the newest N (default 5) versions no channel points at
#
# Layout (~/.okay-mlx): versions/<id>/{bin/okay-mlx, lib -> ../../lib}   channels/{stable,next,previous} -> ../versions/<id>
# The id is <utc time>-<git sha>[-dirty]. A model needs memory, so NEXT starts a small model (OKAY_MLX_NEXT_MODEL) and
# unloads it after OKAY_MLX_NEXT_UNLOAD_MINUTES idle; test a big model there only with the stable one unloaded.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HOME_DIR="$HOME/.okay-mlx"
V="$HOME_DIR/versions"; C="$HOME_DIR/channels"
UID_="$(id -u)"
LABEL_STABLE="io.github.okay-effects.okay-mlx"
LABEL_NEXT="io.github.okay-effects.okay-mlx-next"
PORT_STABLE="${PORT:-8090}"
PORT_NEXT="${PORT_NEXT:-8091}"
PLIST_DIR="$HOME/Library/LaunchAgents"
PB=/usr/libexec/PlistBuddy

die() { echo "channels: $*" >&2; exit 1; }
target() { [ -L "$C/$1" ] && basename "$(readlink "$C/$1")" || echo "-"; }
point() { mkdir -p "$C"; ln -sfn "../versions/$2" "$C/$1"; }   # point <channel> <id>

health() {   # health <port> [seconds]
  for _ in $(seq 1 "${2:-40}"); do curl -sf -m 2 "http://127.0.0.1:$1/health" >/dev/null && return 0; sleep 1; done
  return 1
}
restart() { launchctl kickstart -k "gui/$UID_/$1"; }   # restart <label>

setup() {
  local plist="$PLIST_DIR/$LABEL_STABLE.plist" bin="$HOME_DIR/bin/okay-mlx"
  [ -f "$plist" ] || die "no $plist: install the service first (okay-mlx service install)"
  if [ ! -L "$C/stable" ]; then
    [ -x "$bin" ] || die "no $bin"
    local id; id="$(date -u +%Y%m%d-%H%M%S)-installed"
    mkdir -p "$V/$id/bin"; cp "$bin" "$V/$id/bin/okay-mlx"; ln -sfn ../../lib "$V/$id/lib"
    point stable "$id"
    echo "stable := $id (the installed binary)"
  fi
  $PB -c "Set :ProgramArguments:0 $C/stable/bin/okay-mlx" "$plist"
  # the next service: the stable one's settings, its own label, port, log, a small model that goes when idle
  local n="$PLIST_DIR/$LABEL_NEXT.plist"
  cp "$plist" "$n"
  $PB -c "Set :Label $LABEL_NEXT" -c "Set :ProgramArguments:0 $C/next/bin/okay-mlx" -c "Set :ProgramArguments:2 $PORT_NEXT" \
      -c "Set :StandardOutPath $HOME_DIR/serve-next.log" -c "Set :StandardErrorPath $HOME_DIR/serve-next.log" \
      -c "Set :EnvironmentVariables:MLX_MODEL ${OKAY_MLX_NEXT_MODEL:-mlx-community/Qwen3.5-4B-MLX-4bit}" \
      -c "Delete :EnvironmentVariables:OKAY_MLX_UNLOAD_AFTER" "$n" 2>/dev/null || true
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_PRIORITY string low" "$n" 2>/dev/null || true
  # its own prefix store: two gateways writing one directory evict each other's files (a crash once)
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_PREFIXES string $HOME/.cache/okay-mlx/prefixes-next" "$n" 2>/dev/null || true
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_UNLOAD_AFTER string ${OKAY_MLX_NEXT_UNLOAD_MINUTES:-5}" "$n"
  [ -L "$C/next" ] || point next "$(target stable)"
  for l in "$LABEL_STABLE" "$LABEL_NEXT"; do
    launchctl bootout "gui/$UID_/$l" 2>/dev/null || true
    for _ in $(seq 1 40); do launchctl print "gui/$UID_/$l" >/dev/null 2>&1 || break; sleep 0.25; done
    launchctl bootstrap "gui/$UID_" "$PLIST_DIR/$l.plist"
  done
  health "$PORT_STABLE" 60 && echo "stable answers on $PORT_STABLE" || die "stable does not answer"
  health "$PORT_NEXT" 60 && echo "next answers on $PORT_NEXT" || die "next does not answer"
}

build() {
  [ -L "$C/stable" ] || die "run setup first"
  export MLX_SCALA_LIB="${MLX_SCALA_LIB:-$ROOT/../mlx-scala/native-lib/out/lib}"
  # a big model in memory and the native build page each other: the NEXT one is small, so only it is unloaded
  curl -s -m 60 -X POST "http://127.0.0.1:$PORT_NEXT/admin/unload" -d '{"force":false}' >/dev/null || true
  (cd "$ROOT" && sbt -batch "appNative/nativeLink")
  # the native weft (OKAY_MLX_WEFT_PROC=1 runs it as a child) is relinked with it, so it never goes stale: incremental, quick when unchanged
  if [ -x "$ROOT/../okay-weft/run/.native/target/scala-3.3.8/okay-weft-run" ]; then
    (cd "$ROOT/../okay-weft" && sbt -batch "appNative/nativeLink") || echo "channels: the native weft did not relink (kept as it was)" >&2
  fi
  local new="$ROOT/app/.native/target/scala-3.3.8/okay-mlx"
  [ -x "$new" ] || die "no binary at $new"
  local sha dirty=""; sha="$(git -C "$ROOT" rev-parse --short HEAD)"
  git -C "$ROOT" diff --quiet HEAD 2>/dev/null || dirty="-dirty"
  local id; id="$(date -u +%Y%m%d-%H%M%S)-$sha$dirty"
  mkdir -p "$V/$id/bin"; cp "$new" "$V/$id/bin/okay-mlx"; chmod +x "$V/$id/bin/okay-mlx"; ln -sfn ../../lib "$V/$id/lib"
  point next "$id"
  restart "$LABEL_NEXT"
  health "$PORT_NEXT" || die "next ($id) does not answer on $PORT_NEXT; stable is untouched"
  echo "next := $id on $PORT_NEXT"
}

promote() {
  local n s; n="$(target next)"; s="$(target stable)"
  [ "$n" != "-" ] || die "no next"
  [ "$n" != "$s" ] || die "next is already stable ($s)"
  health "$PORT_NEXT" 5 || die "next does not answer on $PORT_NEXT: nothing promoted"
  point previous "$s"; point stable "$n"
  restart "$LABEL_STABLE"
  if health "$PORT_STABLE" 60; then echo "stable := $n (was $s; channels.sh rollback undoes it)"
  else
    echo "stable $n does not answer: putting $s back" >&2
    point stable "$s"; restart "$LABEL_STABLE"; health "$PORT_STABLE" 60 || die "stable $s does not answer either"
    die "promotion undone, stable is $s"
  fi
}

rollback() {
  local p s; p="$(target previous)"; s="$(target stable)"
  [ "$p" != "-" ] || die "no previous version"
  point previous "$s"; point stable "$p"
  restart "$LABEL_STABLE"
  health "$PORT_STABLE" 60 || die "stable $p does not answer on $PORT_STABLE"
  echo "stable := $p (was $s)"
}

status() {
  for c in stable next previous; do
    local port="" ok=""
    case $c in stable) port=$PORT_STABLE;; next) port=$PORT_NEXT;; esac
    [ -n "$port" ] && { health "$port" 1 && ok="answers on $port" || ok="DOWN on $port"; }
    printf '%-9s %-34s %s\n' "$c" "$(target $c)" "$ok"
  done
  echo "versions:"; ls -1 "$V" 2>/dev/null | sed 's/^/  /'
}

prune() {
  local keep="${1:-5}" n=0 id
  for id in $(ls -1 "$V" | sort -r); do
    n=$((n+1)); [ "$n" -le "$keep" ] && continue
    local used=0; for c in stable next previous; do [ "$(target $c)" = "$id" ] && used=1; done
    [ $used = 1 ] || { rm -rf "${V:?}/$id"; echo "removed $id"; }
  done
}

case "${1:-}" in
  setup) setup;; build) build;; promote) promote;; rollback) rollback;; status) status;; prune) prune "${2:-5}";;
  *) sed -n '2,15p' "$0"; exit 1;;
esac
