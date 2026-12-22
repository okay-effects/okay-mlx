#!/bin/bash
# classes.sh PORT MODEL: an interactive request behind a batch queue. First its time to first token alone, then with
# N (4) batch requests (`X-Okay-Class: batch`, DEPTH tokens each, distinct) asked just before it. Done when the
# second is within 2x the first (SPRINT "Interactive before batch").
PORT=${1:-8090}; MODEL=${2:-mlx-community/Qwen4-35B-A3B-oQ4e-mtp}; N=${N:-4}; DEPTH=${DEPTH:-4000}; MINE=${MINE:-2000}
S=$(mktemp -d)
filler() { for i in $(seq 1 $(( $1 / 11 ))); do printf 'line %d: the quick brown fox jumps over the lazy dog. ' $i; done; }
body() { printf '{"model":"%s","stream":true,"messages":[{"role":"user","content":"%s"}],"max_tokens":%d,"chat_template_kwargs":{"enable_thinking":false}}' "$MODEL" "$1" "$2"; }
now() { perl -MTime::HiRes=time -e 'printf "%.3f", time'; }
first() {  # seconds from now to the first content token of an interactive request
  local t0; t0=$(now)
  curl -sN localhost:$PORT/v1/chat/completions -H 'content-type: application/json' -A classes \
    -d "$(body "$1" 8)" | grep -m1 '"content":"[^"]' > /dev/null
  echo "$(now) - $t0" | bc
}
ALONE=$(first "Run $RANDOM$RANDOM. Say ok.\n$(filler $MINE)")
for i in $(seq 1 $N); do
  curl -sN localhost:$PORT/v1/chat/completions -H 'content-type: application/json' -H 'x-okay-class: batch' \
    -A classes-batch -d "$(body "Job $i $RANDOM$RANDOM. Count the lines.\n$(filler $DEPTH)" 16)" \
    > "$S/b$i.txt" &
done
sleep 2
CROWD=$(first "Run $RANDOM$RANDOM. Say ok.\n$(filler $MINE)")
wait
echo "interactive first token: alone ${ALONE} s, behind $N batch ${CROWD} s (ratio $(echo "scale=2; $CROWD / $ALONE" | bc))"
rm -rf "$S"
