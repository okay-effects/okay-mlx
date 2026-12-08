# SPRINT — okay-mlx

## Now: Qwen4 reliable and managed (opened 2026-12-08, the owner: "write it into the sprint and do it")

Context: Qwen4-35B-A3B on a 36 GB Mac stopped answering in OpenChamber (a reload per memory fit dropped the prefix cache,
100k-token cold prefills, retries queued behind ghosts). Landed 2026-12-08: cache to disk before close and in pauses
(mlx-scala d182524), per-session dedupe of stale requests, checkpoints every 16k tokens of a prefill, `/admin/cancel|slots|
prefixes`, prefill progress and `prefix_cache` in `/admin/status`, light requests stay on the loaded model, keep-alive
for streams + client-gone cancel (4ff6869), hot experts and in-place reslot for Qwen4 (mlx-scala; whole 38 tok/s 17 GB,
64 hot 25.6 tok/s 7 GB, 32 hot 24 tok/s 4.5 GB). Details: AGENTS.md "Qwen4 managed", "Keep-alive and Qwen4's hot experts".
In order; each: its own test or measurement, then commit + push, the service reinstalled with `scripts/update.sh`.

- [ ] **q4-resident** — the load and ladder rules size Qwen4 by its files (35.2 GB) but its resident set is ~17 GB (the 12.8 GB
  n-gram table stays on disk, rows read by range). `Memory.bytes(dir)` for the ladder should be the resident bytes
  (files minus `Qwen4Names.tables`), so a machine with room goes back to WHOLE (38 tok/s) by itself after ten easy
  minutes, and `tooHot` stops counting mapped-file bytes as held. Done when: unit tests on the numbers, and a live run
  that goes 32 → 0 with room and 0 → 32 when a balloon process takes the room, with no request failing and the prefix
  cache hit after each change.
- [ ] **q4-readahead** — read ahead for Qwen4's hot experts as Qwen3.5's (the next layer's router on this layer's input
  guesses the picks, misses read on a daemon thread while the GPU computes; `ExpertCache.prefetch`). Hot decode is
  24 tok/s at 32 slots against 38 whole: the misses and the CPU round trip per layer are the gap. Done when: greedy
  answer unchanged (Qwen4HotSuite), tok/s at 32 and 64 slots before/after in bench/history.tsv.
- [ ] **q4-mtp-hot** — MTP drafts with hot experts. Today drafts and guesses are off whenever slots > 0 ("a pass of seven
  tokens wants up to 56 experts a layer"). But Qwen4's moe already falls back to the mapped full tensors when a pass picks
  more distinct experts than slots, so drafting may work at the price of those fallbacks: measure acceptance and tok/s
  with 3 drafts at 64 and 128 slots (and with the union of the draft pass's picks read into the slots first). Done when:
  a table whole / hot-no-drafts / hot+drafts in bench/history.tsv, and the setting per model that wins (Settings.drafts).
- [ ] **q4-kv8** — 8-bit KV for Qwen4's full-attention layers (24 KB a token: a 100k snapshot is 2.4 GB, in memory and on
  disk; 8 bits halve it). Needs attention over quantized K/V (okm kernel or MLX quantized matmul), the sparse indexer
  unchanged, the snapshot format versioned ("prefix 2"; old files ignored). Done when: logits within the bf16 noise
  of the dense run on the Qwen4 reference prompts, decode and prefill speed not worse at 32k, snapshot bytes halved.
  (okay-mlx BACKLOG's earlier sizing — "not now" for the 35B — was for Qwen3.6 whose KV is 20 KB in one layer of four;
  Qwen4's disk store and persist-before-close make the bytes matter now.)
- [ ] **metrics** — `/admin/metrics` (Prometheus text) and `/admin/status` history: decode and prefill speed per
  generation (a ring of the last 50), prefix cache hits/misses/bytes (memory, disk), checkpoints written/resumed, persists
  (count, seconds), ladder moves and reloads (with the reason), requests waited/dropped/cancelled/keep-alives sent,
  memory room and pressure sampled every 30 s (the idle thread has it), swap used. Events: `slots.changed`,
  `prefix.persisted`, `generation.cancelled` on `/mcp`. Done when: a curl shows them moving over a scripted run and
  Events carry the new kinds.
- [ ] **panel-qwen4** — the desktop panel (desktop/): prefill progress bar per generation, ladder state (slots, why),
  prefix cache sizes, buttons Cancel all / Slots (0, 16, 32, 64) / Persist cache / Clear memory cache, over the new
  routes; the menu-bar item shows "prefill 43%". Done when: seen live on the Mac (screenshot).
- [ ] **tests-gateway** — unit tests with no model for what landed without them: `Early` (head once, comment after idle,
  gateway head dropped, write failure cancels the token), `Switching.sessionKey` (same session same key, other system
  prompt other key), `Switching.Token` attach/cancel order, `Memory` rules for the resident-size change.
- [ ] **soak** — a scripted reliability run (bench/soak.scala, scala-cli, no Python): an opencode-like conversation grown to
  100k tokens over 30 turns on Qwen4, a memory balloon taking and giving back 8–16 GB, a client killed mid-prefill, an
  unload and a service restart in the middle; asserts: every answered turn ≤ 60 s after the first, cached_tokens
  ≥ 90% of the conversation after each interruption, no generation left running, no request failed that had a client.
  Done when: green twice in a row; the numbers in bench/history.tsv.

## Backlog (see BACKLOG.md "Qwen4 managed") — not scheduled: room-measure calibration, a heartbeat for non-streaming
requests, disk-store eviction by value, batched Qwen4 decode, Metal sparse-attention kernel, Qwen4 LoRA.

## Done (older)

