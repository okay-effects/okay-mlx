#!/bin/bash
# Gateways side by side from versioned binaries (a third, SMALL, below): STABLE (port 8090, the service clients use) and NEXT (port 8091,
# rebuilt from the sources often). Promotion next -> stable is rare and can be undone.
#
#   channels.sh setup      once: adopt the installed binary as the first stable version, make the service run from
#                          channels/stable, add the next service (8091, no model at its start, unloads when idle)
#   channels.sh build      build from the sources, store as a new version, point next at it, restart next, check.
#                          On the PUBLISHED mlx-scala, okay-llm and okay-weft, fetched anew: a publishLocal of the same
#                          version, or an older copy in the cache, does not get in. LOCAL=1: with what is on this machine
#   channels.sh promote    stable := next's version (the old one kept as previous), restart stable, check;
#                          if the new stable does not answer, the old one is put back at once;
#                          refused when next is older than stable (FORCE=1: promoted all the same)
#   channels.sh rollback   stable := previous (they swap, so a second rollback undoes the first), restart, check
#   channels.sh status     versions, what each channel points at, whether each port answers
#   channels.sh small      once: the SMALL service (8093): a small model that stays loaded, never switched, on the stable binary
#   channels.sh prune [N]  delete all but the newest N (default 5) versions no channel points at
#
# Layout (~/.okay-mlx): versions/<id>/{bin/okay-mlx, lib -> ../../lib}   channels/{stable,next,previous} -> ../versions/<id>
# The id is <utc time>-<git sha>[-dirty]. A model needs memory, so NEXT starts with none (OKAY_MLX_NEXT_MODEL names one),
# loads what a request names and unloads it after OKAY_MLX_NEXT_UNLOAD_MINUTES idle; test a big model there only with the stable one unloaded.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HOME_DIR="$HOME/.okay-mlx"
V="$HOME_DIR/versions"; C="$HOME_DIR/channels"
UID_="$(id -u)"
LABEL_STABLE="io.github.okay-effects.okay-mlx"
LABEL_NEXT="io.github.okay-effects.okay-mlx-next"
PORT_STABLE="${PORT:-8090}"
PORT_NEXT="${PORT_NEXT:-8091}"
LABEL_SMALL="io.github.okay-effects.okay-mlx-small"
PORT_SMALL="${PORT_SMALL:-8093}"
PLIST_DIR="$HOME/Library/LaunchAgents"
PB=/usr/libexec/PlistBuddy

die() { echo "channels: $*" >&2; exit 1; }
target() { [ -L "$C/$1" ] && basename "$(readlink "$C/$1")" || echo "-"; }
point() { mkdir -p "$C"; ln -sfn "../versions/$2" "$C/$1"; }   # point <channel> <id>

# the log of a service grown over 50 MB is packed beside it (.<time>.gz) and begun anew: launchd holds the file open
trim_log() {
  local log; log="$($PB -c "Print :StandardErrorPath" "$PLIST_DIR/$1.plist" 2>/dev/null)" || return 0
  [ -f "$log" ] && [ "$(stat -f %z "$log")" -gt 50000000 ] || return 0
  gzip -c "$log" > "$log.$(date +%Y%m%d-%H%M%S).gz" && : > "$log"
}

