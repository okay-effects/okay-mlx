# Qwen4 parallel requests: bottlenecks and removal plan

## Overview

Find and remove bottlenecks when several independent agents send requests concurrently to one native Qwen4 model
(`mlx-community/Qwen4-35B-A3B-oQ4e-mtp`, `Qwen4-35B-A3B`, 40 layers: 30 linear + 10 attention, 256 experts,
8 experts per token, Qwen4 hybrid KV). The target is total and per-agent throughput, time to first token, latency,
memory safety, fairness, cancellation, prefix reuse, and preservation of output correctness. One GPU and one MLX thread
are constraints, not bottlenecks that can be assumed away.

This document records a **current-code inventory**, verified source paths, already-removed costs, recommendations,
rejected shortcuts, measurements, acceptance checks, and SPRINT/BACKLOG slices. It does not claim Qwen4 A/B speedups:
none were measurable in this check on a shared, saturated Qwen4 machine. Every recommendation is a hypothesis until a
quiet-machine Qwen4 measurement says otherwise. “Fix” below means a proposed change, not completed work.

### Scope

- Native Qwen4 requests through `MlxBackend`, `Switching`, `OnThread`, `Batch`, `Session`, `Qwen4`, `KvCache`,
  `PrefixCache`, `PrefixStore`, `ExpertCache`, `Memory`, `Ceiling`, `BigLock`, `Peers`, and the gateway `Main`.
- Multiple agents; short and long prompts; warm/cold prefixes; streaming and non-streaming; ordinary output;
  `PlanPort`, `Quote`, `LessonPort`, `Ports`, penalties, sampling; same-model concurrent requests; light requests;
  heavy requests; guests; token counting; cancellation; clients disappearing.
- N=1,2,4,8 (and larger if room); same context depth; fairness and total throughput; output equality.
- Both hot experts (16/32/64) and whole, if room; Qwen4 `MTP` when `drafts` can run; disk/memory/shared-store cases.

### Out of scope

- Multi-GPU, multi-node, remote inference, changing Qwen4 weights, changing sampling semantics, output approximation,
  quality loss, or removing constraints by accepting wrong output.
- Weft except an explicit alternative-backend item; implementing `mlx-scala` changes inside this repo.
- Claiming completion of already-tracked items in `specs/kv-cache.md`, `specs/context-log.md`, `BACKLOG.md`, or `SPRINT`;
  this document reconciles and links them and corrects stale wording where verified.
- “Delete all serialization”: the single MLX thread, shared tokenizer, shared cache, `Batch`, and one GPU require
  explicit synchronization. Removing it without a safe replacement is not a valid recommendation.
- Unmeasured `expert pruning`, `MTP` tuning, `favour`, or cache-policy replacement. Those need quality + speed tests.

## Terms

- **`rendered`**: chat-template output converted to token ids; `prompt`; `rendered` cache `tokened`.
- **`marks`**: `Chat.marks(tokens)` cache checkpoint positions; `Chat.anchors` generated `<tool_call>` anchors.
- **`quote`**: `okay_quote` `Quote`; **`grammar`**: `PlanPort`; **`lessonPort`**: `LessonPort`; **`port`**: `Ports`.
- **`heavy`**: `Memory.heavy(ask)`, currently `Memory.estimated(ask) >= OKAY_MLX_GATE_TOKENS` (default 8000).
- **`light`**: not heavy; `Memory.estimated` is rendered-independent rough JSON + tools text /4, overestimated on purpose.
- **`reserve`**: `Memory.reserve`, `OKAY_MLX_RESERVE_GB`, default 3 GB per running request.
- **`roomFor`**: `Memory.roomFor(room, running, reserve) == room >= reserve * (running + 1)`.
- **`grown`**: `Memory.grown(now, bytes, room)`, whether room permits a hot-expert ladder step; `slow=3`, `fast=20`.
- **`B`**: concurrent sessions in one `Batch.round`; Qwen4 `n*k` for `n=1`, `k=expertsPerToken=8`, so `n*k=8*B`.
- **`rendered` source**: `MlxBackend.dump`, `OKAY_MLX_DUMP`, `ChatTemplate`, `Tokenizer`.
- **`Qwen4 in-flight`**: work already performed by `Qwen4`, `Batch`, `KvCache`, `PrefixCache`, `ExpertCache`; inspect
  source + tests, not the stale 2026-12-09 backlog wording.

## Current implementation, verified

### Already removed / reduced (do not reimplement blindly)

1. `MlxBackend.prompt` renders + tokenizes on caller threads, not `mlx`. `tokenizing` serializes shared tokenizer;
   `tokened` retains four `Ask`s by identity; `MlxBackend.count` shares `prompt`; rendering no longer occupies `mlx`
   merely to build `tokens`. `MlxBackend.start` evaluates `prompt`, `marks`, and calls `startWith`.
   - `Chat.marks` was additionally moved off `mlx` in this check.
   - `rendered` cache does not imply rendered-prefix cache across requests; it only avoids count/start duplication.
2. `Switching.count(ask)` calls `hold(ask, reserve = false)`.
   - No `Running`, `awaitRoom`, `fitMemory`, `cancel`, `release`, `Option(token).attach`.
   - No model is rendered on `mlx`; rendering is in `MlxBackend`.
   - **Model selection is not render-only:** `wanted`, `guestFor`, `ensure`, adapter changes, model switch, drain,
     `freeGuest`, `free`, `load`, `lightStays`, `Workshop.made`, `setFavour`, etc. can still happen.
   - Weft `count`, if selected, is separate.
3. `Switching.awaitRoom` heavy admission currently checks:
   `blocked = running.nonEmpty && !Memory.roomFor(Memory.room, running.size, Memory.reserve)`.
   - No `running.exists(_.heavy)`.
   - Conditional heavy + heavy can enter if `roomFor`.
   - Lone heavy can enter; light + heavy interactions remain; `heavyWaiters`, `nextWaiter`, `Switching.pick`,
     `controls`, `paused`, `priority`, `superseded`, `sessionKey` retry cancellation remain.
   - `OKAY_MLX_GATE_SECONDS` expires and starts anyway unless paused; `OKAY_MLX_GATE_TOKENS`; `Memory.heavy`.
   - `fitMemory(Memory.contextBytes(ask))` runs only when `running.isEmpty`, not on every admission.
4. `OnThread` two lanes: `steps`, `bulk`; `Bulk` shortest-left-first + FIFO tie; `Bulk(left)` from
   `Session.promptLength - session.prefillAt`; `graceMs`, `decoders`, `bulkAfter`, `lastStep`, `stepBusy`, `bulkBusy`;
   `OKAY_MLX_LANES`, `OKAY_MLX_PREFILL_SHARE`, `OKAY_MLX_GRACE_MS`.
5. Time-capped prefill chunks: `Chunker`; `OKAY_MLX_CHUNK_MS`, `OKAY_MLX_ALONE_CHUNK_MS`, `OKAY_MLX_SHARED_CHUNK`,
   `OKAY_MLX_MIN_CHUNK`; `Session.chunk=2048`; shared `cap=sharedChunk`; `sharedChunk=1024`;
   `target`, `chunkTargetMs`, `aloneChunkMs`, `minChunk`; `BigLock.yieldToPeer`.
   - `Session.prefillStep` scans in chunks; `Session.relookEvery`; checkpoint every `MLX_SCALA_CHECKPOINT` (16384);
     `points`; `marks`; `checkpoint`; in-flight `relook`.
6. `Batch`: sessions sharing `Model.stepMany`; per-session sampling/mask/penalties; `checking`, `drafting`, `goPlain`,
   `goSpec`, `member`, `wantsMore`, `settle`, `ready`, `port==null`; output correctness vs separate runs is required.
7. Qwen4 `stepMany` in `mlx-scala`, not okay-mlx:
   - `embedStreams`, `layerMany`, `mixed`, `lmHead`, hyper-connection `back`, `mixed`, `mixed2`, `gate`, `gate2`;
   - `linearRows` batched `qkv`, `z`, `b`, `a`, `in_proj`; `attentionRows` batched `indexQk`, `q`, `k`, `v`, `o`
     projections; `moe` `n*k`; `Ple`; `blockScores`; etc.
   - `Qwen4.stepMany` itself exists; “Qwen4 not batched” is stale. Remaining per-row/kernel costs are below.
8. `KvCache` (mlx-scala `Qwen3.KvCache`, shared by Qwen4):
   - block table; `KvCache.block`; `allocate`, `copyOf`, `release`; copy-on-write tail; `store.k`, `store.v`;
   - sealed blocks immutable; `write` copies only tail block; `update`, `gathered`, `read`; `snapshot`, `restore`;
   - snapshot sharing; quantized snapshots `MLX_SCALA_KV_SNAP_BITS`, `Qwen4.kvSnapBits`, `kvSnapBits=8`;
   - live KV dense; `snapBits`. No whole-cache per-token copy remains in this implementation; **full per-row reads
     and gathers remain**. Older `specs/kv-cache.md` / `BACKLOG.md` whole-cache-copy wording is stale.
9. Prefix cache: `PrefixCache` shared per model + per adapter; `PrefixCache.lookup`, `add`, `keep`, `remove`, `trim`,
   `persist`, `budget`, `store`, `marks`, `durable`, `checkpoints`; `Chat.marks`, `Chat.anchors`;
   `PrefixStore`, disk restore, disk `save`, disk `budget`, `minTokens`, `PrefixStore.forModel`, `Peers.share`,
   `Peers.live`, `setKvPeers`, `kvBase`, `kvPeers`. Disk eviction already ignores vanished files; missing-file race
   has a guard; disk file crash `NoSuchFileException` report exists historically.
