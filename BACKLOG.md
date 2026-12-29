# BACKLOG — okay-mlx

- **The decode port** (operator, 2026-11-03): a per-step decoding hook in the gateway (mask / force / bias): tool
  calls by the schema's grammar, secrets that cannot be printed, identifiers from symdex. okay-agent
  specs/in-generation.md, stage 2. Lessons attach here once `specs/lesson-revision.md` lands: a lesson's constraint is
  live only while its status is `Active` (a `Superseded`/`Retired` lesson never masks tokens).
- **Lesson revision** (owner, 2026-12-10): lessons revisable by results — refine, replace, retire, merge; a lifecycle
  (`Proposed`/`Active`/`NeedsReview`/`Superseded`/`Retired`) and revision events. Spec: `specs/lesson-revision.md`.
  Stages R1–R4 (store → verbs → routes/MCP → skill). The decode port hangs its constraints off the `Active` status.
- **KV snapshots and forks**: snapshot, fork (copy-on-write), save/load a session's KV cache. Stage 3 there.
- **Drafts in the usage**: accepted drafts (FreeToken's `draft_n`, `draft_n_accepted`) in okay-llm's timing/usage,
  not only the log.
- **Runtime memory knobs**: `OKAY_MLX_CACHE_GB` / `OKAY_MLX_PREFIX_GB` changeable through a control route without a
  restart (FreeToken's elastic re-allocation, `server/control_api.py`); pools' occupancy in a stats route.
- **A guest beside a 35B never loads**: `Switching.guestFor` wants half the loaded model's size *and* 8 GB *and*
  `OKAY_MLX_GUEST_MARGIN_GB` (4) of room ~6.5 GB free; Qwen4 leaves 1.6–8.4 GB, so a small model named by a request
  (a title, a summary on the 4B) still switches the big one out — 236 loads of the 4B, 0 guests in the log. A guest
  smaller than the margin should count against the margin, not the free room: a 2.4 GB 4B beside Qwen4 costs a page
  cache's worth, not a switch's ten minutes of prefill.
- **Panel: downloads queued** — several downloads at once, a queue view, pause; now one at a time.
- **Panel: per-client default model** — which model each client (Claude Code, opencode) gets when it names none;
  now the one in memory. Needs the client known in `Switching.wanted` (see SPRINT live-work's ThreadLocal).
- **Panel: notarized build** — the app is ad-hoc signed; a Developer ID + notarization would remove the Gatekeeper
  prompt (needs the owner's Apple account).
- **For okay-desk's line, when it asks** (okay-desk specs/phone.md; 2026-11-15): okay-desk's benches read through
  mlx-scala directly (`FrameRead`, `QwenReading`), so none of these blocks its phone work — they make the gateway
  useful to the line and to other clients:
  `POST /v1/score {model, prompt, options[]}` (each option's log-probability, one packed forward, as okay-llm's
  `Qwen3Compute.score`) — routers and frame lines over HTTP; OpenAI `logprobs`/`top_logprobs`; a request's grammar
  (`response_format: json_schema`) for clients that write JSON; `POST /admin/batch` (a JSONL of requests, results to
  a file, resumable) for the teacher's overnight corpora on the 35B.
- **Speed, by expected gain** (2026-11-15; one request is already at mlx_lm's: 35B-A3B 105 vs 109 tok/s, 27B 18.8 vs
  19.4 — bench/history.tsv):
  1. **Batched decode across requests**: requests now take turns on the one MLX thread a token at a time, so N agents
     share one stream's throughput. Decode is bound by reading the weights; one step for B sequences reads them once
     — throughput near-linear in B for a few sequences, each one barely slower. Needs per-sequence KV caches stacked
     (padding or ragged attention), the hybrid models' linear states per row, the prefix cache per sequence.
     Measure: 2 and 4 concurrent Claude Code / opencode sessions, total and per-session tok/s.
  2. **A draft model for the dense 27B** (no MTP layer of its own): Qwen3.5-0.8B or 2B with the same tokenizer drafts,
     the 27B verifies in one pass — exact; measure the acceptance and tok/s on code and on prose.
  3. **KV cache in 8 bits** — SIZED 2026-11-16, NOT NOW: the hybrid models keep KV in one layer of four only (bf16 a
     token: 35B-A3B 20 KB, 4B 32 KB, 27B 64 KB) — 8 bits would save ~0.33 GB at 32k on the 35B (of 20 GB), ~1 GB on
     the 27B; it needs attention over quantized K/V in okm and the prefix snapshots changed. Worth it for the 27B
     at long contexts, or for many prefixes kept.
  4. **The first request after a restart** — CHECKED 2026-11-16: the system prompt's prefix is found in the disk store
     after a process restart (4B, 6.8k tokens: 90 ms against 6.5 s cold) — the idle restart costs no prefill.
  6. **Batched prefill across requests** — MEASURED 2026-11-16, NOT WORTH IT NOW: prefill is compute-bound at ~1050
     tok/s on 4B and 35B once a chunk is 128 (4B) or 512 (35B) tokens; batching gains only on short concurrent
     chunks (~20% for two 128-token ones), at the cost of ragged attention over the hybrid models' states.
  5. **Forced runs under a client's JSON schema**: where one continuation is allowed, fed as one step (with the
     grammar item above).

## Qwen4 managed (2026-12-08; the next ones are in SPRINT.md "Now")

- **Room measure calibration**: `Memory.room` (free + speculative + file-backed pages) swung 4–46 GB within minutes on the
  36 GB machine (it counts the mapped model's own pages). Replace by a measure the ladder and the gate can trust: free +
  purgeable + inactive minus the model's resident pages (`task_info`/footprint), smoothed over a minute; compare with
  what the decode did (tok/s fell when?) over the soak's logs.
- **A heartbeat for non-streaming requests**: no head can go before the answer; options: chunked transfer with an empty
  first chunk for clients that accept it (ask each client first), or a `202` job id (not OpenAI's API). opencode streams,
  so not now.
- **Disk store by value**: files evicted by oldest mtime; a conversation's superseded snapshots (a prefix of a longer
  stored one) could go first, and the system-prompt marks never. Also write-behind for checkpoints of very long prompts.
- **Batched Qwen4 decode**: `stepMany` goes row by row on Qwen4 (projections, experts, the indexer per row); the experts
  and projections once for B rows as Qwen3.5/3.6 do.
- **Metal kernel for the sparse attention**: dense masked / gather is used; past 2048 tokens the indexer picks the top-512
  blocks — a kernel reading those blocks only.
- **Qwen4 LoRA** (adapters on the hyper-connection model; `Adaptable`).
- **A prefix reused whole**: a prefix must be SHORTER than the prompt, so the same request twice recomputes its last
  turn; a snapshot one token before the end (or the last mark minus the generation prompt) would serve repeats.
- **Sync-free hot experts** (found by q4-readahead, 2026-12-08): hot decode is bound by the CPU round trip per layer (the
  router's picks read to the host to map them to slots: 40 a token), read ahead gives only +3–5%. A path with no sync on a
  hit: the expert → slot table lives on the device (an int array), the picks mapped there by a `take`, and the misses found
  afterwards (a miss flag read once per token, or every few layers) — a token with a miss redone on the slow path, the
  slots filled for the next. Target: 32 hot from 22 toward the whole model's 38 tok/s at 4.5 GB.
- **Events and sampling for the new metrics**: `/mcp` events `slots.changed`, `prefix.persisted`, `generation.cancelled`; the memory
  room, pressure and swap sampled every 30 s into a ring (a graph in the panel, the soak's evidence).

## Speed and memory ideas, thought through (2026-12-09)
What is measured today (Qwen4-35B-A3B oQ4e on a 36 GB Mac): whole 45 tok/s plain, 54 with one MTP draft, 138-175 when
the answer copies the context (edits); hot experts 20-25 (a draft pass does not help there: the CPU round trip per step
dominates); prefill 700-1000 tok/s; KV 24 KB a token live, 12.5 KB in a snapshot.
1. **Hot-expert decode without the CPU round trip** (the 2x gap between whole and 32 hot). The picks are read to the CPU to
   map them to slots. Options: (a) keep a GPU-side slot table and a tiny kernel that gathers by slot with a miss flag,
   handling misses once a layer batch later (stale-by-one routing is wrong, so only as a prefetch guide); (b) route the
   misses to the mapped full tensors on the GPU (the OS pages them) and only update the slots by what missed, off the
   critical path. Both need an okm kernel. Biggest decode win when memory is tight.
2. **Seed the hot set from a profile** (cheap): the per-layer expert counts of past generations saved per model; a load or
   reslot starts from the most used instead of empty (first minutes of a session are the slow ones now).
3. **Prune the experts the work never uses** (22 GB -> ~17 GB whole, which lets the whole model fit beside a browser
   and a 9B guest): count the routing over agent traces (Scala code, tool calls), drop the rarest 20-25% per layer (router
   rows masked), measure with okay-eval on the real tasks; derivative as `local/…` (okay-inlay has the cut tooling). Risk:
   quality on rare topics — gate on the eval.
4. **Live 8-bit KV** (the snapshot is 8-bit already): at 100k tokens the live cache is 2.4 GB, 1.2 GB saved; needs
   attention over quantized K/V (MLX quantized matmul path: slower than the fused kernel) — only if memory, not speed,
   is the limit at long contexts.
5. **Batched Qwen4 decode** (concurrent agents): DONE 2026-12-09 (`Qwen4.stepMany`; two 300-token requests 11 s together
   against 10 s alone). The per-row work left (attention, the linear recurrence, PLE) is the cost now — see
   "Parallel agents on one gateway" below. Throughput, not latency.
6. **Prefill**: 700-1000 tok/s; the sparse indexer mask is chunk x context. Longer chunks above 8k context, and the
   mask built once a chunk for all indexer layers (they share the block structure per layer, not the scores), may give
   +20%. Measure first (qwen4Peak shows prefill 16k = 23 s, 32k = 44 s).
7. **Draft the text repeat for hot experts too**: a 6+ token repeat is checked in one pass (n x 8 picks, over 64: the
   mapped path), probably a win even there (copy tasks are 3x), unlike MTP drafts; today guesses are off on hot experts.
8. **Tree / second-candidate drafts**: the MTP head's top-2 at the first place, both checked in one pass (a tree mask):
   acceptance 84% -> ~92% at 1 draft; small, a full pass cost. Low priority.

## Parallel agents on one gateway (2026-12-09)

Found while looking at several agents' requests at once on Qwen4 (one model, one MLX thread, a batched decode):
- **`Settings.hidden` re-read per model, `Models.cached()` per request**: DONE (the settings are read once for a list; the model list is kept a few seconds, `Switching.modelsCached`).
- **A guest request skips the room gate**: `awaitRoom` is not called for a guest generation, so a heavy prompt on a guest
  model runs beside the main one with no reservation. Give a guest a smaller reserve, not none.
- **The one-heavy-at-a-time gate**: `awaitRoom.blocked` is `running.exists(_.heavy)` OR the room test, so a second heavy
  request waits even when memory is plentiful. That was right before batched decode (two 117k streams paged each
  other); re-measure now that two rows share a round, and let the room test alone decide if it holds.
- **FIXED 2026-12-11 (mlx-scala 88fcfbb, republished 0.1.0)**: a prefix file another gateway evicted made MLX END THE PROCESS (its C++ error handler, not an exception) when `PrefixStore.load` opened it; the file is looked at first, a vanished one is a miss, and eviction ignores files already gone. A per-channel directory is still cleaner.
- **The prefix store shared by two gateways**: :8090 and :8091 both write `~/.cache/okay-mlx/prefixes/<model>` with their
  own `OKAY_MLX_PREFIX_DISK_GB`, and each evicts by oldest mtime: they can evict each other's snapshots. A per-channel
  directory (or one shared budget) is worth checking against mlx-scala's `PrefixStore`. OBSERVED 2026-12-09: a test
  run crashed with `NoSuchFileException` on a prefix file between its lookup and its read — the eviction is not only
  theoretical.
- **In-flight prefix dedupe** (2026-12-22: twins + adoption at marks cover the shared cases; the live slow day was distinct prompts): two concurrent requests with the same system prompt may both
  miss the cache and compute the same prefix twice. One computes, the other waits.
- **Heterogeneous passes in a batch**: the first request keeps its drafts when a second joins; what a multi-token pass
  does to the second request's rows is worth checking (`Batch`, `Session`).

The mlx-scala side, read on 2026-12-09 (`Batch`, `Session`, `Qwen4`, `PrefixCache`) — for its own board; estimates from
the code, Qwen4-35B-A3B oQ4e, 40 layers (30 linear + 10 attention), 8 experts of 256:
- **Per-row attention and linear projections** (`Qwen4.layerMany`): each row does its own q/k/v/o and linear qkv/z/a/b/out
  matmuls, ~200 weight-matrix reads a row a step; `Qwen35.stepMany` batches q/k/v across rows before slicing. The largest
  per-step cost at B >= 2.
- **The KV cache update per row** (`Qwen3.KvCache.update`): `sliceUpdate` copies the whole cache per layer-row-token
  (~2 GB a row at 100k) — confirmed in MLX's source: `SliceUpdate::eval_gpu` copies `in` into `out` and never donates
  `in`, even when `in.is_donatable`. Two ways out: an MLX patch (share the buffer when donatable; a native-lib rebuild
  with the service stopped) or a paged cache with its own attention kernel (a project).
- **The hot-expert picks read per layer** (Qwen4's MoE): 40 GPU waits a round; the CPU cannot build ahead of the GPU.
- **The hot set shared by all rows**: B rows ask up to 8*B experts a layer against 16-64 slots; misses are synchronous
  reads. At 16 slots a layer the picks can exceed the slots and fall back to all experts.
- **Speculative decoding is turned off for good by any overlap** (`Generate.goPlain`): a second request, even one only
  prefilling, makes the first plain forever — the largest per-request loss.
- **No in-flight prefix dedupe** (`PrefixCache.lookup` once at prefill start): two agents with one system prompt compute
  it twice; a second request cannot pick up the first's snapshot mid-prefill.
- **The indexer's `raw` eval and PLE per row** (`Qwen4.attention`, `Ple`): mid-graph waits and 48 tiny file reads a row.

Started: mlx-scala branch `qwen4-batch-proj` (worktree, commit 939123b): `Qwen4.linearRows`/`attentionRows` project the B
rows in one pass, as `Qwen35` does, the sequence's own part row by row. Compiles on JVM and Native; NOT measured yet —
the Qwen4 A/B needs the machine free of the serving gateway (big-model lock, RAM). Merge after `qwen4Peak` shows the
gain.

## Weft models and concurrency (2026-12-11)

- A `weft/<repo>` model answers one request at a time: `WeftBackend` runs each generation on its one MLX thread, and
  Weft's `Qwen4.stepMany` is a loop of single steps. The native model (`<repo>` without `weft/`) is batched
  (`Qwen4.stepMany` in mlx-scala: two 300-token requests in 11 s against 10 s alone) and has MTP drafts and the prefix
  cache. Clients that send several requests at once (the orchestra's solver, `ORCH_PAR`) should name the native model and
  use `weft/…` only where Weft's own features are needed (the plan grammar, patches). The gateway shows seven
  `running` weft requests queued behind each other when it is not so.
- The machine is shared by several sessions' benchmarks (load 5–10, a 200-token request took 111 s on :8090 at 1:00):
  speed numbers need the quiet-machine script (refuse under load) — not measured today.

## Weft batching on (2026-12-11)
- [x] `WEFT_BATCH=1` in both service plists: weft/ models (not Qwen4) run through `BatchEngine`: 4 requests together 2.5x
  one by one; chunked prefill and prefix reuse in the batch. Reload a plist with bootout+bootstrap (kickstart keeps the old env).
- [ ] Qwen4 batched `stepMany` on the real model, then `WEFT_BATCH=all`.

## Qwen4 in service: what was found and done (2026-12-11)
Live: 5 requests on Qwen4 beside a 170k-token prefill, the short ones at 3.5-5 tok/s (a 4B alone: ~140).
- [x] Prefill chunks are now ALWAYS capped by time (okay-mlx 3c15cde): shared (`live > 1` OR any model's decoders on the
  one MLX thread — `live` was this model's only, so a guest's steps waited for 2048-token chunks) 250 ms, floor 64 tokens
  (`OKAY_MLX_CHUNK_MS`, `OKAY_MLX_MIN_CHUNK`); alone 1500 ms (`OKAY_MLX_ALONE_CHUNK_MS`: at 150k depth a 2048 chunk was
  seconds and the next request waited for it). NOT MEASURED (the machine is the owner's): A/B with a 100k prefill + a 4B
  guest, the guest's tok/s and the prefill's tok/s before/after, `OKAY_MLX_TRACE=1` prints each chunk.
- [x] `setFavour` off the MLX thread (a1ea6f3); next has its own prefix store (`prefixes-next`, e2fe372).
- [x] Checked, nothing to fix: `/metrics` is `/admin/metrics`; the one-heavy gate is already the room test alone
  (`blocked = running.nonEmpty && !roomFor`); a guest is small by construction (<= half and 8 GB), no reserve needed.
- [x] DONE 2026-12-26 in mlx-scala (4e211cc, `Session.draftsBack`; `BatchAloneSuite` on the 4B), in 0.1.0 since f0e57cf.
  Was: MTP drafts stay off after any overlap (`Session.goPlain`/`goSpec`: guesses come back alone, the draft layer does
  not — its state fell behind the tokens fed plainly). Needs the plain step to keep the hidden state, or a re-sync pass
  of the draft layer; then drafts return when the session is alone (54 vs 45 tok/s, 138 on copies).
- [ ] More than one MLX thread: MLX streams belong to the thread that started MLX; one GPU, and decode is bound by
  weight reads, so a second thread gives fairness, not throughput. The lanes + time-capped chunks give the fairness.

### Done on the live load (2026-12-11, stable bf2fc8e)
Measured on the owner's real load (7 requests beside a 170k-token prefill; the machine is one, quiet runs hide this):
before: every request 0.1-0.2 tok/s; after: guests 5-7 tok/s beside the prefill, 13-14 each (4 at once, ~53 total) without it.
- Chunker (fixed + per-token line), shortest-prompt-first bulk lane, chunks minimal while others decode (3c15cde,
  ea47856, 1ca981d); the load rule's context reserve and the 14 GB headroom (8b0e19d, c98adcc: no-op on a 36 GB Mac,
  16.2 GB left beside 22.4); `fitMemory(extra)` counts the request's own KV (24 KB a token) before it starts (bf2fc8e).
- Found: a 150k-token prefill runs 70-100 tok/s whatever the mode (the depth, not memory); whole beside a 150k session
  pages (swap 3.5-5 GB); the room at a load right after a restart lies (everything is free), so the load rule alone
  cannot be trusted — the ladder (fitMemory, walks one rung a request, only when nothing runs) is what adapts.
- Open: the ladder cannot move while a generation runs; a long request arriving beside others on a whole model still
  pages. Needs a reslot between steps (the mixture's slots changed with a generation in flight) — a project.

## Forked model gateways on demand (user idea 2026-12-11)
One stable gateway (:8090). A client (the orchestra) that needs one more model asks it: `POST /v1/spawn {model, ttl}`.
The stable gateway (1) admits by memory (`Memory` room ≥ model bytes + margin, pressure < 2, else 507 — never evicts
the big model), (2) starts a child `okay-mlx serve <free port>` of the SAME channel binary with `MLX_MODEL`, guests off,
own prefix dir, (3) returns `{port, lease}`; same model already forked → shared, refcount+1.
Lifetime: lease renewed by use (any request through the child) or `POST /v1/spawn/<port>/release`; child exits itself
after `OKAY_MLX_SPAWN_IDLE_SECONDS` without requests and the parent reaps dead ones (heartbeat files in `Peers` already
list live gateways). Parent exit → children exit (watch parent pid). `channels.sh promote` restarts children too.
The decision "do I need another model" stays the orchestra's (a Solver step / config), not the gateway's.
Slices: A spawn+release+idle-exit (DONE, tested 2026-12-11: spawn, share, release, idle exit, parent death); B admission + sharing (in the same code, 507 untested); C orchestra asks (role→model map in env); D tests.

## KV and contexts, the long game (2026-12-11)

- **Paged attention kernel** (`okm_kernel_*`): after the block table, the fused gather + attention over blocks.
- **KV8 for blocks**: immutable blocks quantized 8-bit when sealed - the live cache at half, the one memory win the
  paging design has for certain.
- **The MLX donation patch**: `SliceUpdate` shares its input when donatable (parked 2026-12-11 until a native rebuild).
- **The prefix store per channel**: :8090 and :8091 evict each other's snapshots (observed); a directory each, or one
  budget.
- **In-flight prefix dedupe** (see above, 2026-12-22): two requests with one system prompt compute it twice (a session adopts a longer prefix
  mid-prefill already, 2fcc4dc).
- **The orchestrator's exact subsystems**: calc from okay-teach's Rational/units/Expr (another agent did it), prog for
  simulations; the planner's routing measured (okay-orchestra/RESULTS.md).
- **PlanPort's mask cache**: `allowed` for one grammar state may be asked twice before `took`; keep the last array.

## Qwen4 parallel-request bottlenecks — full intake

Canonical full recommendations + verified current state + measurement protocol + acceptance + rejected alternatives:
`specs/qwen4-parallel-bottlenecks.md`. SPRINT has promoted ready slices + complete recommendation index. Items here
are not claimed or measured merely because recorded. Existing overlapping entries above/below should be reconciled,
not duplicated.

### Scheduling / rendered / cancellation

- [ ] **qwen4-lanes-repro** — isolate `LanesSuite` test vs `OnThread` share shortfall on a quiet machine; trace
  `steps`,`bulk`,`idle`,`bulkAfter`,`lastStep`, queue lengths. Recorded `BUGS`.
- [ ] **qwen4-prefill-decode** — tune `OKAY_MLX_PREFILL_SHARE`, `OKAY_MLX_CHUNK_MS`, `OKAY_MLX_MIN_CHUNK`,
  `OKAY_MLX_ALONE_CHUNK_MS`, `OKAY_MLX_SHARED_CHUNK`, `OKAY_MLX_GRACE_MS`; Qwen4 `bench/fairness.sh`; per + total.
- [ ] **qwen4-render-port** — construct `Quote`,`PlanPort`,`LessonPort`,`Ports`,`marks`, rendered/port prep on request
  threads; cache immutable `PlanPort.Trie`, `Quote.prefixes`, `Vocab`, `LessonPort.allowed`, forbidden IDs; no shared
  mutable port state.
- [ ] **qwen4-rendered-retokenize** — rendered + tokenized prefix reuse, not only model `PrefixCache`; key full messages,
  tools, kwargs, model/adapter, `ChatTemplate`, `Chat.marks`, `Chat.anchors`, format/quote/thinking; suffix rendering.
- [ ] **qwen4-tokenizer** — `tokenizing`; `Tokenizer.cache`; per-render tokenizer; concurrent merge; bounded LRU;
  `rendered` output equality + memory.
- [ ] **qwen4-chunk** — `Chunker`,`Session.chunk`, `checkpoint`,`marks`, checkpoint boundaries, target/floor/cap,
  `Qwen4.chunk`, Qwen4 actual prefill per chunk; no simple longer chunks without Qwen4 measurement.
- [ ] **qwen4-shortest** — `Bulk` shortest-left vs FIFO + aging + per-client caps + `Switching` priority/FIFO +
  `controls`,`paused`,`priority`,`cancelClient`,`superseded`,`sessionKey`.
- [ ] **qwen4-prefill-share** — verify `OnThread` share vs caller-sleep scenario; `decoders`; `graceMs`;
  `stepBusy`,`bulkBusy`,`idle`; `bulkAfter`,`owed`.
- [ ] **qwen4-onemlx** — second MLX thread only after measured idle + memory + correctness + fairness; separate disk
  rendered workers first; no assumption second GPU thread adds total throughput.
- [ ] **qwen4-context-cap** — accurate rendered `count`; enforce per-model `context_cap`, `Memory.contextBytes`,
  `Memory.heavy`, Qwen4 `max_position_embeddings`, `memory`, `Ceiling`; refuse or compact, don't silently truncate;
  live `prefill_total=192643`. Existing `Context cap`.
- [ ] **qwen4-rendered-progress** — rendered + tokenization + marks + port + queue + prefill + decode + cache +
  `Qwen4.spent`, `Batch.rounds`,`Batch.stepped`, hot misses, `Memory`, `Switching.fitMemory`, `Metrics`,`Admin`,`Events`.
- [ ] **qwen4-non-streaming-gone** — non-streaming client-gone; `Early`,`Token`, `abandoned`,`inside`,`last`,
  `Running.abandon`,`release`,`Once`, `Session` cancel inside native eval; no output to gone client; `SOAK`.
- [ ] **qwen4-same-session** — verified `x-okay-session`, `X-Session-Id`, `X-Conversation-Id`, `X-Claude-Code-Session-Id`,
  `X-OpenCode-Session-Id`, `X-OpenChamber-Session-Id`, `X-Client-Request-Id`, `X-Request-Id`, `X-Agent-Id`,
  `X-Parallel-Agent-Id`, `X-Session`; `sessionKey`, `client`, `rendered`; retry id vs session id; no cancel on `count`.
- [ ] **qwen4-count-selection** — `Switching.count(reserve=false)` still `wanted`,`guestFor`,`ensure`,`drain`,`free`,
  `load`,`freeGuest`,`use`,`adapter`, `lightStays`, `rendered`, `model`. Render-only currently loaded; separate
  lightweight tokenizer; no switch for count.
- [ ] **qwen4-guest-room** — `guestFor` `awaitRoom`; `Memory.roomFor`,`Memory.contextBytes`,`reserve`,`rendered`,
  `maxTokens`, `cached`, `Guest`; `OKAY_MLX_GUEST_RESERVE_GB`; don't require full reserve; measure.
- [ ] **qwen4-guest-replace** — don't `freeGuest` active `onGuest`; wait/notify `rendered`; `session`; recheck
  `guest`,`room`,`pressure`,`Ceiling`,`switching`; or serve `lightStays`/current; or refuse; Qwen4 + two guests.
- [ ] **qwen4-model-switch** — rendered `tokened` cache keyed model + adapter + kwargs + content/identity + rendered
  cache bound; `Chat`,`caches`,`adapter`,`adapterNow`,`adapterScope`,`rendered`,`sessionKey`,`rendered`.
- [ ] **qwen4-lightstays-count** — `Memory.heavy`,`lightStays`,`recent`,`used`,`rendered`, `format`,`quote`, title,
  summary, `Workshop.made`, `rendered`.

### Qwen4 `Batch` + `stepMany`

- [ ] **qwen4-stepmany-projections** — currently `linearRows`,`attentionRows`; hoist remaining projections; no restart
  batched q/k/v + `rendered`; output + Qwen4 A/B. `Qwen4.batch-proj`, `Qwen35`.
- [ ] **qwen4-recurrence** — B-row `Qwen35.deltaRulePacked`, `LinearState`; per-row + batched conv; `n=1`; `st.keep`;
  checkpoint/rewind; `rendered`.
- [ ] **qwen4-ple** — batch `Ple`; `NGram`, `ngramShards`, `picked`, `emb`, `window`, `st.tokens`, `st.scope`;
  per-row + per-token + per-layer; **48 tiny file reads per PLE row per token in this model**; `read`,`scales`,`biases`;
  sharded grouped reads; `pread`/read-ahead; `rendered`.
- [ ] **qwen4-indexer** — `blockScores`,`decodePositions`,`sparseMask`,`sparseGather`,`IndexState`,`raw`,`rendered`;
  batched `raw`, `query`,`keys`, `argpartition`,`takeAlong`,`take`, `decodePositions`, `blockScores`; `gatherSelected`;
  per-session keys; short + sparse; `rendered`.
- [ ] **qwen4-kv-read** — `KvCache.update` `gathered(full)` + `take`; `updateSelected`, `readSelected`, `gatheredSelected`;
  no full read when selected reads suffice; per-row full-depth KV read remaining after block-copy fix; `rendered`.
- [ ] **qwen4-kv-donation** — MLX `SliceUpdate` `copy_gpu`,`copy_shared_buffer`,`in.is_donatable`, `rendered`;
  currently **block** copy, not whole-cache; rebuild native; no claim; `rendered`.
- [ ] **qwen4-paged-kv** — paged attention over `KvCache` blocks + `rendered`, not block table only; selected + dense
  reads; `okm_kernel_*`; `rendered`.
- [ ] **qwen4-kv8** — live `KV8`, not snapshot `kvSnapBits=8`; quantized attention; `rendered`.
- [ ] **qwen4-kv-shared** — share immutable blocks + `PrefixCache` + in-flight; shared system + tools; copy-on-write;
  per-session output; eviction + `rendered`.
- [ ] **qwen4-moe** — `Qwen4.moe`, `n*k`, B=1/2/4/8; **B=8 `n*k=64` uses mapped sorted, not `hot`**; `picks.distinct`;
  `hot.slots`,`slotsOf`,`rendered`; **40 `readInts`**; misses; `prefetch`,`favour`; `rendered`. B=8 `hot` sorted
  remap if union fits; retain mapped fallback; no unmeasured `prune`, `favour`, `hot policy`.
- [ ] **qwen4-hot-experts** — `Memory.slotsWanted`, `speed` per-session vs aggregate; `Batch`; `grown`,`room`,`pressure`;
  `reslot`, `fitMemory`, `rendered`; no `concurrent` currently; no `reslot` while `running`; `rendered`. **reslot
  between steps**; `Memory.contextBytes` for all + incoming; aggregate total throughput; shrink + grow; `rendered`.
- [x] **qwen4-drafts** — DONE 2026-12-26 in mlx-scala (4e211cc, `Session.draftsBack`; `BatchAloneSuite` on the 4B), in 0.1.0 since f0e57cf.
  Was: `Batch.goPlain`, `goSpec`, `wasChecking`; `checking` returns, `drafting` not; `pendingH`,
  `pendingT`, `last`, `rendered`, `fed`, `rewind`, `checkpoint`, `Qwen4Draft`, `mtp`; restore vs replay vs checkpoint;
  `rendered`.
- [ ] **qwen4-port-batch** — `port`, `Quote`,`PlanPort`,`LessonPort`,`Ports`,`masked`,`rendered`,`took`,`choices`,
  `rendered`. Port-aware `Batch`, per-row `[B,V]`, `rendered`, `format`,`quote`, penalties; correctness fallback.
- [ ] **qwen4-heterogeneous** — test `checking`,`drafting`,`port`,`penalties`, first + second outputs vs separate;
  `ready`,`fed`,`rewind`,`draft`, `rendered`.
- [ ] **qwen4-sampling** — per-session RNG; `Mlx.randomSeed`, `Sampling`, `Batch`, `rendered`, `counts`,`ids`; seeded
  outputs + per-row penalties; don't trade correctness.

### Memory / PrefixCache / PrefixStore

- [ ] **qwen4-memory-admission** — `Running`, `rendered`, `prompt`,`cached`,`tokens`,`maxTokens`, actual per-session
  context + `maxTokens`; `Memory.roomFor`, `Memory.contextBytes`, `Memory.estimated`, `Memory.heavy`, `Memory.reserve`,
  `Memory.room`, `Ceiling`, `rendered`. Context + `maxTokens` + snapshot + prefill peak - shared/cached; don't flat3
  undercount; light/guest.
- [ ] **qwen4-memory-room** — `Memory.room`, `Ceiling`, `Memory.pressure`, `memory_ceiling`, `BigLock`,`Peers`, swap,
  external `okm.lib`, `okay-desk`, `weft`, `scala-cli`, sibling builds, `rendered`. Room calibration; smoothed
  actual + inactive + purgeable + free - model + external; `Memory.roomWith`, `Memory.bytes`, `Ceiling`; quiet test.
- [ ] **qwen4-prefix-inflight** — `inflight`, `rendered`, `marks`, `checkpoint`, `sessionKey`, `Chat.anchors`, `Session`,
  `PrefixCache`, `PrefixStore`, `KvCache`, `rendered`. Share computed + in-flight prefix; rendered `marks`, `rendered`
  + rendered-prefix checkpoint; safe `at`,`cached`,`fed`,`points`,`checkpoint`,`rendered`.
- [ ] **qwen4-prefix-fairness** — `PrefixCache`, `rendered`, `LRU`, `rendered`. Per-session share + reserve + pin
  `marks` + `Chat.anchors`,`rendered` + in-flight + recent per agent; evict checkpoint + superseded + rendered;
  per-session + shared system; per-channel + disk + value; per-client `rendered`.
- [ ] **qwen4-prefix-checkpoint** — `checkpointEvery`, `MLX_SCALA_CHECKPOINT`, `rendered`, `marks`, `rendered`.
  Concurrent checkpoint scaling; no cross-session checkpoint removal; per session + B; `rendered`.
- [ ] **qwen4-rendered-cache** — rendered + `PrefixCache`; rendered correctness; rendered `tokened`;
  no truncation `sessionKey`; output + `marks` + rendered `Prefix` equality.
- [ ] **qwen4-prefix-disk** — `PrefixStore`, `budget`, `minTokens`, `rendered`; `rendered`. Oldest mtime -> value;
  protect `marks` + `system` + rendered + checkpoint; `rendered`. `PrefixCache.persist`.
- [ ] **qwen4-prefix-disk-sync** — async safe `PrefixStore.load` + `save`, `rendered`, `Scope`, `Mlx.loadSafetensors`,
  `snapshot`, `rendered`, `PrefixCache`, `rendered`; read-ahead + write-behind; `rendered`.
- [ ] **qwen4-prefix-rendered** — rendered + tokenization vs `PrefixCache`; `prefill_ms`, `cached`, `prompt`.

### Weft + rejected/alternative tracks

- [ ] **qwen4-weft** — `weft/<repo>`, `Weft`, `WeftBackend`, `WeftBatch`, `WEFT_BATCH`, `WEFT_BATCH=all`, `rendered`;
  implement Weft Qwen4 `Batch.stepMany`, chunked prefill + prefix + rendered + `format`,`quote`, penalties, `MTP`;
  verify currently Weft Qwen4 limitations; name native `<repo>` if not needed.
- [ ] **rejected-not-proof** — **No** blind “remove lock”; **no** second MLX thread without total throughput;
  **no** `lastConcurrent` flag without aggregate; **no** `rendered` + `PrefixCache` conflation; **no** `KvCache`
  block table called “paged attention”; **no** `kvSnapBits=8` called “live KV8”; **no** `Qwen4.stepMany` called
  “fully batched”; **no** hot `favour`,`prune`,`MTP`, `LRU` replacement without output + speed + memory + Qwen4;
  **no** `PrefixCache` budget raise without `Peers` + per-session + eviction; **no** context truncation; **no**
  output approximation; **no** unmeasured `Qwen4` claims; **no** `rendered`.
- [ ] **stale-corrected** — reconcile stale `BACKLOG` wording. Current corrections in canonical spec: `KvCache`
  block + copy-on-write not whole-cache per token; `Qwen4` `linearRows`,`attentionRows`, not all per-row; `Qwen4.
  stepMany` exists; rendered + `marks`, `count`, `hold`, `Memory`, `sessionKey`; `One-heavy` room only. **Do not**
  implement already-done rendered/prompt work.
- [ ] **machine-constraints** — one MLX + one GPU; per-session KV; shared `Batch`; shared `rendered`,`PrefixCache`;
  machine `Memory`,`Ceiling`,`BigLock`,`Peers`, `rendered`. Recommendation isn't claim inherent cost removed; measure.
- [ ] **measurement-requirements** — `bench/fairness.sh`, `bench/soak`, `bench/history`, `Qwen4`, `Qwen4Suite`,
  `BatchSuite`, `Prefix`, `KvCache`, `rendered`, `appJVM/test`, `appNative/compile`, output equality + speed +
  memory + `memory_pressure`, `swap`, `Batch`, `rendered`. **No Qwen4 A/B in this check**; shared saturated
  machine; don't compare fresh vs stale; alternate BEFORE/AFTER 3x medians on quiet machine; record refutations.

## Grammar masks in the batch are slow (2026-12-12)
Found on the forked 4B child with 10 requests at once (orchestra, programs written under `prog` grammar): 0.4 tok/s each.
Fixed: (1) `OnThread.submit` used CompletableFuture.get, which SPINS on Scala Native (1080% CPU) → CountDownLatch;
(2) every grammar request built its own vocabulary Trie (150k decodes) → one per tokenizer (`PlanPort.trieOf`): 0.4 → ~2 tok/s.
Left: the walk itself (`Trie.walk` → `ProgGrammar.feed`, immutable Lists/Sets, allocation + GC) ~0.5 s a round for 4-10
sequences. Ideas: memoize the allowed set by grammar state (GrammarMode is immutable), walk only the first char's edges
for a state's "next char" class, or let the grammar expose a compiled DFA over character classes.

## Agents on one gateway, later (2026-12-22; the first slices are in SPRINT, specs/agents-on-the-gateway.md)

- **A request's class from its client by itself**: a client that sends many identical prompts at a steady rate is
  batch-like; classify without a header. Only after the explicit class is measured.
- **Per-client share of the prefix store**: one client's answers' snapshots (a benchmark's 107 MB each) evict the
  others' system prompts; a share per client, or the longest common prefix of a client kept apart from its answers.
- **Time to first token as the gateway's own number**: /admin/status keeps its distribution per class, so a slow day is
  seen without reading the log.
