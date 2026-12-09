#!/bin/bash
# fairness.sh PORT MODEL DEPTH_TOKENS: does a session decoding beside another's long prefill keep moving?
# A asks a long prompt (DEPTH_TOKENS of filler) and streams 200 tokens; once its first token is out, B asks its own
# long prompt (the same filler, a different number) and is read. Reports A's pieces in the window B was read (its
# tok/s there), A's largest gap, and B's time to its first token.
PORT=${1:-8090}; MODEL=${2:-mlx-community/Qwen4-35B-A3B-oQ4e-mtp}; DEPTH=${3:-40000}
S=$(mktemp -d)
LINES=$(( DEPTH / 11 ))   # ~11 tokens a line of filler
BIG=$(for i in $(seq 1 $LINES); do printf 'line %d: the quick brown fox jumps over the lazy dog and keeps going. ' $i; done)
ts() { perl -MTime::HiRes=time -ne 'BEGIN{$|=1} printf "%.3f %s", time, $_'; }
body() { printf '{"model":"%s","stream":true,"messages":[{"role":"user","content":"%s"}],"max_tokens":%d,"chat_template_kwargs":{"enable_thinking":false}}' "$MODEL" "$1" "$2"; }
A_PROMPT="Read this and then write a short story about a lighthouse keeper.\n$BIG"
B_PROMPT="Run $RANDOM$RANDOM. Count the lines, then say done.\n$BIG"

curl -sN localhost:$PORT/v1/chat/completions -H 'content-type: application/json' \
  -d "$(body "$A_PROMPT" ${A_TOKENS:-200})" | ts > "$S/a.txt" &
A=$!
# wait for A's first token, so its decode overlaps B's prefill
for i in $(seq 1 600); do grep -q '"content":"[^"]' "$S/a.txt" 2>/dev/null && break; sleep 0.5; done
t0=$(perl -MTime::HiRes=time -e 'printf "%.3f", time')
curl -sN localhost:$PORT/v1/chat/completions -H 'content-type: application/json' \
  -d "$(body "$B_PROMPT" 16)" | ts > "$S/b.txt"
t1=$(grep '"content":"[^"]' "$S/b.txt" | head -1 | awk '{print $1}')
wait $A
grep '"content":"[^"]' "$S/a.txt" | awk -v t0="$t0" -v t1="$t1" '
  $1 >= t0 && $1 <= t1 + 1 { if (p) { g = ($1 - p) * 1000; if (g > m) m = g } p = $1; n++ }
  END { if (n > 1) printf "A: %d tokens in B%s window, largest gap %.0f ms\n", n, "\047s", m;
        else printf "A: no token in B%s window\n", "\047s" }'
awk -v t0="$t0" -v t1="$t1" 'BEGIN { printf "B: first token after %.0f ms\n", (t1 - t0) * 1000 }'
rm -rf "$S"