10. `sessionKey`: `client` + first two messages; full message `.toString`; `\u0000`; no per-message 4000 truncation;
    `x-okay-session` can append `@session` to `client` only when `Admin.clientOf` sees it; `Admin` `product`.
11. `Memory`: `Memory.ladder`; `slotsFor`, `slotsWanted`, `grown`, `down`, `up`, `quiet`, `slow`, `fast`, `reserve`;
    `Memory.room`, `roomWith`, `freePercent`, `pressure`; `Memory.bytes`, `files`, `mixture`, `modelType`, `tables`;
    `Memory.contextBytes`, `OKAY_MLX_KV_BYTES_PER_TOKEN`, `estimated`; `Memory.gigabytes`.
    - `Memory.contextBytes` uses full estimated context KV + rendered-prefix sharing, conservative.
    - `Memory.room` and `Ceiling` must not be confused; `Ceiling` is total model/guest/Weft memory, not `roomFor`.
12. `Early`: streaming keepalive; `OKAY_MLX_KEEPALIVE_SECONDS`; `Early.idleMillis`; client-gone cancellation;
   `Switching.Token`, `cancel`, `attach`, `onEnd`, `end`, `abandoned`, `inside`, `last`, `progress`, `drop`.
13. `Settings`: per-request sampling; `OKAY_MLX_*`; `models.json`; `hidden`; `unloadAfter`; `expertSlotsSet`;
   `expertFavour`; `Settings.lessonConstraints`; `Settings.guesses`, `Settings.drafts`, `Settings.of`.
14. `Ceiling`, `BigLock`, `Peers`, `Memory.room`, `memory_pressure`, swap, external processes, `OS` page cache,
   `OKAY_MLX_WIRED_LIMIT`, `OKAY_MLX_CACHE_GB`, `OKAY_MLX_PREFIX_GB`, `OKAY_MLX_PREFIX_DISK_GB`; per-channel
    prefix directories in some deployments. Machine sharing remains real.

### Verified test status from the recheck

- `RenderSuite`: rendering/count can proceed while `mlx` is occupied. **It tests `count`, not every `start` rendering
  stage; `Quote`, grammar, lesson, `marks`, etc. are verified by source inspection + ordinary model tests.**
- `CountSuite`: a heavy `count` does not cancel a matching running generation.
- `GatewaySuite`: session key unchanged for identical; changed client/system/first message; **full head beyond 4000**;
  `Once`; keepalive; cancellation; `Early`.
- `MemorySuite`: `slotsWanted`; `roomFor`; `contextBytes`; `fitMemory` pure checks; `Memory.heavy`; speed `grown`.
- `LanesSuite`: prompt alone; shortest-first; tasks; failure reaching caller **pass**; shared-lane test currently
  **fails** on current checkout and on unmodified HEAD; verified only 18–21 steps in 4 s vs expected 30; `chunks`
  check passes; shared machine; test vs scheduler not isolated. Recorded in `BUGS.md`.
- `ParallelSuite`, `ChunkerSuite`, `Batch*`, Qwen4 suites, Prefix* suites: relevant in-repo or mlx-scala checks;
  no Qwen4 full check in this recheck on a free machine.
- `appJVM/test` in current checkout: **117 passed, 1 failed `LanesSuite`** at recheck; **separate `LanesSuite`
  baseline fails too**; current checkout includes sibling changes; relevant tests above passed; `appNative/compile`
  passed; `git diff --check` passed. Earlier clean-worktree checks are not Qwen4 evidence.
- `appNative/compile`, `appJVM/compile`, `appJVM/testOnly`, `git diff --check`.
- No Qwen4 before/after in this check. Currently recorded live snapshot (not an A/B): Qwen4 **4 running + 1 waiting**,
  **64 hot**, pressure **1**, `memory_room` ~18.1 GB, `mlx_active` ~29.7 GB, `Ceiling` ~30.9 GB,
  Qwen4 `held` ~22.4 GB, prefix memory ~0.3 GB / disk ~11.4 GB, one `prefill_total=192643`, `prefill_done=8000`,
  per-session ~1.1–1.2 tok/s; one session `prefill_total=192643`. Live numbers on a shared loaded machine are not
  attribution. (Earlier repo measurements: N=4 on Qwen4 + long prefill short sessions ~1 tok/s vs ~3.5–5 after
  scheduling changes on live load; two 300-token Qwen4 requests ~11 s vs ~10 s; Qwen4 whole ~45, MTP ~54, copies
  ~138; those are **prior**, not this check.)

### Corrected inaccurate earlier claims

- `Memory.slotsWanted` has no `concurrent` parameter; no `Switching.lastConcurrent`. Concurrent slowdown can shrink
  hot experts if `grown==false`; it is not currently ignored unconditionally.
- `Quote`, `PlanPort`, `LessonPort`, `Ports` are not currently constructed on request threads.
- `Chat.marks` was not previously moved off MLX; this check moved it for `MlxBackend.start`.
- `sessionKey` previously truncated each first-two message at 4000; truncation removed in this check. It did not
  contain an explicit session id except through `Admin` `x-okay-session` for okay-remote.
- `KvCache` no longer means contiguous whole-cache `sliceUpdate`; it is block table + copy-on-write tail in current
  mlx-scala. But per-row full-depth `gathered`, `take`, `decodePositions`, `blockScores`, `raw`, `PLE`, etc. remain.
- `Qwen4.layerMany` no longer means all projections per row; `linearRows`, `attentionRows` are present; per-row
  recurrence/PLE/indexer/attention/cache work remains. `Qwen4.stepMany` exists; not all Qwen4 work is per-row.
- `One-heavy-at-a-time` in stale backlog text no longer matches source; currently room-only + queue/priority controls.
- `Guest` no-room-gate remains; `Ceiling` + `BigLock` checks at model load do not equal per-request `awaitRoom`.
- `Non-streaming` has no `Early` heartbeat; client-gone detection at output is not equivalent.

## Bottleneck inventory and recommendations

Each item: **Confidence** = verified-code / verified-test / verified-live / verified-source+test / hypothesis /
stale-corrected. **Recommendation** = next smallest defensible slice. **Done when** = test + Qwen4 A/B unless stated.

### R. Scheduler, fairness, chunks

1. **`qwen4-lanes-repro` — `LanesSuite` shared-lane shortfall.**
   - Confidence verified-test + verified-baseline.
   - Symptom: `steps` 18–21 vs `steps >= 30` in 4 s; `chunks >=6`; also full suite counts. Caller-sleep removed
     experiment passes, but not proof. Machine load ~8; production Qwen4 + siblings. `OKAY_MLX_PREFILL_SHARE=.5`.
   - Recommendation: run on quiet machine; print `steps`, `chunks`, `stepBusy`, `bulkBusy`, `idle`, `bulkAfter`,
     `lastStep`, queue lengths, per-interval rates. Determine test caller-sleep impossible rate vs scheduler not
     reserving share. Change **only** scheduler or test based evidence; don't loosen threshold just to green.
   - Files `Mlx.scala OnThread`, `LanesSuite`, `BUGS`, `bench/fairness.sh`, `bench/stall.sh`.
   - Done when baseline + change + 3 repetitions; real Qwen4 fairness; record refutation if test itself was wrong.
2. **`qwen4-prefill-decode` — Prefill against decode (existing SPRINT item).**
   - Confidence verified-code + verified-live + hypothesis-measure.
   - Symptom long prefill + N short decoders; per-session ~1 vs alone ~30+; long prompt takes chunks; shortest-first
     can postpone a 192k prefill indefinitely when shorter prompts keep arriving; no aging in `Bulk`.
   - Recommendation `bench/fairness.sh` before/after `OKAY_MLX_PREFILL_SHARE`, `OKAY_MLX_CHUNK_MS`,
     `OKAY_MLX_MIN_CHUNK`, `OKAY_MLX_ALONE_CHUNK_MS`, `OKAY_MLX_SHARED_CHUNK`, `OKAY_MLX_GRACE_MS`.
     Try per-client `Switching.controls` priorities + paused; add **bounded aging / max wait** for long prefill;
     choose smallest defensible scheduler change, not disable `OnThread`.
   - Measure short-decoder tok/s total + per session, long prefill tok/s, first token, largest gap, memory/pressure,
     hot slots; shortest-first vs FIFO; share .25/.5/.75; chunk 100/250/600/1000; hot 16/32/64; N 2/4.
   - Done when N short decoders keep at least 2x baseline at same prefill time; no starvation; results `bench/history`.
3. **`qwen4-render-port` — move rendering/port construction off MLX; cache reusable port pieces.**
   - Confidence verified-code.
   - `rendered` + `marks` off MLX; **still** `Quote`, `PlanPort`, `LessonPort`, `Ports`, `lesson`, `grammar`
     construction inside `mlx`. `PlanPort` constructor `Trie` scans vocabulary per request; `Quote.prefixes`
     scans vocabulary per `Quote`; `Quote` encodes source + markers under `tokenizing`; `LessonPort.allowed`
     per token can rebuild full allowed array; `Ports.both`, `toSet`, `filter`, mask construction per token.
   - Recommendation `quote`, `grammar`, `lesson`, `port`, `marks`, sampling, stops, anchors, kwargs, sources,
     open/close preparation on request thread under `tokenizing`; construct ports off MLX. Cache **immutable**
     `PlanPort.Trie` per `kind`;
     cache `Quote.prefixes` per tokenizer; cache `Vocab`; cache `LessonPort` forbidden IDs + **`allowedCache:
     Option[Array[Int]]`**; cache `Ports.both` only per request, never share mutable `mode`, `recent`, `closing`,
     `matches`, `copied`, `state`, `resting`, `ready`, `text`.
   - **`LessonPort`** cache allowed IDs `0 until vocabSize - forbidden`; immutable output can be shared; **mask
     application still per token**. `Lesson.decodeConstraints` can run per request; cache immutable constraints
     safely; read active lessons per request as currently, don't keep retired/superseded lessons.
   - Files `Mlx`, `PlanPort`, `LessonPort`, `Ports`, `Vocab`, `Quote`, `Chat`, `ChatTemplate`, `Tokenizer`.
   - Done when output equal + faster port requests; no shared mutable state; `PortsSuite`, `PlanPortSuite`,
     `LessonPortSuite`, `QuoteSuite`, `RenderSuite`, Qwen4 N port + non-port A/B. Existing `BACKLOG` `PlanPort mask
     cache`; no duplicate implementation.
