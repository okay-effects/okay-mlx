#!/bin/bash
# Build from the sources into NEXT (:8091), and promote it to stable (:8090) — the old way in one step. For a safe
# flow run `scripts/channels.sh build`, try next, and `scripts/channels.sh promote` only when it is good.
set -e
D="$(cd "$(dirname "$0")" && pwd)"
"$D/channels.sh" build && "$D/channels.sh" promote