health() {   # health <port> [seconds]
  for _ in $(seq 1 "${2:-40}"); do curl -sf -m 2 "http://127.0.0.1:$1/health" >/dev/null && return 0; sleep 1; done
  return 1
}
# restart <label>. AbandonProcessGroup: launchd leaves the processes the service started (the forked model gateways of
# /admin/spawn) running when the service restarts — a promotion does not kill the children, the next gateway adopts them
restart() {
  trim_log "$1"
  local pl="$PLIST_DIR/$1.plist"
  if [ -f "$pl" ] && ! $PB -c "Print :AbandonProcessGroup" "$pl" >/dev/null 2>&1; then
    $PB -c "Add :AbandonProcessGroup bool true" "$pl"
    launchctl bootout "gui/$UID_/$1" 2>/dev/null || true; launchctl bootstrap "gui/$UID_" "$pl"
  else launchctl kickstart -k "gui/$UID_/$1"; fi
}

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
  # the next service: the stable one's settings, its own label, port, log, no model until a request names one, gone when idle
  local n="$PLIST_DIR/$LABEL_NEXT.plist"
  cp "$plist" "$n"
  $PB -c "Set :Label $LABEL_NEXT" -c "Set :ProgramArguments:0 $C/next/bin/okay-mlx" -c "Set :ProgramArguments:2 $PORT_NEXT" \
      -c "Set :StandardOutPath $HOME_DIR/serve-next.log" -c "Set :StandardErrorPath $HOME_DIR/serve-next.log" \
      -c "Set :EnvironmentVariables:MLX_MODEL ${OKAY_MLX_NEXT_MODEL:-none}" \
      -c "Delete :EnvironmentVariables:OKAY_MLX_UNLOAD_AFTER" "$n" 2>/dev/null || true
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_PRIORITY string low" "$n" 2>/dev/null || true
  # its own prefix store: two gateways writing one directory evict each other's files (a crash once)
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_PREFIXES string $HOME/.cache/okay-mlx/prefixes-next" "$n" 2>/dev/null || true
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_UNLOAD_AFTER string ${OKAY_MLX_NEXT_UNLOAD_MINUTES:-5}" "$n"
  # the native heap (Immix) grows with garbage and never gives it back: a ceiling makes it collect (a grammar run took 7 GB)
  $PB -c "Add :EnvironmentVariables:GC_MAXIMUM_HEAP_SIZE string ${OKAY_MLX_GC_HEAP:-5g}" "$n" 2>/dev/null || true
  [ -L "$C/next" ] || point next "$(target stable)"
  for l in "$LABEL_STABLE" "$LABEL_NEXT"; do
    launchctl bootout "gui/$UID_/$l" 2>/dev/null || true
    for _ in $(seq 1 40); do launchctl print "gui/$UID_/$l" >/dev/null 2>&1 || break; sleep 0.25; done
    launchctl bootstrap "gui/$UID_" "$PLIST_DIR/$l.plist"
  done
  health "$PORT_STABLE" 60 && echo "stable answers on $PORT_STABLE" || die "stable does not answer"
  health "$PORT_NEXT" 60 && echo "next answers on $PORT_NEXT" || die "next does not answer"
}

# THE SMALL SERVICE (8093): the roles of a pipeline that run on a small model (a controller that steers, a programmer that writes
# code, a title, a summary) beside a big model on the stable service. ONE gateway holds ONE model: with both on 8090 the
# small one is a guest only while the room allows (under memory pressure it takes the big model's place and every request
# for one waits for the other to unload, minutes a time); here the small model has a gateway of its own that never switches
# and never unloads, runs the stable binary (promote and rollback restart it too), and loads in seconds when it is restarted.
small() {
  local plist="$PLIST_DIR/$LABEL_STABLE.plist" n="$PLIST_DIR/$LABEL_SMALL.plist"
  [ -f "$plist" ] || die "no $plist: run setup first"
  cp "$plist" "$n"
  $PB -c "Set :Label $LABEL_SMALL" -c "Set :ProgramArguments:0 $C/stable/bin/okay-mlx" -c "Set :ProgramArguments:2 $PORT_SMALL" \
      -c "Set :StandardOutPath $HOME_DIR/serve-small.log" -c "Set :StandardErrorPath $HOME_DIR/serve-small.log" \
      -c "Set :EnvironmentVariables:MLX_MODEL ${OKAY_MLX_SMALL_MODEL:-mlx-community/Qwen3.5-4B-MLX-4bit}" \
      -c "Delete :EnvironmentVariables:OKAY_MLX_UNLOAD_AFTER" "$n" 2>/dev/null || true
  $PB -c "Delete :EnvironmentVariables:OKAY_MLX_MONITOR_PORT" "$n" 2>/dev/null || true
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_GUESTS string 0" "$n" 2>/dev/null || true
  $PB -c "Add :EnvironmentVariables:OKAY_MLX_PREFIXES string $HOME/.cache/okay-mlx/prefixes-small" "$n" 2>/dev/null || true
  launchctl bootout "gui/$UID_/$LABEL_SMALL" 2>/dev/null || true
  for _ in $(seq 1 40); do launchctl print "gui/$UID_/$LABEL_SMALL" >/dev/null 2>&1 || break; sleep 0.25; done
  launchctl bootstrap "gui/$UID_" "$n"
  health "$PORT_SMALL" 90 && echo "small answers on $PORT_SMALL" || die "small does not answer on $PORT_SMALL"
}