4. **`qwen4-rendered-retokenize` — incremental rendered prompt/tokenization.**
   - Confidence verified-code + hypothesis.
   - Full conversation is rendered + tokenized every turn; `PrefixCache` reuses model KV, not rendered template or
     tokens. `rendered` `tokened` only count/start. Full re-tokenization can cost; rendered output changed upstream
     (`preserve_thinking`, mid-conversation system, tool call reformatting, `format`, `kwargs`, `messages`, `tools`)
     can miss cache. `Chat.marks`, `Chat.anchors`, rendered `tool_call`.
   - Recommendation preserve rendered **prefix** per session keyed by full message/tool hashes + kwargs + model +
     adapter + template version; render/tokenize only suffix if template permits; or cache rendered output + tokens
     for unchanged prefix. Build rendered input + `marks` concurrently on request threads but shared `Tokenizer`
     cache remains serialized. **Do not** truncate `sessionKey`. 
   - Measure rendered + tokenization ms, `prefill_ms`, `cached_tokens`, `prompt_tokens`, `rendered` cache hit,
     `PrefixCache` hit separately; Qwen4 1k/30k/100k/192k warm + cold.
   - Done when rendered/tokenization savings don't reduce `cached_tokens`; output + `PrefixCache` equality.
5. **`qwen4-tokenizer` — `tokenizing` rendering serialization / `Tokenizer` thread safety.**
   - Confidence verified-code.
   - All rendered construction is off MLX but **rendering itself** is serialized per model; `Tokenizer.cache`
     `mutable.HashMap`, shared; `ChatTemplate` pure per render. Unbounded word cache may grow. `tokenized` only
     four `Ask`; rendered-prefix contention remains. 
   - Recommendation `ConcurrentHashMap.computeIfAbsent`, per-render `Tokenizer` cloned vocab + own cache, render
     parallel + merge cache, bounded/LRU word cache; rendered-prefix dedupe. Do not assume `Tokenizer` thread safe.
   - Files `Mlx`, `Chat`, `Tokenizer`, `ChatTemplate`.
   - Done when N concurrent renders scale without output changes + memory bounded; rendering + MLX measured apart.
6. **`qwen4-chunk` — chunk scheduler details.**
   - Confidence verified-code + verified-test + hypothesis.
   - `Chunker` uses last two different chunks; `fixed` + `perToken`; `latency`, `target`, `floor`, `min`,`max`;
     wrong wall timing already fixed (`mlx` measures inside); `chunksFed`, `rendered`, `Qwen4.chunk`. `Chunker`
     may choose `Session.chunk`, then cap to `sharedChunk`; `m` is shortened to `next - at`, `prompt.length - at-1`,
     `checkpoint`, `marks`, `rendered` checkpoint boundaries. 
   - Recommendation profile `chunk ms`, `fixed`,`perToken`,`aim`,`size`, `left`, actual Qwen4 prefill per chunk;
     tune not blindly. Adaptive target per request + fair share + checkpoint policy. Preserve chunk-size correctness
     and checkpoint boundaries. See Qwen4 prefill profile already says spread across stages, no cheap +20%;
     don't re-propose simple longer chunks without measuring Qwen4 long-context gather.
7. **`qwen4-shortest` — shortest-left-first + aging + per-client fairness.**
   - Confidence verified-code + verified-live.
   - `Bulk` shortest-left first helps short prompts; can starve long; `Switching` priority/FIFO independent; no aging;
     `controls` `paused`,`priority`,`cancelClient`, `superseded`, `sessionKey` retry; `Memory.heavy` admission.
   - Recommendation bound aging + reserved long-prefill share + per-client caps; reconcile `OnThread` shortest-left
     with `Switching` priority (which level should choose?); test `Bulk` shortest test currently inserts `long`,`short`;
     don't break it. 
   - Done when short latency + long no-starvation + per-client totals; `ControlSuite`, `LanesSuite`.
8. **`qwen4-prefill-share` — `OnThread` share semantic verify.**
   - Confidence verified-test-fail + verified-code.
   - `bulkAfter`, `owed`, `graceMs`, `decoders`, `lastStep`, `stepBusy`, `bulkBusy`, `idle`, `rendered`, `BigLock`;
     `idle` output + shared machine. `decoders` session count, not actual pending `steps` rate; `graceMs`;
     caller-sleep scenario may not require reserved `share`; actual shared Qwen4 test uses `Batch` not `OnThread`.
   - Recommendation trace per scenario; separate **`OnThread`** fairness test from caller sleep test; measure
     steps + bulk + idle; only change `bulkAfter` scheduling if share shortfall reproduced. 
   - Done when intended share matches measured `stepBusy`,`bulkBusy`,`idle`; no idle while both queues nonempty.
9. **`qwen4-onemlx` — more than one MLX thread / lanes.**
   - Confidence verified-code + verified-rejected-until-measured.
   - One MLX thread + one GPU; weight reads dominate; `OnThread` two lanes improve fairness not throughput; Metal
     streams belong to thread; `BigLock`; other processes. 
   - Recommendation **not** second thread as bottleneck removal. Consider separate rendered worker (done), disk
     worker (separate `qwen4-prefix-disk-sync`), or second thread only if measured idle + memory + fairness +
     correctness; safe GPU concurrency with `Batch` first. 
   - Done when second thread shows total throughput + fairness + memory safety, not only latency.
10. **`qwen4-context-cap` — enforce context ceiling (existing SPRINT item).**
   - Confidence verified-code + verified-live + verified-docs.
   - `Memory.contextBytes`, `Memory.estimated`, Qwen4 `max_position_embeddings`, `context_cap`, `OpenCode` sync;
     `context_cap` per model or `"*"`, default Qwen4 100k, max 262144; live `prefill_total=192643`. A 192k request
     can occur. No gateway `context_cap` check in `Switching` source found. 
   - Recommendation at gateway count rendered tokens accurately; enforce `context_cap` per request/model; refuse
     cleanly or compact earlier; choose `context_cap` based measured Qwen4 decode + memory; **don't** silently
     truncate a request. Respect `x-okay-session`, `client`; `rendered` `tokened` count reuse.
   - Files `Main`, `Switching`, `Mlx`, `Memory`, okay-llm `Gateway`, desktop `OpenCode`, `Settings`.
   - Done when `prefill_total > context_cap` impossible; safe refusal/compaction tested; `Prefill against decode`
     tested at cap; output safety.
11. **`qwen4-rendered-progress` — `rendered` progress + `prefill` observability.**
   - Confidence verified-code.
   - `Switching.Going`, `prefill_done`, `prefill_total`, `cached`, `prompt`, `tokens`, `millis`, `last`, `progress`;
     `Admin`, `Monitor`, `Events`, `Metrics`. `prefill_done=8000`, `prefill_total=192643`. We can see saturation
     but not which cost; no `rendered` ms, `marks` ms, `quote` ms, `tokenized` ms; `OnThread` `stepBusy`,`bulkBusy`
     `idle` only `OKAY_MLX_TRACE`; `Qwen4.spent`, `Qwen4.profile`, `Qwen4.routingCounts`, `Prefill` profile.
   - Recommendation per request: rendered + tokenization + marks + port construction; queued + prefill + decode;
     cached + computed + checkpoint restores; per-chunk `fixed` + `perToken`; `Qwen4` stage `spent`; `Batch`
     width `stepped/rounds`; `PrefixCache`; hot misses; memory; `Switching.fitMemory`. Emit to `Metrics`, `Admin`,
     `Events`, logs; aggregate N per session + total; `Switching.Token`, cancelled.
   - Done when every claimed bottleneck has an observable signal; status remains non-blocking.
12. **`qwen4-non-streaming-gone` — non-streaming clients + cancellation.**
   - Confidence verified-code + verified-doc.
   - Streaming `Early` heartbeat can cancel; non-streaming no head can be sent; output write failure only at end;
     `abandoned` needs `!inside`, `last` silent minute; `inside` can be true for long prefill; cancellation checked
     between chunks + decode steps, not inside current `mlx` evaluation; `Session` cancellation not propagated into
     native evaluation; `rendered` can't cancel. `idle`, `unload`, `cancelAll`, `cancelClient`, `superseded`.
   - Recommendation for streaming keep; for non-streaming consider chunked empty response, `202`, or server probe if
     safe; cancel `rendered` if still possible; check client-gone before/after rendered; cancel matching `sessionKey`
     retry; `Session` cancel inside native eval if supported; shorter `abandoned` only with correctness; 
     `Running.abandon`, `release`, `Once`, `Token.end`.
   - Done when hung-up N clients release model + cache + `live` + `Batch` + heavy slots; `SOAK`, `RenderSuite`,
     `CountSuite`, `LanesSuite`; no `live` negative; no output to gone client.
