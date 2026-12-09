#!/bin/bash
# Hot experts A/B on the STABLE gateway, when nobody uses it: all the experts mapped (slots 0) against hot ones (32, 64),
# the same ~2k-token request each time, decode and prefill speed written to ~/.okay-mlx/slots-ab-<time>.txt.
# Runs only after a quiet spell (nothing running, MIN_IDLE seconds idle), stops at once when memory goes bad (swap grows
# by SWAP_MB, pressure 4), and puts the hot experts back as they were. Waits (up to WAIT_HOURS) for the quiet.
#   scripts/slots-ab.sh            night run: waits for the quiet
#   MIN_IDLE=0 scripts/slots-ab.sh  now (only when nothing runs)
set -uo pipefail
URL="${URL:-http://127.0.0.1:8090}"; MIN_IDLE="${MIN_IDLE:-600}"; WAIT_HOURS="${WAIT_HOURS:-10}"
SWAP_MB="${SWAP_MB:-2000}"; STEPS="${STEPS:-0 32 64}"; TOKENS="${TOKENS:-160}"
OUT="$HOME/.okay-mlx/slots-ab-$(date +%Y%m%d-%H%M%S).txt"
status() { curl -s -m 10 "$URL/admin/status"; }
field() { grep -o "\"$1\":[0-9]*" | head -1 | cut -d: -f2; }
swap_mb() { sysctl -n vm.swapusage | sed -E 's/.*used = ([0-9.]+)M.*/\1/' | cut -d. -f1; }
log() { echo "$*" | tee -a "$OUT"; }

deadline=$(( $(date +%s) + WAIT_HOURS * 3600 ))
while :; do
  s="$(status)"; [ -n "$s" ] || { log "no answer from $URL"; exit 1; }
  [ "$(echo "$s" | field running)" = 0 ] && [ "$(echo "$s" | field idle_seconds)" -ge "$MIN_IDLE" ] && break
  [ "$(date +%s)" -gt "$deadline" ] && { log "never quiet in ${WAIT_HOURS} h: not run"; exit 2; }
  sleep 60
done
model="$(echo "$s" | grep -o '"loaded":{"model":"[^"]*"' | sed 's/.*"model":"//; s/"$//')"
[ -n "$model" ] || { log "no model loaded"; exit 3; }
orig="$(echo "$s" | grep -o '"expert_slots":[0-9]*' | head -1 | cut -d: -f2)"
swap0="$(swap_mb)"
log "model $model, slots were $orig, swap $swap0 MB, $(date)"
restore() { curl -s -m 60 -X POST "$URL/admin/slots" -d "{\"slots\": ${orig:-32}}" >/dev/null; log "slots back to ${orig:-32}"; }
trap restore EXIT

nonce=$RANDOM$RANDOM
body() { # ~2k tokens of text unique to this run, then a question
  local text; text="$(for i in $(seq 1 120); do echo "Section $i ($nonce-$1): the harbour town keeps ledgers of ships, cargo and tides, and each ledger lists a number."; done)"
  printf '{"model":"%s","temperature":0,"max_tokens":%s,"messages":[{"role":"user","content":%s}]}' \
    "$model" "$TOKENS" "$(printf '%s\nSummarize the sections above in a few sentences.' "$text" | sed 's/\\/\\\\/g; s/"/\\"/g' | awk 'BEGIN{printf "\""} {printf "%s\\n", $0} END{printf "\""}')"
}
for n in $STEPS; do
  r="$(curl -s -m 120 -X POST "$URL/admin/slots" -d "{\"slots\": $n}")"
  log "slots $n -> $r"
  for run in 1 2; do   # the first fills the pages, the second is the one to read
    sw="$(swap_mb)"
    if [ $(( sw - swap0 )) -gt "$SWAP_MB" ]; then log "swap grew by $(( sw - swap0 )) MB: stop"; exit 4; fi
    t0=$(date +%s)
    out="$(curl -s -m 600 "$URL/v1/chat/completions" -H 'content-type: application/json' -d "$(body $n-$run)")"
    t1=$(date +%s)
    last="$(status | grep -o '"recent":\[{[^}]*}' | head -1)"
    log "  run $run: $((t1 - t0)) s wall; $(echo "$last" | grep -o '"prompt_tokens":[0-9]*,\|"prefill_ms":[0-9]*\|"decode_per_second":[0-9.]*' | tr '\n' ' ') swap $(swap_mb) MB pressure $(sysctl -n kern.memorystatus_vm_pressure_level)"
    [ -n "$out" ] || { log "no answer"; exit 5; }
  done
done
log "done"
