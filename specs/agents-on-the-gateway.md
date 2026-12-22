# Agents on one gateway: what a person waits for (2026-12-22)

## What was seen

`opencode run` asked the weft door's `loop_solve` a task on 2026-12-21 (Qwen4-35B-A3B-oQ4e-mtp on :8090). The loop
itself took 6 s; the agent's first answer came after about an hour. `~/.okay-mlx/serve.log` of that window:

- `17013 in, prefill 3206732 ms; 69 out` — opencode's first request (its system prompt and tools, ~17k tokens, nothing
  cached). Unloaded, the same prompt costs `17042 in, prefill 198116 ms`. So ~50 of the 53 minutes were WAITING.
- Before it, ~15 requests of the same 4476-token prompt, 200 tokens out each (a benchmark), mostly `(13 cached)` with
  prefill 35 s .. 43 min; only three found `(4475 cached)` (420 ms .. 70 s). Identical prompts computed again and again.
- `opencode waits for room: 9.1 GB free, 4 generation(s) ... 1 waiting` then `starts ... 300 s passed` (the gate).

## Why, from the code

1. **The log's "prefill" is time to first token.** mlx-scala `Session.timing`: `firstAt - t0`, `t0` at the session's
   construction. With five sessions sharing the MLX thread, it is mostly queueing; the log cannot tell waiting from
   work, so a slow gateway and a crowded one read the same.
2. **No in-flight sharing.** `Session.prefillStep` looks the cache up at start and every `MLX_SCALA_RELOOK_EVERY`
   chunks (2fcc4dc: adopt a longer prefix that APPEARED). But a prefilling session publishes a snapshot only at the
   end (and every `MLX_SCALA_CHECKPOINT` = 16384 tokens), so N identical prompts that start together all compute the
   whole prefix: N times the work, each 1/N of the thread.
3. **No class of request.** The lanes give a decoder a share against a prefill, but among requests it is first come
   first served; a person's agent waits behind a batch job's queue of the same model.
4. **A new agent session starts cold.** opencode's system prompt is the same across its sessions, yet a new session's
   first request had nothing cached (the first two turns of one session did: 17082 of 17873). To find: whether the
   rendered prompt differs (date, cwd, tool list) or the store dropped it (`OKAY_MLX_PREFIX_GB=4`, Qwen4 ~24 KB a token
   = ~400 MB for 17k tokens; the benchmark's 107 MB snapshots and the anchors of many sessions compete for 4 GB).

## What to build, in order

1. **Waiting and work apart** (mlx-scala `Timing` + okay-llm `Gateway` log + okay-mlx `/admin/status`): `Timing` gets
   `prefillWorkNanos` (the sum of the session's own chunk run times; the chunker already measures them) beside the
   wall time to first token. Log: `17013 in, first token 3206 s (prefill 198 s of work); 69 out`. Done when the live
   log shows both and a suite checks the fields (no model: a stub session).
2. **One prefix computed once** (mlx-scala `PrefixCache` + `Session`): an in-flight registry. A session starting a
   prefill whose prompt shares at least `MLX_SCALA_FLIGHT_MIN` (1024) more tokens with a running prefill than with
   anything cached registers a MARK there (the length they share) and feeds nothing while the leader is before the
   mark; the leader cuts a chunk at each mark, publishes a snapshot at it, and the follower adopts it (the adopt path
   of 2fcc4dc). A leader that ends or is cancelled releases its followers (they compute themselves). Done when: on 4B,
   two identical prompts started together compute once (the second's `prefillWorkNanos` under 10 % of the first's) with
   outputs bit-identical to each alone chunked the same way (AdoptSuite's measure), and a follower of a cancelled
   leader still finishes.
3. **Interactive before batch** (okay-mlx `Switching` + `OnThread`): a request has a class — `interactive` (the default:
   opencode, okay-agent, a person) or `batch` (`X-Okay-Class: batch`, or a client named in `OKAY_MLX_BATCH_CLIENTS`).
   Bulk chunks of an interactive prefill go before batch ones; a batch request never holds the room gate against an
   interactive one. Done when: bench/fairness.sh with a batch queue of 4 and one interactive request shows the
   interactive first token within 2× its unloaded time.
4. **Agent system prompts warm** (okay-mlx `PrefixStore`): find why item 4 of "Why" happened (`OKAY_MLX_DUMP` two
   sessions' first prompts, diff); then either keep a client's longest common system prefix pinned on disk (not
   evicted by the LRU of answers) or report that the prompts differ. Done when: a second `opencode run` minutes after
   the first shows its system prompt cached.

Measure each on the live load only with the gateway's own logs (the owner's rule: tune on the live load, promote,
observe); A/B numbers on :8091 with a small model, Qwen4 only when the machine is quiet.