13. **`qwen4-same-session` — session id + duplicate retry + concurrent agents.**
   - Confidence verified-code.
   - `sessionKey` first two messages + client; `Admin.clientOf` `x-okay-session`; `rendered` `Ask`; `count` no
     longer cancels; **heavy `start` retry cancels matching `sessionKey` `running` + `heavyWaiters`.** Concurrent
     agents sharing client + first two messages collide; no explicit session id for OpenCode / Claude / generic
     agents; full head removes truncation collision, not identical heads. `GatewaySuite`.
   - Recommendation read per-request `x-okay-session`, `X-Session-Id`, `X-Conversation-Id`, `X-Claude-Code-Session-Id`,
     `X-OpenCode-Session-Id`, `X-OpenChamber-Session-Id`, `X-Client-Request-Id`, `X-Request-Id`, `X-Agent-Id`,
     `X-Parallel-Agent-Id`, `X-Session` after verifying actual clients; **only** `x-okay-session` is implemented.
     `sessionKey = client + verifiedSessionId + rendered-conversation-head fallback`; distinguish retry id from
     session id; per-agent ids for N agents. Do not cancel merely because `count`, `rendered`, `format`, `progress`,
     or `GatewaySuite` query occurs; cancel only matching in-flight request id. 
   - Done when two agents identical heads don't cancel; retry only cancels matching request; session-key tests.
14. **`qwen4-count-selection` — `count` no longer render-only.**
   - Confidence verified-code.
   - `Switching.count(reserve=false)` removes `Running` + admission + cancellation but still `wanted`, `guestFor`,
     `ensure`, `lightStays`, `stays`, `drain`, `free`, `load`, `freeGuest`, `use`, `current`, `adapter`, `rendered`
     model selection. Counting tokens can switch/load/unload. Count `rendered` `prompt` uses selected model `Chat`;
     token counts can differ per model. 
   - Recommendation **render-only count fast path** when `current`/guest has matching model + adapter + rendered
     template: `synchronized` check + `MlxBackend.renderedCount`; don't `ensure`. If target model not loaded, return
     422, use separate lightweight `Chat` + tokenizer, or require target model; don't switch production. Preserve
     accurate model-specific counts. `Gateway` `/v1/messages/count_tokens`, `Llm.count`. 
   - Done when `count` on Qwen4 does not `fitMemory`, `reslot`, `persist`, `free`, `load`, `drain`, `freeGuest`,
     `guestUsed`, `used`, `trimmed`, `lastTiming`, `sessionKey`, `cancel`, `awaitRoom`, `rendered` on `mlx`;
     `CountSuite`; model-loaded test.
15. **`qwen4-guest-room` — guest admission + reservation.**
   - Confidence verified-code + verified-backlog + verified-docs.
   - `guestFor` returns `Some(g)` without `awaitRoom`, `Memory.roomFor`, `Memory.contextBytes`, `Memory.reserve`
     per guest; comment says small guest needs no reserve / `Ceiling` says no reserve needed. Backlog says
     “A guest request skips the room gate... Give a guest a smaller reserve, not none.” Guest rendered request can
     run beside main; `rendered` `Memory.heavy` irrelevant for guest `awaitRoom`. `running.size` counts guest if
     other requests; `Memory.room`, `Memory.pressure`, `Memory.ceiling`. 
   - Recommendation **always** `awaitRoom` for guest, perhaps `Memory.roomFor(room, running.size, guestReserve)`
     `OKAY_MLX_GUEST_RESERVE_GB`, or `min(Memory.reserve, remaining)`; scale by `Memory.contextBytes(ask)`,
     `rendered`, `maxTokens`, current `rendered`. Use `Memory.roomFor`, `Ceiling.make`, `BigLock`, `Memory.pressure`;
     don't require full `Memory.reserve`; measure. 
   - Done when heavy guest + Qwen4 concurrent doesn't page; guest short + light behavior; `Guest` tests; Qwen4 A/B.
16. **`qwen4-guest-replace` — active guest replacement.**
   - Confidence verified-code.
   - `guestFor(w,a)` `freeGuest()` when `guest.name != w`, without checking `running.exists(_.onGuest)`;
     `freeGuest` `g.close`; `mx` ordering; `rendered`. A request for another small guest can close an active guest.
     `ensure` `freeGuest` only after `drain`, not this branch; `unload` checks `running`. 
   - Recommendation `while running.exists(_.onGuest)` `wait`, respect `Switching.token.cancelled`, `gateSeconds`,
     `rendered`, `controls`; then re-evaluate `guest`, `Memory.room`, `Memory.pressure`, `Ceiling`, `switching`;
     or return `lightStays`/current `serve`, or **refuse** rather than evict. `freeGuest` itself can assert no
     `running.exists(_.onGuest)`. 
   - Done when A + B concurrent small guests don't close A; Qwen4 main unaffected; `Guest`, `SwitchingSuite`.
17. **`qwen4-model-switch` — model switching + rendered cache isolation.**
   - Confidence verified-code.
   - `wanted`, `ensure`, `hold`, `guestFor`, `rendered`, `tokened`, `caches`, `adapter`, `adapterNow`, `adapterScope`,
     `PrefixCache` per adapter. `tokened` keyed only by `Ask`, protected `tokenizing`, last four; if `count` renders
     `ask`, then `start(ask)` **same object** reuses tokens; mutation in place would break cache. `rendered` `Chat`
     per model. `use`, `adapter`, `rendered`. `Switching` can `drain`, `free`, `load`; `Ceiling`. 
   - Recommendation rendered `prompt` cache keyed by model + adapter + rendered kwargs + messages + tools + `Ask`
     identity or content hash, not just `Ask`; don't retain huge token arrays unbounded; include `ChatTemplate`
     version; rendered cache `count` + `start`. `rendered` `prompt` shared tokenizer lock across model? currently
     one `Chat` per `MlxBackend`; separate lock per model. 
   - Done when switch/adapter/guest doesn't use another model's `Chat`, `PrefixCache`, `rendered`, `session`; no
     output change. `SwitchingSuite`, `AdaptersSuite`, `RenderSuite`, `CeilingSuite`.
18. **`qwen4-lightstays-count` — `lightStays`, `rendered`, count + model switching.**
   - Confidence verified-code.
   - `stays`, `recent`, `used`, `rendered`, `Memory.heavy`, `Workshop.made`, `Switching.lightStays`, `client`,
     `name`, `adapter`, `rendered`. Light request for another model can `ensure(c0.name,c0.adapter)`, not always
     rendered current; `stays` uses `Memory.heavy`. `count` uses same `hold` `stays`. `rendered` model count can
     cause switch; `rendered`. `Guest`, `Ceiling`. 
   - Recommendation explicitly test `count`, `rendered`, `format`, title, summary on Qwen4 + another model; no
     switch for count; don't let rendering `ask` `format` / `quote` affect `Memory.heavy`. Preserve Qwen4 cache.

### Q. Qwen4 `Batch` + `stepMany`

19. **`qwen4-stepmany-projections` — per-row projections (partly done; remaining).**
   - Confidence verified-source + verified-partial.
   - `Qwen4.layerMany`, `linearRows`, `attentionRows`, `rowOf`, `rendered`. `linearRows` batched `qkv`, `z`, `b`,`a`,
     `in_proj`, output; `attentionRows` batched `indexQk`, `q`, `k`, `v`, `o`. Remaining per-row `rendered`.
   - Recommendation complete **remaining projections** not yet hoisted; see current `Qwen4` `block`, `linearAttention`,
     `attention`, `Ple`, `moe`, `shared`, `blockScores`, `decodePositions`, `sparseMask`, `rendered`. **Batched
     projections exist; don't restart them.** `qwen4-batch-proj` branch `939123b`, `Qwen35.stepMany`, `Qwen3`.
   - Done when per-layer projection matmuls `B` rows one call; no duplicate projection; logits/token equality +
     Qwen4 A/B; `Qwen4Suite`, `BatchSuite`.
20. **`qwen4-recurrence` — batched linear recurrence / convolution across rows.**
   - Confidence verified-code.
   - `linearCore`, `linearRows`; `Qwen35.deltaRulePacked`, `deltaRule`, `LinearState`; per-row `conv1d`, `keep`,
     `input`, `q`,`k`,`v`,`g`,`beta`, `state`, `stateShape`, `outs`, `st.keep`, `st.state`, `st.conv`; per-row
     convolution + recurrence because each sequence's own state. 30 linear layers. Can't simply `concatenate`. 
   - Recommendation **B-row `deltaRulePacked`** accepting per-row `Dk`,`Dv`,`Hk`,`Hv`, `InT`,`StT`, `state`, `g`,
     `beta`, `q`,`k`,`v`, `n=1`, separate per-row `conv`; batch conv across rows; preserve rewind/checkpoint
     snapshots. Single-row kernel call per layer per row currently; one per layer per round target. 
   - Done when B=2/4/8 recurrence outputs equal separate + speed; conv + recurrence tested; snapshot/rewind tests.
21. **`qwen4-ple` — PLE per row + tiny reads.**
   - Confidence verified-code + verified-source-detail + verified-backlog.
   - `Ple`; `ple_layer_ids=[2]` in this model; `NGram.rows`, `NGram.heads`, `ngramSize=3`, `headsPerNgram=8`,
     `ngramShards`; `Ple.lookup`, `Ple.apply`, `PleState`, `ngramEos`, `shifted`, `picked`, `emb`, `keyProj`,
     `valueProj`, `groupNorm`, `conv1d`, `silu`, `gate`, `gated`, `normed`, `window`, `st.tokens`, `st.window`,
     `st.scope`. `Qwen4.layerMany` PLE `p(rowOf(x0,r), Array(toks(r)),...)` per row then `concatenate`.
   - Remaining per-row PLE key/value/query/gated/conv computations, `groupNorm`, `conv1d`, output `add`, `mixed`,
     `gate`, etc. `Ple.apply` per row. `Ple.lookup` `read` does **3 reads per row per 16 picked rows = 48 tiny
     file reads per PLE row per token** in this model (words + scales + biases per picked row; not per layer).
     `ByteBuffer` allocation per read; `read` requires `r>0`; `shardRows`; `tables`; `channels`; `FileChannel`.
   - Recommendation batch `Ple` key/value/query/norm/conv/output across B rows; preserve per-row history `tokens`,
     `window`, `scope`, `eos`, `ngram` `shifted`, `lastEos`, `mult`, `sizes`, `offsets`, `picked`; group sharded
     `lookup` reads per shard + picked row; `pread`, read-ahead, batch `FileChannel` reads; `MemoryMap` only if
     page cache behavior measured; preload hot n-gram rows; **don't read entire 12.8 GB tables**. 
   - Done when B rows equal separate; `PleSuite`, `NGram`, `Qwen4`, `Prefix` checks; mid-graph waits reduced;
     PLE file reads per round reduced; Qwen4 A/B; memory + SSD/UFS behavior.