# the small service follows stable (a new binary): restarted when the plist is there; a failure is said, not fatal
restart_small() {
  [ -f "$PLIST_DIR/$LABEL_SMALL.plist" ] || return 0
  restart "$LABEL_SMALL"
  health "$PORT_SMALL" 90 && echo "small restarted on $PORT_SMALL" || echo "channels: small does not answer on $PORT_SMALL" >&2
}

build() {
  [ -L "$C/stable" ] || die "run setup first"
  export MLX_SCALA_LIB="${MLX_SCALA_LIB:-$ROOT/../mlx-scala/native-lib/out/lib}"
  # a big model in memory and the native build page each other: the NEXT one is small, so only it is unloaded
  curl -s -m 60 -X POST "http://127.0.0.1:$PORT_NEXT/admin/unload" -d '{"force":false}' >/dev/null || true
  # the native link wants over 1 GB of heap, which is all sbt takes by itself
  local sbt=(sbt -batch -J-Xmx4g)
  if [ -z "${LOCAL:-}${MLX_SCALA_VERSION:-}${OKAY_LLM_VERSION:-}${WEFT_ABILITIES_VERSION:-}" ]; then
    # their versions do not change when they are published again: no local ones, and no copy kept of them
    rm -rf "$HOME_DIR"/build/cache/https/{sergey-scherbina,okay-effects}.github.io
    # nor sbt's memory of what they ask for: a module added to one of them was missing at the link
    rm -rf "$ROOT"/app/.native/target/{scala-3.3.8,streams/_global}/update
    sbt=(env "COURSIER_CACHE=$HOME_DIR/build/cache" sbt -batch -J-Xmx4g "-Dsbt.ivy.home=$HOME_DIR/build/ivy")
  fi
  (cd "$ROOT" && "${sbt[@]}" "appNative/nativeLink")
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
  # the ids begin with their build's time: a stable installed past next (a binary put in by hand) is not taken back
  [[ "$n" > "$s" || "${FORCE:-}" = 1 ]] || die "next ($n) is older than stable ($s): build first (FORCE=1 promotes it)"
  health "$PORT_NEXT" 5 || die "next does not answer on $PORT_NEXT: nothing promoted"
  point previous "$s"; point stable "$n"
  restart "$LABEL_STABLE"
  if health "$PORT_STABLE" 60; then echo "stable := $n (was $s; channels.sh rollback undoes it)"; restart_small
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
  echo "stable := $p (was $s)"; restart_small
}

status() {
  for c in stable next previous; do
    local port="" ok=""
    case $c in stable) port=$PORT_STABLE;; next) port=$PORT_NEXT;; esac
    [ -n "$port" ] && { health "$port" 1 && ok="answers on $port" || ok="DOWN on $port"; }
    printf '%-9s %-34s %s\n' "$c" "$(target $c)" "$ok"
  done
  [ -f "$PLIST_DIR/$LABEL_SMALL.plist" ] && { health "$PORT_SMALL" 1 && ok="answers on $PORT_SMALL" || ok="DOWN on $PORT_SMALL"; printf '%-9s %-34s %s\n' small "$(target stable)" "$ok"; }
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
  setup) setup;; build) build;; promote) promote;; rollback) rollback;; status) status;; small) small;; prune) prune "${2:-5}";;
  *) sed -n '2,16p' "$0"; exit 1;;
esac