22. **`qwen4-indexer` — indexer per row + block scores + masks.**
   - Confidence verified-code + verified-backlog.
   - `blockScores`, `decodePositions`, `sparseMask`, `sparseGather`, `attention`, `attentionRows`, `IndexState`,
     `blocks`, `raw`, `count`, `scope`, `table`, `slice`, `mean`, `fresh`, `query`, `keys`, `scores`, `threshold`,
     `picked`, `visible`, `causal`, `inTail`, `sparse`, `sparseAttend`, `attend`, `mask`; `indexerCompress`,
     `indexerBudget`, `indexerHeads`, `indexerKvHeads`, `indexerHeadDim`, `indexer_qk_proj`, `ngram`. 
   - Remaining per-row `l.indexQk`, `rawNew`, `raw` eval + concatenate + release; per-row `blockScores` `matmul`;
     `argpartition` + `takeAlong`; `decodePositions`; `take` `keys` + `values`; `Mlx.attention`; per-row `RoPE`;
     `headNorm`. `blockScores` full `keys` + `query`; `matmul(query,keys)`. 
   - Recommendation batched `raw` concatenate per row; **B-row `blockScores`** `query [B,...]`, shared `keys` when
     same depth? actual per-session `keys` differ; per-row `keys`; batched `argpartition`, `takeAlong`, `take`;
     **`gatherSelected`** on `KvCache` to read only `at`, not `gathered(full)` first; `decodePositions` batch;
     shared sparse mask building where possible; short-context fast path check uses per-row `len`, `offset`, not
     global. 
   - Done when no `gathered(full)` then `take`; selected reads only; indexer output equal; `Qwen4`, `KvCache`,
     `Prefix`; Qwen4 `qwen4PrefillProfile`, `qwen4Peak`, `qwen4Interleave`, `qwen4GatherCheck`.
23. **`qwen4-kv-read` — per-row full-depth KV read + selected gather.**
   - Confidence verified-source + verified-backlog + verified-corrected-stale.
   - `KvCache.update` `write`; `off`, `table`; `gathered(store,table,off,kvHeads,headDim)`; `update` returns full
     `keys`,`values`; `Qwen4.attentionRows` per-row `cache.update`, then short `keys`,`values`, long `take(keys,at)`,
     `take(values,at)`, `decodePositions`. `KvCache` **copy per row fixed** but read still per-row; `snapshot`
     `restore`, `KvCache.Snap`. `rendered`. 
   - Recommendation split `KvCache.write` + `KvCache.readSelected(at)`; `updateSelected(at)`; `gatheredSelected`;
     `updateFull` only when full attention needs; `read` paged; per-session `KvCache`, no `off` conflict; 
     `Qwen4.attentionRows` short branch reads full only when `len/indexerCompress <=...`, long branch reads `at`.
   - Done when long-context B rows don't read full KV if selected reads suffice; no `take(gathered(full))`; outputs
     equal; reads/writes measured; `KvCache`, `Batch`, Qwen4 tests. Existing `KvCache` `read gathers to depth
     wanted` wording must match actual `update` path.
24. **`qwen4-kv-donation` — MLX `SliceUpdate` donation.**
   - Confidence verified-source + verified-doc + not-currently-needed-after-blocks.
   - Before current `KvCache`, whole cache copy per token; **current** `KvCache` `SliceUpdate` copies **a block**
     on a copy-on-write tail. `specs/kv-cache.md` old wording stale. But `KvCache` `store.write`, `sliceUpdate`
     still uses `SliceUpdate` for block; source `KvCache` says removing even block copy needs donation patch.
   - Recommendation mlx-scala `SliceUpdate::eval_gpu`, `in.is_donatable`, `copy_shared_buffer`, `copy_gpu`, skip
     copy when donatable; rebuild native lib; test alias safety; Qwen4 A/B. Keep in backlog if currently blocked
     native rebuild; **not** claim it removes whole-cache copy in current version. 
   - Done when block copy removed only if no alias break; `KvCache`, `Batch`, `Prefix`, `Snapshot`, `Qwen4` equal;
     peak memory + speed. Native rebuild service stopped. Existing `specs/kv-cache` Option A refers old `A`, verify
     it says currently block-only.
25. **`qwen4-paged-kv` — paged attention + block sharing.**
   - Confidence verified-code + verified-doc + hypothesis.
   - `KvCache` blocks + table + `snapshot` sharing + copy-on-write. But attention `gathered` reconstructs dense
     full or selected output; no **paged attention kernel**; shared blocks don't shrink per-session KV; snapshots +
     live both hold blocks; sealed blocks remain bf16 unless `snapBits` only snapshots; `memory`, `PrefixCache`
     + `Ceiling`. `specs/context-log`, `specs/kv-cache`, `BACKLOG`. 
   - Recommendation implement **paged attention over blocks**, not only block table. Map selected positions through
     table; dense prefill + sparse selected reads; `Qwen4` indexer needs raw keys etc. Fused `okm_kernel_*`;
     per-client/per-session sharing; shared system prompt block sharing across sessions; `rendered`; 
     copy-on-write; `prefix` shared; LRU + GC + pinned snapshots; `ContextLog`. 
   - Done when read no `concatenate(gathered full)`; memory saved measured; outputs equal; `KvCache`, `Qwen4`,
     `Prefix`, `Snapshot`, `Rewind`, `ContextLog`; Qwen4 A/B. **Not** speed win from block table alone.
26. **`qwen4-kv8` — quantized live KV.**
   - Confidence verified-code + verified-doc.
   - Live KV dense; snapshots `kvSnapBits=8`, `snapBits`, `KvCache.Quant`, `kvq`,`kvs`,`kvb`, `kvSnapBits`, disk
     quantized. `Memory.live-kv8` dropped when snapshot-only; currently backlog `KV8 for blocks`. 
   - Recommendation quantize immutable blocks when sealed (`KV8`) or live KV if supported; **requires attention
     over quantized K/V**; check `Qwen4` full attention + `KvCache`, output quality, `snapshot`, `restore`, disk;
     Qwen4 A/B memory + speed. Only if memory not speed; don't confuse `kvSnapBits=8` snapshot quantization with
     live KV. 
   - Done when memory saved + output correct + speed not regressed; `KvCache`, `Qwen4`, `PrefixStore`.
27. **`qwen4-kv-shared` — shared KV across sessions.**
   - Confidence verified-code + verified-doc.
   - `PrefixCache` shared rendered-prefix snapshots; `KvCache` snapshot blocks shared; per active session KV separate;
     `rendered` `sessionKey`. `Chat.marks`, system + tools, conversation; shared system prompt; `rendered`.
   - Recommendation share immutable sealed KV blocks for identical prefixes; in-flight shared prefix; `PrefixCache`
     + `KvCache` blocks + `rendered` `marks`; copy-on-write; eviction; `sessionKey`; per-client; `Memory`. 
   - Done when B agents same system share blocks + snapshots; per-session output state independent; memory saved;
     output equal. Distinct from rendered-only cache + `PrefixCache` + `rendered` scan.
28. **`qwen4-moe` — per-layer MoE picks, hot cache, B×8.**
   - Confidence verified-code + verified-backlog + verified-source + verified-Qwen4-history + hypothesis.
   - `Qwen4.moe`, `gatherQmm`, `swiglu`, `scores`, `inds`, `gates`, `pruneMask`, `routingCounts`, `hot`, `hotKey`,
     `hotExperts`, `slots`, `slotsOf`, `buffers`, `rendered`. `n*k`; `n*k <64`; `expertsPerToken=8`. 
   - **B=1 `n*k=8`; B=2 `n*k=16`; B=4 `n*k=32`; B=8 `n*k=64`.** For `n*k <64` + `hot`, per-row `hot.slotsOf`;
     if `picks.distinct.length > hot.slots`, **fallback mapped full tensors**; `hot==null`, mapped; **at `n*k >=64`
     sorted `gatherQmm` uses `l.experts`, not `hot.buffers`**; B=8 hits threshold; sorted grouped path can read
     more experts but batches reads. **Shared hot set**: up to 8B picks/layer vs `slots`. Hot experts help only
     when picks fit; `rendered`. **40 `readInts` per round** (hot + read-ahead `inds`,`guess`, `rendered` per
     layer); synchronous miss reads; read-ahead `prefetch`; `Qwen4.readAhead`, `favourLive`, `rendered`. 
   - Recommendation measure **`B=1,2,4,8`, slots `16,32,64`, short + long, output + tools**; `hit rate`, `misses`,
     `distinct`, `fallback`, `mapped`, `sorted`, `prefetch`, `favour`; implement **`n*k >=64` hot sorted path**
     that routes picked `inds` through `hot.slotsOf`, reads misses into hot slots, emits remapped `slots`, not
     mapped `l.experts`, if total union fits or stream misses; **keep sorted grouped mapped path when union >
     slots**; avoid fallback to all experts prematurely. `MoE` across B rows; `ExpertCache.slotsOf`, `prefetch`,
     `release`, `rendered`. Reassess **B=8** separately. 
   - Consider `favour` router lean only as **approximation** `OKAY_MLX_EXPERT_FAVOUR`, output tradeoff; `prune`
     `pruneMask`, expert pruning `Qwen4.prune`, `routingCounts`, `Qwen4Names`, only measured quality; `hot policy`
     LRU/LFU/pinned/Belady measured not retry blindly. `rendered`. 
   - Done when B=8 doesn't cliff; hot hit rate + tok/s + memory + output; `Qwen4`, `ExpertCache`, `Qwen4HotSuite`;
     no missing experts unless quality accepted. Existing root `hot-no-roundtrip`, `prune-experts`, `Hot experts
     limits`, `qwen4-moe`, etc. not duplicates to restart.
29. **`qwen4-hot-experts` — hot-expert ladder, aggregate speed, running.**
   - Confidence verified-code + verified-history + verified-live + hypothesis.
   - `Memory.slotsWanted`, `Memory.speed`, `lastTiming`, `judgedAt`, `Memory.slow`, `Memory.fast`, `grown`,
     `room`, `pressure`, `changed`, `quiet`, `reserve`, `Settings.expertSlotsSet`, `rendered`. Speed is
     **per-session `Timing.decodePerSecond`**, not aggregate N; `lastTiming` is last close; `concurrent` not
     implemented; earlier `lastConcurrent` orphan removed. `speed < slow && !grown` can shrink when `grown=false`;
     it does **not** shrink simply because concurrent `speed` is low when `grown=true`. 
   - `slots` actual currently Qwen4 64 in live snapshot; historical 32/64 measurements don't settle current. `Memory.
     ladder`; `reslot`, `reload`, `rendered`, `free`, `load`; `PrefixCache.persist`; `rendered`. `fitMemory` only
     when `running.isEmpty`, `switching`; **can't `reslot` while a generation runs**; `setSlots` refuses. Ladder
     moves at most one step per `fitMemory`, `quiet`, idle, request; in `Sprint`, `BACKLOG`, **`ladder cannot move
     while a generation runs; long request beside others can page; needs reslot between steps`.** `fitMemory`
     `extra` `Memory.contextBytes(ask)` applies only idle. 
   - Recommendation **aggregate throughput**, not per-session `speed`: total output across concurrent `Batch`, per
     session + total; recent window; `Batch.rounds`, `Batch.stepped`, `stepped/rounds`, `made`, `ready`, `taken`,
     `guessed`, `passes`, `rendered`. `speed` input `Memory.slotsWanted` `perSession`, `aggregate`, `concurrent`,
     `B`, `rendered`; down only if **total** throughput crawled / hot-set paging / room + pressure; don't shrink
     on slow context just because per session is slow; `grown`. Preserve no-false-move test **middling squeezed
     by neighbour**; test **concurrent total slow** separately. 
   - **`reslot between steps`** if safe in mlx-scala `Model.reslot`, `ExpertCache`, `Qwen4`, `KvCache`, `PrefixCache`,
     `rendered`, `Scope`; adjust slots **only when no expert read/write is in flight**, not only when `running`
     requests end; preserve `rendered`, caches, adapter; cancel/rewind in-flight; reserve; `fitMemory` extra for
     **all** currently running requests + incoming `Memory.contextBytes`, not just `rendered`. 
   - Recommendation `fitMemory` called when room shrinks **while requests run**, throttle; `Memory.pressure`;
     `Memory.room`; `Memory.reserve`, `Memory.contextBytes`; `rendered`. 
   - Done when concurrent `speed` isn't confused with hot-set paging; total + per session; shrink + grow; no
     unnecessary shrink; `reslot` while running preserves output + `PrefixCache`; `MemorySuite`, `SwitchingSuite`,
     Qwen4 N + long. 
30. **`qwen4-drafts` — MTP + prompt lookup after overlap.**
   - Confidence verified-code + verified-backlog + verified-history.
   - `Settings.drafts`, Qwen4 `mtp`, `Qwen4Draft`, `mtpFetch`, `draft`, `drafted`, `pendingH`, `pendingT`, `last`,
     `rendered`, `Sampling`, `rewind`, `checkpoint`, `fedMore`, `Chat.anchors`. `Settings.guesses`; `Session.lookup`;
     `Session.lookupMin`, `lookupMax`, `resting`, `misses`, `guessing`, `wasChecking`, `checking`, `checkingNow`.
   - `Batch` any `alive.size >1` `goPlain`. `goPlain` `checking=false`; `drafting=false`; releases `pendingH`,
     `pendingT`; inserts one `step(last)` + `fedMore(last)` to keep trunk state; **draft layer state fell behind**;
     `goSpec` only `checking=true`; **MTP drafts do not return**. **Prompt-lookup `checking` returns when alone**
     because state is `text` + `fed`, no external draft state. `goSpec` also requires `wasChecking`. Any `port !=
     null` `goPlain` no-op + `member=false`, not batch. `rendered`. 
   - `Qwen4` hot experts `drafts=0` unless `MlxBackend.hotDrafts` / `OKAY_MLX_HOT_DRAFTS`; `drafts` off on hot;
     `drafting=canDraft && (slotsNow==0 || hotDrafts)`. `alone` only at session construction; concurrent sessions
     start plain; **`goPlain` permanently disables per session until `goSpec`, no drafts**. `Sampling.penalizes`,
     `sampling`, `rendered`, `format`, `quote` can disable. 
   - Recommendation **draft-state re-sync**: `goPlain` `plainWhileShared`; `goSpec` `restoreDrafts`. Options keep
     hidden + token history; `model.draft` re-feed `pending`, `rendered`; replay `fed` since drafting stopped;
     `draftState.offset`, `rewind`, `checkpoint`, `rendered`, `mtp`, `h0`, `ids`, `last`, `pendingH`,`pendingT`;
     `Qwen4Draft`, `Qwen4` `draft` `state`, `offset`, `mtpLayer`, `mtpMixer`, `mtpFc*`, `rendered`. **Choose
     replay vs checkpoint restore vs discard first MTP token** based correctness + cost. Return `drafting=true`
     + `pending*`, `rendered`. `goSpec` restore only if `wasDrafting`. 
   - **`goPlain` due** `due`, `ready`, `made`, `maxTokens`, `stops`, `rendered`. `ready` output accumulation when
     slow session; `rendered`. 
   - Done when after overlap ends `checking`, `drafting`, `wasChecking`, `wasDrafting`; outputs equal; MTP
     **whole Qwen4** N=1 after N=2/4 overlap; copy `lookup` N; `54→45`, `138`, `Qwen4` copy measurements are
     historical, re-measure; `BatchJoinSuite`, `BatchSuite`, `Session` tests; Qwen4 `mtp`. 
31. **`qwen4-port-batch` — ports + batched decode.**
   - Confidence verified-code.
   - `Port`, `Ports`, `Quote`, `PlanPort`, `LessonPort`, `rendered`, `format`, `okay_quote`. `Session.port`;
     `port.allowed`, `took`, `choices`, `masked`, `rendered`, `argmax`, `logitsAll`, `best`, `rendered`. 
   - `port != null` sessions cannot `member`, cannot `goPlain`, cannot `Batch.round`; `checking`,`drafting` off;
     per-token sequential `port`; `rendered`. `LessonPort` masks; `PlanPort` grammar; `Quote` restricts copied
     span; `Ports.both` combines; `format` only `weft_grammar`. `rendered`. 
   - Recommendation implement **port-aware batched `Batch`** separate `stepMany`, `port` per row; per-session
     allowed token sets intersected/unioned correctly; mask `[B,V]` logits per row; `took` per session; output
     shape `[B,V]`; don't `concatenate` `port.allowed` shared; `rendered`. **Keep ports + no batch as correctness
     fallback**, but remove it when per-row verified. Separate `PlanPort`, `Quote`, `LessonPort`, `Ports`, 
     `rendered`. 
   - Done when `PlanPort`, `Quote`, `LessonPort`, `Ports`, `format`, `quote`, penalties N=2/4 outputs equal;
     `Batch` `rendered` `masked`; `PortsSuite`, `PlanPortSuite`, `QuoteSuite`, `LessonPortSuite`, Qwen4.
32. **`qwen4-heterogeneous` — heterogeneous passes / `rendered`.**
   - Confidence verified-code + verified-backlog + verified-doc.
   - `Batch.goPlain`, `checking`, `drafting`, `port`, `memory`, `rendered`, `sampling`, `penalties`, `rendered`.
     First request with `checking`/`drafting` `goPlain`; later plain; `goSpec` checking only; `rendered`. What a
     multi-token pass does to second request's rows when one is checking/drafting? **If all members plain before
     `stepMany`, `goPlain`, no heterogeneous `logitsAll`, but correctness of first + second outputs when one was
     checking/drafting at round start + `rendered` + already `ready` output needs verification.** `rendered`.
   - Recommendation test `BatchJoinSuite`, `BatchSuite`, `rendered`, `Qwen4`, N=2 first session `drafting`,
     `checking`, `port`, `rendered`, second prefilling/decoding; outputs vs separate. **Not assume** “first request
     keeps drafts” is current (`goPlain` turns it off); verify which output tokens already emitted before `goPlain`.
   - Done when first + second outputs equal separate for `checking`, `drafting`, `port`, `penalties`, `rendered`;
     no incorrect `fed`, `rewind`, `draft`, `rendered`.
33. **`qwen4-sampling` — concurrent RNG + per-session sampling correctness + performance.**
   - Confidence verified-code + hypothesis.
   - `MlxBackend.sampling`, `Sampling`; per-session `seed`, `temperature`, `topP`, `topK`, `presencePenalty`,
     `frequencyPenalty`, `Sampling.penalizes`; `Session.choose`, `Batch.pick`, `sampling.pick`, `picks`, `counts`,
     `ids`, `Mlx.randomSeed`. `rendered`. 
   - Concern `Mlx.randomSeed` called once at prefill per session, shared random stream; concurrent sessions'
     outputs aren't independently reproducible; speed `Batch` can change numerical outputs (documented) and sampling
     draws; per-session `rendered`. 
   - Recommendation per-session RNG if correctness required; test seeded outputs separate vs N; penalties per row;
     `rendered`. Speed only after output correctness. Not a confirmed throughput fix. 

### M. Memory, reservation, prefix

34. **`qwen4-memory-admission` — per-request reservation + actual context.**
   - Confidence verified-code + verified-doc + verified-live + hypothesis.
   - `Memory.roomFor` flat `reserve * (running +1)`, `reserve=3 GB`; `running` includes light/guest; `rendered`.
     `Memory.contextBytes(ask)` = estimated rendered-input tokens * `OKAY_MLX_KV_BYTES_PER_TOKEN=24000` (comment
     says KV + prefix snapshot, “same again, shared in part”); not `maxTokens`, `rendered`, actual `cachedTokens`,
     actual `rendered` `session`, actual per-running context. `Memory.heavy` uses estimated input only. 
   - `Memory.contextBytes` is used `fitMemory(extra)` **only when `running.isEmpty`, for `ask` about to run**;
     `fitMemory` `seen -= extra`; **not** used in `awaitRoom`. `Memory.fitMemory` comment says per-request KV.
     `rendered`. `Memory.pressure`, `Memory.room`, `Ceiling`. 
   - Recommendation `Running.contextBytes`, `rendered`, `prompt`, `cached`, `tokens`, `maxTokens`; reservation per
     request = context KV + `maxTokens`, snapshot + `rendered`, prefill peak `Qwen4`, `rendered`, `cache`;
     `Memory.roomForContext(room, runningContexts, incoming, reserve)`, don't assume flat. `Memory.roomFor`
     preserve API + add context-aware check. Subtract `cachedTokens`, `PrefixCache` shared blocks; conservative
     if unknown. **`reserve` separate prefill + KV + snapshot**; per-session vs shared. 
   - Recommendation `Memory.heavy` uses **rendered token count**, not `Memory.estimated`, if accuracy needed;
     `Memory.estimated` quick prefilter; `rendered` cache `tokened`. `maxTokens`, `rendered`, `cached`. 
   - Done when N long/short concurrent don't `roomFor` undercount; Qwen4 no paging; `MemorySuite`; actual
     `memory_room`, `memory_pressure`, `swap`, `mlx_active`, `Ceiling`, per-session output totals. 
35. **`qwen4-memory-room` — `Memory.room`, `Ceiling`, `Memory.pressure`, machine sharing.**
   - Confidence verified-code + verified-doc + verified-live.
   - `Memory.room` includes file-backed + purgeable + free OS pages; can overstate; `memory_pressure`; `Memory.
     roomWith`, `Ceiling`, `Memory.bytes`, `rendered`, `memory_ceiling`, `BigLock`, `Peers`, external processes,
     swap, `rendered`. `Ceiling.physicalBytes`, `wholeHeadroom`, `contextReserve`, `slotsFor`. `Memory.room`
     currently `mlx_active` + `room`, which can include model pages. 
   - BACKLOG `Room measure calibration`, `One memory ceiling`, `BigLock`, external `okm.lib`, `okay-desk`, `weft
     bench`, `swap`. Production machine shared. 
   - Recommendation calibrate `Memory.room`; `task_info`/footprint; `inactive`,`purgeable`,`free`, subtract model
     resident pages + other process pressure; smoothed readings; `machine` effect `Events.Gauge`; `Ceiling` actual
     holders + `rendered`. **No optimization until no other `okm.lib`, `okay-desk`, `weft`, `scala-cli`, sibling
     builds, `Qwen4`, production `Qwen4`, swap, `memory_pressure`; quiet `bench`.** 
   - Done when admission correlates with actual no-paging N concurrent; no over/under admit; `MemorySuite` +
     `CeilingSuite` + `BigLockSuite` + `PeersSuite`; Qwen4 quiet + shared tests. 
36. **`qwen4-prefix-inflight` — in-flight prefix dedupe.**
   - Confidence verified-code + verified-backlog + verified-doc.
   - `PrefixCache.lookup` only searches `entries` at prefill start; `rendered`; `PrefixStore.best/load`; `Session`
     `at`, `points`, `checkpoint`, `rendered`. `PrefixCache.relookEvery` checks later chunks + adopts a **longer
     already-computed** prefix; it cannot wait for in-flight. `rendered`. `sessionKey`, `rendered`. 
   - Two agents same system + tools + conversation prefix can compute twice; same rendered prompt exactly cannot
     reuse a **not shorter** snapshot; `PrefixCache` requires shorter than full `prompt`, but in-flight doesn't
     matter. `Chat.marks`, system marks `durable`, rendered-prefix checkpoint, `rendered`. 
   - Recommendation `inflight` map keyed token prefix/chunk boundary; `rendered` `sessionKey`; `marks`; producer
     `rendered`, `Session`, `PrefixCache`, `snapshot`, `checkpoint`; waiter `wait`, `notifyAll`, `rendered`; 
     compute common prefix once, other restores `snapshot`, adjusts `at`, `cached`, `fed`, `points`, `checkpoint`,
     `rendered`; `KvCache` snapshot sharing; `PrefixStore`. **Preserve which requests' KV must remain in memory**;
     don't wait past currently producer's `marks`. 
   - Done when two concurrent cold requests shared system prompt don't both compute system; N agents common tools;
     waiter + producer outputs equal; `rendered`, `PrefixCache`, `Batch`, `PrefixStore`, Qwen4 N. Link existing
     `BACKLOG In-flight prefix dedupe`, `specs/context-log`. 
37. **`qwen4-prefix-fairness` — shared `PrefixCache` LRU + disk + per-session fairness.**
   - Confidence verified-code + verified-live + verified-backlog.
   - `PrefixCache.entries`, `bytes`, `keep`, `trim`, `rendered`, `LRU`, `rendered`, `snapshot`; `rendered`.
     `lookup` scans all entries `rendered`, `PrefixCache.startsWith`; `maxByOption`, `rendered`; `rendered`. 
     `PrefixCache` `rendered`. Shared per model + per adapter. **Because all sessions share LRU, one agent's
     long conversation can evict another agent's cached prefix; `PrefixCache` `rendered`.** `rendered`. 
   - `PrefixCache` scans `entries`; `PrefixStore`; `rendered`. `Chat.marks`, `rendered`. 
   - Recommendation per-session reserved share; per-client quotas; protect `marks` `system` + tools + active
     conversation; **pin in-flight + recently used per agent**; evict **superseded snapshots** + checkpoints before
     other sessions' live prefixes; LRU by value; per-agent `PrefixCache` + shared system cache; two-tier
     memory/disk; rendered + disk store per-channel. **Don't** simply raise `OKAY_MLX_PREFIX_GB`, `Peers.share`
     reduces per-peer budget; `rendered`. 
   - Done when N agents shared system + separate long contexts; no one evicts all; cache hit totals + per session;
     memory safety; `PrefixCache`, `Peers`, `rendered`. Existing `BACKLOG Disk store by value`, `PrefixStore`,
     `rendered`. 
38. **`qwen4-prefix-checkpoint` — checkpoints + marks + `Chat.anchors`.**
   - Confidence verified-code.
   - `marks`, `Chat.anchors`, `Chat.marks`, `checkpoint`, `checkpointEvery`,
     `MLX_SCALA_CHECKPOINT=16384`, `rendered`. `rendered`. 
   - `Session.prefillStep` checkpoint per session `checkpoint`, `rendered`; latest checkpoint only `PrefixCache.remove`;
     `rendered`. **A checkpoint is added at `rendered` `next`, then `checkpoint.remove(old)`, `keep`, `rendered`.**
   - Recommendation concurrent checkpoint scaling based B + active sessions + memory; `rendered` `marks`; 
     `Chat.anchors` generated `<tool_call>`, answer state; `rendered`. Consider `checkpointEvery` per session + B;
     don't remove another session's checkpoint; `rendered`. 
   - Done when N sessions checkpoint without evicting unrelated prefixes; `PrefixCache`, `Session`, `rendered`;
     Qwen4 long N + `PrefixCache` disk. 
39. **`qwen4-rendered-cache` — rendered prompt + cache correctness.**
   - Confidence verified-code.
   - `tokened`, `rendered`, `kwargs`, `MlxBackend.kwargs`, `rendered`. 
   - Recommendation no truncation `sessionKey`; cache keys full rendered + `format`, `quote`, `thinking`, `tools`,
     `system`, `rendered`, model + adapter, template version; cache identity + content; rendered `count` + `start`.
   - Done when `rendered` output + `marks` equal baseline for Qwen4 real templates; `Chat`, `ChatTemplate`,
     `RenderSuite`, `Prefix`, `Qwen4`, `rendered`. 
40. **`qwen4-prefix-disk` — `PrefixStore`, disk budget, disk value, shared stores.**
   - Confidence verified-code + verified-live + verified-backlog + verified-fixed-missing.
   - `PrefixStore` `dir`, `budget`, `minTokens`, `rendered`. `PrefixStore.save`, `load`, `persist`, `trim`, `rendered`.
     `PrefixStore.save` synchronous `Mlx.saveSafetensors`; `snapshot.tensors`, `snapshot.meta`, `tokens.mkString(",")`;
     `PrefixStore.header`, `tokensOf`, `metaOf`, `stat`, `rendered`. `PrefixCache.persist`, `rendered`. 
   - Disk evicts **oldest mtime**, restores `setLastModifiedTime`, not **value**; `rendered`. No per-channel
     directory unless env `OKAY_MLX_PREFIXES`, `Peers`, `rendered`; stable/next can share + evict; per-process
     `OKAY_MLX_PREFIX_DISK_GB`, `Peers.share` only memory `OKAY_MLX_PREFIX_GB`, **not** disk `budget`?
     Check `PrefixStore.forModel` called in `Mlx.open` with `disk=OKAY_MLX_PREFIX_DISK_GB`, per-process;
     `rendered`. 
   - Live disk ~11.4 /12 GB; `rendered`. Prefix `memory` small. 
   - Recommendation `PrefixStore` disk value; `rendered` `superseded` + checkpoint + `marks` + never `system`;
     LRU by hit + value + size; per-channel directory; one shared budget + lock; `rendered`. 
   - Done when no mutual eviction; disk hit + eviction; `PrefixStore`, `Peers`, `rendered`. Existing `BACKLOG
     Prefix store shared`, `Disk store by value`, `The prefix store per channel`, `rendered`.
41. **`qwen4-prefix-disk-sync` — synchronous disk I/O on MLX + `persist`.**
   - Confidence verified-code + verified-source + hypothesis.
   - `PrefixStore.load`, `save`, `PrefixCache.persist`, `MlxBackend.persist`, `Switching` idle `persist`, `trim`,
     `free`, `close`, `rendered`. `PrefixCache.lookup`, `PrefixStore.best`, `load`, `rendered`. 
   - Recommendation async **read-ahead** snapshots, **write-behind** checkpoints, disk worker, safe handoff to MLX;
     `rendered` `snapshot`, `rendered`. Preserve `PrefixCache` ownership + `Scope`, `rendered`, `Mlx.loadSafetensors`
     lifetime, `rendered`, snapshot `close`, `rewind`, `rendered`. Persist only `rendered`. 
   - Don't offload `model.snapshotOf` / `Mlx` calls requiring MLX thread; don't restore `snapshot` concurrently with
     MLX `rendered`. Currently `PrefixStore.load` called on MLX, so disk read is not just disk I/O; safe async
     design must preserve `snapshot` construction ordering. 
   - Done when N disk restores/writes don't stall active decode; no double `release`, no `snapshot` race; outputs
     equal; `Prefix`, `KvCache`, Qwen4; disk latency + `OnThread` trace. 
42. **`qwen4-prefix-rendered` — `rendered` cache vs `PrefixCache` separate measure.**
   - Confidence verified-code + verified-test + verified-doc.
   - `rendered` `tokened`, `rendered`. 
   - Recommendation measure rendered + tokenization vs `PrefixCache` `cached` separately; don't infer KV reuse
     from rendered cache; `rendered` `prefill_ms`, `cached`, `prompt`, `rendered`. 
   - Done when `rendered` saved but `cached_tokens` not conflated; `RenderSuite`, `Prefix`, Qwen4.

### W. Weft, non-native, other backends

43. **`qwen4-weft` — `weft/<repo>` Qwen4 + `WeftBatch` + native-only features.**
   - Confidence verified-doc + verified-code + verified-backlog.
   - `Weft`, `WeftBackend`, `rendered`, `Weft.handles`, `Weft.start`, `Weft.count`, `Weft.models`, `rendered`. 
     Weft `Qwen4` runs (native Qwen4-on-Weft); Weft `Qwen4.stepMany` loop single steps; Weft `BatchEngine`
     `WEFT_BATCH` doesn't include Qwen4; `WEFT_BATCH=all` future. `Weft` no `Batch`, no native `PrefixCache`, no
     hot-expert `fitMemory`, no `rendered` shared cache unless Weft itself; `Switching` `rendered`. Weft
     `presence`, `frequency`, `format`, `quote`, `rendered` ignored in older notes; **current Weft Qwen4** says
     prompt-lookup `WEFT_GUESS`, greedy only, `format` + `quote` still ignored, `MTP` off, `LoRA` perhaps on
     Weft; verify current Weft source before implementation. 
   - Recommendation **name native `<repo>`, not `weft/<repo>`, for Qwen4 batching + prefix + hot + MTP**; implement
     Weft `BatchEngine` Qwen4 `stepMany`, chunked prefill, prefix reuse, `rendered`, `format`, `quote`, penalties,
     `WEFT_BATCH=all`, then test. Don't assume `WEFT_BATCH` covers Qwen4. 
   - Done when `weft/` + native Qwen4 N A/B; `WeftSuite`, Weft `BatchSuite`, `Qwen4`, `rendered`. 

### Implemented recommendation already in source but needs verification

- `Qwen4` **projections** `linearRows`,`attentionRows`; test B + output + Qwen4 A/B (`qwen4-stepmany-projections`).
- `KvCache` block table + snapshots; test paged + `rendered` (`qwen4-paged-kv`,`qwen4-kv-shared`).
- `OnThread` + `Chunker`; reproduce scheduler (`qwen4-lanes-repro`,`qwen4-prefill-decode`,`qwen4-chunk`).
- `rendered` + `marks`; complete port + rendered caching (`qwen4-render-port`,`qwen4-rendered-retokenize`).
- `Memory` `fitMemory(extra)`; complete context + aggregate + running (`qwen4-memory-admission`,`qwen4-hot-experts`).
- `sessionKey` full head; add verified session id (`qwen4-same-session`).
- `goSpec` checking; restore drafts (`qwen4-drafts`).
- `PrefixCache.relook`, disk safe missing; complete in-flight + disk + value + shared (`qwen4-prefix-*`).
- `Qwen4.favour`, read-ahead, `rendered`; measure + complete MoE (`qwen4-moe`,`qwen4-hot-experts`).

## Recommended order

1. **Verify `LanesSuite`, then scheduler vs test; run `bench/fairness.sh` on quiet Qwen4.** No scheduler change
   without reproducible shortfall on clean machine. (`qwen4-lanes-repro`,`qwen4-prefill-decode`.)
2. **Run existing `Prefill against decode`, `Qwen4 projections`, `KV`, `Memory`, `Prefix`, `MTP` checks + Qwen4
   A/B baselines** before new work; reconcile stale `BACKLOG`. 
3. **Smallest independent slices:** move remaining port construction off MLX + cache immutable `LessonPort`
   `allowed` + `Quote.prefixes` + `PlanPort.Trie`; `count` render-only currently loaded + no model switch;
   active-guest + guest-room + verified session id; context cap + observability. Each: test + Qwen4 N A/B + revert
   if no gain. 
4. **Scheduler tuning:** `OnThread` share + chunk + aging + per-client fairness + shortest-vs-FIFO + cancellation,
   measured not blindly. 
5. **Qwen4 `stepMany`:** batched recurrence + conv; PLE batch + sharded reads; indexer + selected KV; MoE B=8 hot;
   then per-row hoisting not already `linearRows` + `attentionRows`. 
6. **Memory:** per-request + per-session reservation + aggregate hot speed + `reslot` between steps + memory room
   + `Ceiling` + `rendered`, only after Qwen4 paging reproduces. 
7. **Prefix:** in-flight + per-session fairness + checkpoint scaling + disk safe async + value + per-channel shared
   store; shared system/tools KV. 
8. **Drafts + ports + rendered:** restore MTP + `checking`, port-aware batch, rendered reuse, correctness first. 
9. **Only after measuring** `KvCache` donation + `KV8`, paged attention + shared blocks + `rendered`, tokenizer
   parallelism, multi-thread; inherent weight reads + one GPU + machine load remain. 
10. **Weft** separately; don't conflate Weft limitations with native Qwen4. 

## SPRINT intake

See `SPRINT.md` “Qwen4 parallel-request bottlenecks — sprint intake”. Sprint takes smallest independently shippable,
highest-value verified slices; **every** recommendation above is preserved here and in `BACKLOG.md`, not silently
dropped. Sprint items are `[ ]` until claimed; `[x]` only after code + tests + Qwen4 A/B where relevant; reverted
experiments append measured refutation. 

## Backlog intake

See `BACKLOG.md` “Qwen4 parallel-request bottlenecks — full intake”. Backlog keeps broader/larger/hard-to-verify
items + rejected alternatives + tradeoffs + prerequisites + stale corrections. When an item is promoted, write a
small sprint slice + concrete repro + acceptance; don't implement an entire group. 

## Results

- **Before:** code review + recheck on shared machine; no Qwen4 quiet A/B; `LanesSuite` baseline + current failure;
  rendered/memory/cache source inspected; currently `rendered`/`marks`, `count`, `hold`, `awaitRoom`, `Memory`,
  `OnThread`, `Batch`, `Qwen4`, `KvCache`, `Prefix`, `Weft`, `Guest`, `Ceiling`, `BigLock`, `Peers` checked.
- **This check's changes:** `Chat.marks` off MLX; `sessionKey` per-message 4000 truncation removed; unused
  `lastConcurrent` removed; `Quote` shared tokenizer protection; `GatewaySuite` session key test; `BUGS` `LanesSuite`.
  No Qwen4 performance claim. No Qwen4 scheduler, `Memory`, `Batch`, `KvCache`, `Prefix`, `Weft`, `Guest`, `Count`
  model-selection, `Draft`, `Port`, or `Memory` changes in this check beyond pre-existing verified implementations.
- **Verification:** listed above; no full green claim; `LanesSuite` remaining failure; current checkout has sibling
  changes; clean HEAD `LanesSuite` check; Scala Native compile; rendered/count/session relevant tests.
- **Next:** execute `Recommended order`, append measured before/after + refuted attempts + retained alternatives;
  update this spec + `SPRINT` + `BACKLOG`, not a second Qwen4 parallel list. 
