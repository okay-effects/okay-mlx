# okay-mlx — notes for agents

okay-llm's MLX module: `MlxBackend` (an `Llm.Backend` on mlx-scala's `Model`, `Chat`, `Session`; okay-llm's JSON
converted to mlx-scala's), and `Main` (ask, bench, serve). One crossProject `app/`, package `okay.mlx`.

- Depends on mlx-scala and okay-llm `0.1.0-SNAPSHOT` by `publishLocal`, and on mlx-scala's native libraries:
  `MLX_SCALA_LIB`, else `../mlx-scala/native-lib/out/lib`. Native builds embed resources (mlx-scala's NFC data).
- `MlxBackend.open` loads the model ON the backend's MLX thread (`OnThread`): every MLX call there, whichever HTTP
  thread asks. Sampling: the request's, else `Sampling.of(dir)`. Once, at temperature 1 (Qwen3.6's own), Claude Code
  looped ~400 turns on a two-step task; four reruns did not — no presence_penalty yet.
- Drafts: the model's own (mlx-scala MTP, when its pack is there: `mtpFetch`), `Settings.drafts` (OKAY_MLX_DRAFTS,
  default 2; 0: guesses from the text instead), off on hot experts. The cache also keeps the state after each answer
  and after `<tool_call>` (`Chat.anchors`).
- Exact quotes (2026-11-07): a request's `okay_quote` (okay-llm `Ask.quote`: markers, sources) → mlx-scala's `Quote`
  port on the `Session` — between ⟦ ⟧ only a span of the sources (each tokenized alone; none given: the prompt).
- Lesson constraints (2026-12-12, specs/decode-port-lessons.md): an `Active` lesson's `constraints` become a decode
  port — `LessonPort` (okay-mlx) masks the forbidden tokens (`forbidden_tokens`: ids; `forbidden_text`: the whole text
  as a token sequence, so a word spelled in pieces is stopped too; `forbidden_sequence`: ids in order) so the model
  cannot write them; composed with a grammar or a quote via `Ports.both`. Read per request, so a retired lesson's
  constraint disappears at once. `Settings.lessonConstraints` (`OKAY_MLX_LESSON_CONSTRAINTS`, on). Measured:
  forbidding a token works; the first-token mask did not block "Banana" (`Ban`+`ana`), the sequence does (the port
  keeps the last tokens and blocks the one that would complete it).
- `MlxBackend` keeps one `PrefixCache` for all requests; `OKAY_MLX_DUMP=<dir>` writes each rendered prompt (a cache
  miss is where two prompts part — Claude Code's billing header and its mid-conversation system messages were two).
- The effects, the gateway, the server, the programs are okay-llm's; nothing here but the hardware and the wiring.

Build: `sbt test` (the backend on Qwen3-4B, skipped without it), `sbt "appNative/run serve 8090"`. Lines at most 120.
`RenderSuite` and `AbandonedSuite` load Qwen3-0.6B. Beside a loaded Qwen4 they are refused ("no room": 4 GB are kept for a
batch job); ask who measures on :8090, then `MLX_SCALA_BATCH_RESERVE_GB=1 sbt "appJVM/testOnly …"`: 4 of 4, 2027-01-02.

## Managed (2026-11-14)

- `Admin` (same port, /admin/…): `GET /admin/status` (the model loaded or none, loading, running, MLX memory, the
  machine's room and pressure, the last generation's speeds), `POST /admin/load {"model", "reload"}`,
  `POST /admin/unload {"force"}`. `Switching` can hold no model (the next request loads the one it names, else the
  last); a startup model that does not load leaves the gateway up. `Settings`: `"hidden": true` by model (not in
  /v1/models), `"*": {"unload_after_minutes": N}` (OKAY_MLX_UNLOAD_AFTER) — unloaded by itself when idle.
- ORGANS on `/mcp` (2026-12-23, `OrganPort`, okay-weft `organs-door`, its specs/organs.md §23): `organ_ask`,
  `organ_list`, `organ_define`, `organ_grow`, `organ_calibrate` — facts and a question in, an answer derived by
  datalog out. The reader is the model loaded (`MlxBackend.score`), the author too; `OKAY_ORGANS_READER`
  and `OKAY_ORGANS_AUTHOR` name others: none comes in by itself. `OKAY_ORGANS_LOG=1`: the options' scores.
- THE GATEWAY ASKING ITS OWN MODEL (`Inside`, 2026-12-23): the abilities, the organs and the loop call the backend in
  this process, never through a port. Make it on the request's thread (`Inside.of`): the client, the class (batch or
  not) and the token go with every question, on any thread, so a client gone or a time over stops it. In the log:
  `[client] inside: …`. Only the MCP tools `models` and `model_run` (`ModelTools`) still go through the door.
- `/mcp` (2026-11-23, `Events`): an MCP endpoint with the draft extension `io.modelcontextprotocol/events` — a `status`
  tool and push streams of `model.loaded`/`model.unloaded`, `memory.room {min_gb}`, `gpu.starved`/`gpu.freed`,
  `generation.done`; opencode ≥ 2.3 (`experimental.mcp_events`) sleeps on them; the machine an effect (`Gauge`).
- The desktop app (`desktop/`, SwiftUI, `desktop/build.sh`) manages models over these and the files: the HF cache,
  `~/.config/okay-mlx/models.json`, the LaunchAgent's MLX_MODEL, and opencode's provider (OpenChamber).

- `Origin.refused` (2026-12-28): a web page not of this machine (its `Origin`) and a `Host` that is a stranger's name
  get 403 on every route of the main port; programs send no `Origin`; IP addresses, localhost, host.docker.internal
  pass.

## Guests (2026-12-04)

- `Switching` keeps ONE model, except a SMALL one named by a request: at most half the size of the one loaded and 8 GB,
  with `OKAY_MLX_GUEST_MARGIN_GB` (4) of room, pressure < 2 — it is loaded BESIDE it as a guest (`guestFor`), serves its
  own requests, is unloaded after its own idle time (`Settings.unloadAfter`; its requests do not keep the main model
  busy) and with the main one (`ensure` of another main model, `unload`). `OKAY_MLX_GUESTS=0`: always switch as before.
  Why: opencode/rozum/okay-agent small requests on a 4B model unloaded Qwen4 with 100k tokens cached — ten minutes of
  prefill again. A request for another model than the loaded one is logged with the name asked and the client.
- Qwen4 snapshots are big (~24 KB a token): the service runs with `OKAY_MLX_PREFIX_GB=2` (LaunchAgent plist).

## The room for a request (2026-12-04)

- `Switching.awaitRoom` (`hold`): a request estimated at `OKAY_MLX_GATE_TOKENS` (8k, text/4) or more, arriving while
  generations run and the room short of `Memory.reserve` (OKAY_MLX_RESERVE_GB, 3 GB) for each of them
  (`Memory.roomFor`), waits — they let end; `OKAY_MLX_GATE_SECONDS` (300) and it starts anyway, logged. Why: two
  117k-token opencode streams on Qwen4-35B-oQ4e (32.8 GB in a 36 GB machine) gave 0.2–0.6 tok/s each, one gives 31;
  a request under the gate never waits (a title between an agent's steps), nor does a lone one.
- Light requests GIVE WAY (2026-12-28, `giveWay`): the next waiter has waited 10 s and no heavy request runs →
  light ones wait until it starts, `OKAY_MLX_YIELD_SECONDS` (60; 0: never) at most; not the gateway's own questions
  (`Switching.inner`). A waiter's model is looked at again after the wait. `bench/gate.sh` shows both on a gateway.
- The idle thread fits memory every 30 s with nothing running: `slotsWanted` drops 64 → 32 hot experts the moment the
  room is under half the model, and grows back only after ten easy minutes (64 → 32 → 64 each quiet second was what
  kept Qwen4 paging).

## The cache survives the model (2026-12-08)

- Why Qwen4 "did not answer" in OpenChamber: `Model.reslot` exists for Qwen3.5/3.6 only, so each memory fit of Qwen4 was a
  RELOAD (`close()` cleared the prefix cache in memory) — the next 100k-token request computed everything again, minutes
  with no token; its client timed out and retried, the retries queued behind their own ghosts (`awaitRoom` waits 300 s,
  a ghost's prefill runs on for minutes).
- `MlxBackend.persist()` (mlx-scala `PrefixCache.persist`): every snapshot in memory not on disk is written to the
  model's prefix store BEFORE `close()` (reload, unload, switch) and in each pause (`Switching` idle thread, 60 s quiet).
  Disk budget per model `OKAY_MLX_PREFIX_DISK_GB` (12). A lookup already read the store: unload + load → 17k tokens
  cached again, 1.3 s instead of 72 s (Qwen4, 2026-12-08). A prefix must be SHORTER than the prompt (an agent's next turn
  is; the very same request is not).
- `Switching.requestKey` (client + ALL the request; the session's head alone until 2026-12-28, when parallel agents begun
  alike stopped each other): a heavy request asked again drops the waiting one and stops (`MlxBackend.Cancellable`) the
  generation still prefilling — no ghosts. A client that went away is seen by its connection (`Server.watched`).

## The ladder of hot experts (2026-12-07/08)

- `Memory.ladder` whole → 64 → 32 → 16 hot experts a layer; `slotsWanted` moves ONE step: down at once when the room
  free beside the model is under one generation's reservation, the pressure is critical, or the last real generation
  decoded under `Memory.slow` (3 tok/s: a hot set paging its own experts, Qwen4 64 hot gave 0.4, 32 gave 28–35) —
  a generation that ran ALONE (`Running.crowded`: in a batch each one's speed is a share of the steps); up after ten
  easy minutes with the step's room in what is FREE (`Memory.free`: free + speculative pages, not the file cache —
  `Memory.room` counts the model's own resident weights, it read 12.2 GB while 0.1 GB was free and 4 GB swapped).
  `Memory.tooHot`: the hot COPIES (`Memory.copies`: MLX's active less the mapped weights, which it counts) over half
  the room found at load → 32. Qwen4 on the 36 GB machine loads on 32 (`slotsFor`: under `OKAY_MLX_WHOLE_HEADROOM_GB`,
  17, left beside the weights): with 4–5 requests at once 32 hot gave 7.3 tok/s each, 64 gave 4.3 with MLX at 34.4 of
  36 GB and swap full (all35 orchestra runs, 2026-12-15).
  MTP drafts and guesses are off on hot experts (a pass of seven tokens wants ~56 experts a layer).
- QWEN4 IS NOT ON THIS LADDER since 2026-12-23: `Layered` (Layered.scala) keeps 32 hot experts on 0, 5, 10, 20 or 40
  LAYERS, the others on the mapped file. It starts from the context about to run (`forContext`; `OKAY_MLX_APPS_GB`, 12,
  left to the system and the apps), takes one step more when the machine reads back over `OKAY_MLX_PAGING_GBPS` (0.3)
  while the model works (`vm_stat` pageins over busy seconds; not judged for 60 s after a load, 30 s after a pause),
  one step back after two easy minutes (never while the work since the last look, however short, reads over it).
  MTP drafts stay on up to 20 layers, so the answer is the same on any rung.
  36 GB Mac, usual apps, a 200-token answer: 0 layers 45 tok/s, 5: 39, 10: 36, 20: 30, 40: 18-20; 4 GB more taken by
  another process: still 0 layers, 33-46 tok/s, nothing read back (the apps were paged, not the model).
  `POST /admin/slots {"slots":32,"layers":10,"hold":true}` sets it by hand and holds it (a measurement).
- `OKAY_MLX_WIRED_LIMIT` (mlx-scala `Mlx.setWiredLimit`, okm_set_wired_limit): Metal's residency budget; "0" disables;
  unset leaves MLX's. Shown in /admin/status as `wired_limit_bytes`.
- Channels (2026-12-09): `scripts/channels.sh` — STABLE (:8090, the service) and NEXT (:8091, small model, unloads idle) run from
  versioned binaries `~/.okay-mlx/versions/<id>` via symlinks `channels/{stable,next,previous}`. `build` (sbt -> new version -> next),
  `promote` (next -> stable, auto-undone if it does not answer, refused
  when next is older), `rollback` (swap with previous), `status`, `prune`, `setup` (once).
  `update.sh` = build + promote, `rollback.sh` = rollback. The service plists run `channels/<name>/bin/okay-mlx`.
  In opencode each gateway is a provider with the same model ids: `okay-mlx` (:8090) and `okay-mlx-next` (:8091, titles "(okay-mlx next)");
  the desktop app's sync writes both (`OpenCode.put`, when the next service plist exists). Weights are mmapped, so the page cache is shared.

## Qwen4 managed (2026-12-08)

- A prompt CUT OFF (a cancel, a client gone, a reload) keeps its state once, as its session closes, when it is
  `MLX_SCALA_CHECKPOINT` (4096) tokens or more past its last kept place, and continues from there. Until 2027-01-02 a
  copy was kept every 16384 tokens while it was read: 1.9 GB at 130k tokens, when the weights most needed the memory.
  `/admin/status` shows `prefill_done/prefill_total` per generation,
  `waiting` (heavy requests queued), `prefix_cache` (memory and disk entries and bytes).
- Controls: `POST /admin/cancel` (all generations stopped, waiters dropped), `POST /admin/slots {"slots": 32}` (by hand,
  until the ladder moves it), `POST /admin/prefixes {"action": "persist"|"clear"}`.
- A light request (under the gate) naming another model that cannot be a guest is served by the model loaded when it was
  used in the last 10 minutes (`OKAY_MLX_LIGHT_STAYS=0`: switch as before): 236 loads of a 4B beside Qwen4 in a week,
  each unloading the 35B. A guest needs `OKAY_MLX_GUEST_MARGIN_GB` (2) of room, not its own size on top (mapped weights).

## Keep-alive and Qwen4's hot experts (2026-12-08)

- `Early` (Main's streaming path): a streaming request quiet for `OKAY_MLX_KEEPALIVE_SECONDS` (10) gets its response head and
  an SSE comment `: keep-alive` at once and each interval after; the gateway's own head is dropped (one head). A heartbeat
  that cannot write = client gone → `Switching.Token` cancelled → a waiting request stops waiting, a prefill stops (13 s after
  a killed curl, tested). Non-streaming requests have no heartbeat (no head to send before the answer).
- Qwen4 has HOT EXPERTS now (mlx-scala `Qwen4` + `ExpertCache`, as Qwen3.5/3.6): before, `Qwen4Load` ignored the slots, a
  "hot" Qwen4 was the whole model reloaded (cache lost) and the ladder was a no-op. Measured (M4 Max 36 GB, one story prompt):
  whole 38 tok/s, RSS 17 GB; 128 hot 22 tok/s 10.6 GB; 64 hot 25.6 tok/s 7 GB; 32 hot 24 tok/s 4.5 GB; 16 hot 21 tok/s 3.5 GB.
  `reslot` is in place (no reload). One request alone decodes alike on 32 and 64;
  a batch of several is faster on 32 here (no swap).

## Resident size (2026-12-08)

- `Memory.bytes(dir)` is what the model needs IN MEMORY (files less Qwen4's n-gram tables: 35.2 → 22.4 GB; `Memory.files` the
  files); /admin/status `loaded.bytes` is that. The ladder starts whole when the room is there, steps down in place at once
  (room under a reservation, pressure up, a crawling decode) and up one step per `OKAY_MLX_QUIET_SECONDS` (600): 64 → whole
  when the room beside the hot set holds 3/4 of the model and a reservation. A decode measurement is used once, moved or not.

## The soak (2026-12-08)
`scala-cli bench/soak.scala -- <minutes>` (SOAK_PORT) — random requests against the running gateway (short, long,
two at once, a client hanging up mid-stream, a guest on the small model, cancel-all) with the invariants checked after
each round: nothing running or waiting within 60 s, the gateway answering. A hung-up stream used to hold the model until
the watchdog (60 s): `Token.onEnd/end` now closes what a request's thread left open (Main's `finally`).

## Weft models (2026-12-09; IN PROCESS since 2026-12-10: weft.llm.WeftBackend from okay-weft-llm 0.1.0 (released on okay-weft Pages maven); `OKAY_MLX_WEFT_PROC=1` = the `weft serve` child below)

- A model named `weft/<repo>` (`weft/mlx-community/Qwen3-4B-4bit`; listed in /v1/models for what `weft models` lists) is run by
  okay-weft, not by mlx-scala's `Model`: `Weft.scala` starts `weft serve <repo> --port N` (a JVM process: Weft is JVM, the gateway
  native), asks it through okay-llm's `HttpBackend`, stops it when idle (`Settings.unloadAfter(model)`, 30 min if never), on
  `/admin/unload` and with the gateway. Its generations bypass `Switching`'s model, guests, ladder and prefix store (they are
  Weft's own process); weights are mapped files, so the page cache is shared. /admin/status has `weft` (model, port, running).
  Launcher: `OKAY_WEFT_BIN`, `../okay-weft/bin/weft`, `~/.okay-weft/bin/weft` — and beside it the NATIVE build (`run/.native/target/scala-3.3.8/okay-weft-run`, `sbt appNative/nativeLink` in okay-weft) when built, `OKAY_WEFT_NATIVE=0` keeps the JVM one; `OKAY_MLX_WEFT=0` off; port `OKAY_MLX_WEFT_PORT` (8190);
  logs `~/.okay-mlx/weft-<port>.log`. The child gets a PATH with the JDK (a service's is /usr/bin:/bin). Limits: Weft ignores
  penalties, `format`, `quote`; Qwen4 runs on Weft (2026-12-09: sparse indexer, hot experts tier, prompt-lookup guesses `WEFT_GUESS`, default 8, greedy only).

## The workshop: making a model from an agent (2026-12-09)

- `Workshop.scala`: `POST/GET /admin/workshop` and MCP tools `workshop_create` / `workshop_jobs` (on `/mcp`): an agent makes a
  model, polls the job, then asks for the id it made. A job is a process with a log (`~/.okay-mlx/workshop/<id>-<name>.log`).
  Kinds: `derive` (`weft create derive`: the source's layers as `layers` says — `pairs`, `repeat:A-B:N`, a list — into
  `local/<name>`, run by the gateway and as `weft/local/<name>`; Weft's Decoder runs `okay_layer_map` too), `program`
  (`weft create program`: Scala `class X(config: String) extends LmFamily`, compiled into the model, `weft/local/<name>`; the
  source is refused if it names native access, processes, files, the network — a text check, NOT a sandbox), `train`
  (`scripts/train.sh`, LoRA on `examples` [{prompt, answer}] with mlx-scala: the model `<from>+<name>`, an adapter the gateway
  applies without loading the base again; runs on Weft too: `weft/<repo>+<adapter>`, 2026-12-09).
- A model with a `recipe.json` (derive/program snapshots, train adapters) is asked for ON PURPOSE: `lightStays` never swaps it for the
  loaded model (it did: a request for `local/x` was answered by the Qwen3.5 loaded, silently). Made `local/…` models are shown
  (`Settings.unhide`); `Weft.models` lists the not hidden ones. Tools: `OKAY_WEFT_BIN`, `OKAY_MLX_TRAIN` or the checkouts.
- Measured 2026-12-09 on the native gateway: train 2 examples × 30 epochs on Qwen3-0.6B → `…+facts06` answers "8090" to the
  question (the base: a paragraph); derive `pairs` runs on both engines (untrained loops are noise: the map is for training
  with adapters); a program that delegates to `LmFamily.builtin` equals the base on Weft.

## Agents on one gateway (2026-12-22, specs/agents-on-the-gateway.md)

- The log names a request's client (`[opencode] 13069 in, ...`) and says the prompt's own work when most of the time
  to the first token was waiting: `prefill 31813 ms (work 30292 ms)` (mlx-scala `Timing.prefillWorkNanos`).
- The bulk lane: interactive before batch (`X-Okay-Class: batch`, `OKAY_MLX_BATCH_CLIENTS`), and a prompt read longer
  than `OKAY_MLX_BULK_AGE_SECONDS` (60) goes by arrival — shortest-first alone starved opencode's 17k-token prompt for
  ~50 min behind a batch of 4476-token prompts.
- `Heads`: where a client's prompts part (opencode writes the date and the directory 12.8k tokens into a 13k system
  part) is one more mark, the first (durable: on disk at once); heads in ~/.okay-mlx/heads/<model>.bin. `OKAY_MLX_HEADS=0`
  off, `OKAY_MLX_HEAD_MIN` (2048).
- SHORT PROMPTS (under `Session.shortPrompt`, 2048 tokens; most requests are): a pass costs ~0.11 s whatever it holds
  and 1.1 ms a token, and one took three passes for its marks. Now its rest is read in one, a state kept only
  `OKAY_MLX_WORTH` (128) tokens or more past the last kept (0: as before). `ShortHeads`: the beginning a client's last
  prompts share, inside the message, kept from the third prompt on (`OKAY_MLX_SHORT_HEAD_MIN` 48, 0: off). A twin's
  leader keeps the state for others only when one waits (`MlxBackend.Gate`).
- `Timeline`: what the MLX thread's time went to (writing, reading, away, idle), a line each 10 s of work in
  ~/.okay-mlx/timeline.tsv; `GET /admin/timeline?minutes=60` sums it by the sessions decoding. `OKAY_MLX_TIMELINE=0` off.
- `Switching.sessionKey` hashes the whole head (SHA-256): the first 4000 characters made two opencode sessions one.

## Parallel agents and the machine (2026-12-09)

Findings (measured, Qwen4, 36 GB machine): a session decoding beside another's long prompt got ONE step per prefill
chunk in a single FIFO queue (96 tokens in 42 s against 679 in 69 s with the lanes); and the worst slowdowns came from
OTHER PROCESSES (okay-desk benchmarks, `weft bench`: 12–27 GB beside the gateway → swap 20 GB, Qwen4 at 1.4 tok/s), not
from scheduling. Prefill itself is 820 tok/s at any chunk size 256..2048 and unaffected by decode steps between chunks
(mlx-scala `qwen4Interleave`).

- **Two lanes on the MLX thread** (`MlxBackend.OnThread`): `apply` (a token's step, status) and `bulk` (a prompt's chunk).
  While sessions decode (`decoders`), bulk gets `OKAY_MLX_PREFILL_SHARE` (0.5) of the time; the thread is never idle
  (OKAY_MLX_TRACE=1 logs its steps/bulk/idle split every 5 s). `OKAY_MLX_LANES=0`: one lane as before.
- **Prefill chunks** are sized by the chunk's OWN run time (`OKAY_MLX_CHUNK_MS` 250, 128..`OKAY_MLX_SHARED_CHUNK` 1024).
  The wall time of the call includes the steps that ran first and read as the chunk's cost shrank every chunk to the floor.
- **Prompts are tokenized off the MLX thread**, once per `Ask` (the gateway counts, then starts): a 100k-token prompt held
  every decoding session. The tokenizer's word cache is not thread safe, so one tokenizing at a time (`tokenizing` lock).
- **Hot experts**: a slow decode steps the ladder down only where memory can be the reason (`Memory.slotsWanted` — no room
  to grow into). A 130k-token context decodes at 1–10 tok/s on a whole model with 46 GB free; dropping its experts made it slower.
- **A person's request first** (`BigLock`, mlx-scala `BigModel` roles): the gateways run with `MLX_SCALA_BIG_ROLE=interactive`
  (in both LaunchAgent plists; a plist change needs `launchctl bootout` + `bootstrap`, `kickstart` keeps the old
  environment). Before loading a model ≥ 8 GB a holder of `~/.cache/mlx-scala/big-model.lock` that is not a gateway
  is sent SIGTERM and waited for (40 s); `OKAY_MLX_PREEMPT=off` disables. Gateways never touch each other. The gateway
  beats `~/.cache/mlx-scala/interactive.beat` at each request and while generating; a BATCH process (any other: the
  default role) is refused a big model while the beat is younger than `OKAY_BIG_INTERACTIVE_SECONDS` (600).
  `MLX_SCALA_BIG_WAIT_SECONDS=n` makes a batch job wait instead of fail. Run benchmarks that load Qwen4 as batch jobs.
- `/admin/status` `memory_parts` (2026-12-15): MLX's active split by `Memory.parts` — `weights_mapped_bytes` (as MLX
  counts them, held by the file cache: at most the resident files, measured with the hot copies — a dense model's files
  hold tensors it never loads), `hot_copies_bytes` (measured after the load and each reslot, `MlxBackend.measureHot`;
  fixed between reslots), `prefixes_bytes` (snapshots; a KV block several share counted once — mlx-scala
  `PrefixCache.bytes`, 2026-12-16; and Qwen4's delta-rule states, counted 0 until then: after an 8-task orchestra
  run 100 snapshots held 8.3 GB, the cache said 1.0, `other_bytes` read 7.3 GB idle and `OKAY_MLX_PREFIX_GB` 4 never
  dropped one — clearing the prefixes freed it all; `leakProbe` in mlx-scala shows a session leaves 0), `contexts_bytes` (EXACT: the running
  generations' states by mlx-scala `Session.stateBytes`, less KV blocks a snapshot holds too; `contexts_kv_bytes`,
  `contexts_kv_shared_bytes`; per generation `state_*_bytes`), `other_bytes` (the rest: buffers, activations),
  plus `mlx_cache_bytes`, `mlx_peak_bytes` (MLX's peak since start: NOT memory used — a load maps every file of the
  model as arrays before it drops what it does not use, so Qwen4's peak is its 35.2 GB of files, none of it read);
  and `machine` (free, file cache, anonymous, wired, compressed, swap; `Memory.machine`, sysctl at most every 5 s).
- A short answer (under 8 tokens, `Metrics.shortReply`) is shown by its decode time (`decode_ms` in /admin/status
  `recent` and `last_generation`, the monitor, the desktop panel), not tokens a second: 5 tokens over 17 s in a batch
  read as "0.3 tok/s" while the long answers beside them ran 15–21.
- Measure with `bench/fairness.sh PORT MODEL DEPTH` (`A_TOKENS=1500`: A's length) on a QUIET machine (no other
  `okm.lib` JVM: `pgrep -f '[o]km.lib'`).

### Context ceiling (2026-12-09)
Desktop settings sheet field "Context ceiling" (`context_cap` in models.json, per model or `"*"`): opencode's
`limit.context` becomes `min(model context, cap)`, so it compacts earlier. Default 100000 for Qwen4 (decode slows
with length), else the model's own (max 262144); any value 1024..model max is accepted (the field shows the default); saving resyncs opencode.

### Qwen4 at long context (2026-12-09)
mlx-scala `qwen4-prefill` 9769153: a prefill chunk past the indexer budget attends over each query's own gathered keys
(top-512 blocks + tail) instead of a mask over all keys (100k: chunk 128 2139→513 ms, chunk 512 6096→3277 ms; logits
within the old path's own chunking noise). Decode standalone at 100k is ~30–90 ms/token (moe dominates), so the
5–6 tok/s seen in the gateway at 185k is the gateway's share (memory, ladder), not the model. Profile with
`qwen4LongProfile n` (llm tests; needs the model unloaded from the gateway), check equivalence with `qwen4GatherCheck`.
Left: the gap gateway vs standalone, moe at cold experts, sparse still 45% of a 512 chunk.

## One memory ceiling (2026-12-09)

`Ceiling.scala`: everything the gateway holds — its model, its guest, each Weft model — under ONE ceiling
(`OKAY_MLX_MEMORY_GB`, default 80 % of RAM). Before a load (`Switching.load` for a non-guest, `Weft.proc` for a new
Weft model) `Ceiling.make` plans: idle holders give back, the longest idle first (an idle gateway model is freed, an idle
Weft model stopped); a busy one never; if it still does not fit, the request fails — HTTP 503 `memory_ceiling`, Retry-After 30 — with "memory ceiling X GB: <model>
needs N GB and <holders> hold M GB and are busy". The same files held twice (gateway + Weft) count once.
`/admin/status` has `ceiling` {limit_bytes, held_bytes, holders[]}. Checked live with a 4 GB ceiling: Qwen3.5-4B →
weft/Qwen3-4B (the first given back) → Qwen3.5-4B (the Weft one stopped). CeilingSuite (no model).

### Two gateways on one big model (2026-12-10)
`BigLock.coHolders(dir)`: a gateway loading a big model another live process already holds (the lock file's lines are
`pid role label`) opens it with 0 hot experts (every expert read from the mapped weights — pages shared, no copies of
its own), and `fitMemory` leaves it there. Before this, next took 32 hot copies beside stable's 64 and was killed
(memory) at its first request. Both answered a 27k-token prompt together on the 36 GB machine, but slowly (next's
prefill 336 s vs 50 s alone, swap 3→5.5 GB): the memory is shared, not larger. Test next with a small model unless you
need two copies of the same big one.

## Jump-forward in grammars (2026-12-18)
- mlx-scala `Port.forced` (0.1.0, 586bfbe): tokens a port allows only one way are taken without a pick and fed in the
  pass with the token read. `PlanPort.forced`: the characters the grammar takes one way (the vocabulary's alphabet by
  frequency, two found = free), up to 48, stopping where the text may end; tokenized under the `tokenizing` lock, the
  last token left out (it may merge with what the model writes next), each kept while the grammar takes its text.
  `Ports.both` cuts one port's run to what the other `Admits` (LessonPort does; a Quote does not: no jump beside it).
  `OKAY_MLX_JUMP=0` off. Measured: Qwen3-4B plan grammar 57–77 → 114–128 tok/s; `forced` 0.1–0.4 ms a step on
  Qwen4's vocabulary (`JUMP_BENCH=<tokenizer.json>`, JumpBench). The text differs from a run without the jump at
  temperature 0 (the forced text is tokenized canonically, not as the model would split it) and stays valid.

## Several at once, measured (2026-12-28)
- Qwen4 on an idle 36 GB machine, short prompts, all writing, twice in turned order: 70, 95, 121, 140 tok/s in total for
  1, 2, 3, 4 requests. The 26-30 each of three seen in real work the same day is prompts being read beside (the share)
  and longer contexts, not the batch.
- `channels.sh build` builds on the PUBLISHED mlx-scala, okay-llm, okay-weft fetched anew (`~/.okay-mlx/build`): the
  local 0.1.0 of mlx-scala was a day older than the published 0.1.0. `LOCAL=1`: with what is on this machine.
- The log's lines begin with their local time (`Stamped`); a log over 50 MB is packed beside itself at a restart.

## JSON schemas (2026-12-28)
- `response_format: json_schema | json_object` holds the answer (`JsonSchema` → `PlanPort`; before, it was ignored in
  silence). Fields in the schema's order, optional ones may be left out; an object that names its fields has no others
  unless `additionalProperties` says so. After the thinking (`Thinking`), when the model thinks; with tools, a tool
  call may come instead. `pattern`, `format`, `minimum`... are not held to (logged); a shape it cannot read (`not`,
  `patternProperties`, `prefixItems`, a `$ref` outside) and a `weft/` model get HTTP 400 with the reason, before a
  model loads. The Responses API's `text.format` is the same (okay-llm's `Responses.chat` hands it on).

## The wired limit measured (2026-12-21)
- Qwen4 on the 36 GB machine with ~12 GB of other apps: at `OKAY_MLX_WIRED_LIMIT=0` the gateway's own GPU buffers
  (IOAccelerator, 5.4–8 GB: dense weights, hot experts, cache, states) are swapped/compressed by the system — 3.6 GB under
  the orchestra's load, all of them after an hour idle (the first request then reads them back: prefill 8.75 s, not 0.34).
- `POST /admin/wired {"gb"}` sets it live and for the next loads (a load puts the weights in the residency set; set later,
  the buffers already made stay out — reload). 12 GB: nothing of the gateway swapped, but the machine's wired goes to
  28–29 GB (the mapped weights wired too), free 0.1 GB. 4 streams of 4k-token requests,
  10 min a phase (12 / 0): 3794 / 7788 tokens served, decode median 9.0 / 8.4 tok/s (the 12 phase first after a load;
  a third phase was spoiled by a 23 GB okay-desk benchmark JVM started beside it). Idle, the
  residency set does not keep it either (wired back to 2.5 GB, 5.2 GB swapped after 20 min). KEEP 0 until a clean A/B
  says otherwise: no gain shown, and 28 GB wired on a 36 GB machine starves the rest; Metal paging its
  own buffers costs less than starving the rest of the machine.
- KEPT WARM (2026-12-22, `MlxBackend.warm`, the idle thread of `Switching`): idle for OKAY_MLX_WARM_MINUTES (5; 0:
  never),
  every own buffer of the model is read once (mlx-scala `Model.touch(model.resident)`: weights but mapped experts, hot
  experts' copies; Qwen3-4B 2.26 GB in 21 ms resident) and the newest OKAY_MLX_WARM_PREFIXES (4) snapshots — what the
  system paged out comes back then, not in a person's next prefill. Not a request: the unload clock, the pause and
  the interactive heartbeat untouched (a batch job may still take the room once the gateway is idle 10 min).
  Only at a normal pressure (1): under pressure it would fight a batch job for the same pages (swap both ways).
  Logged when it took over 1 s (`kept warm: N s`): that is how often idle buffers were paged.

## The heap given back

Scala Native's collector never returns a page its heap touched: 3.4 GB held after an agent's hour with the model
unloaded, 4.8 GB while an 85k prompt was read (2026-12-24). `HeapBack` collects and gives the free blocks' pages back
every `OKAY_MLX_HEAP_BACK_SECONDS` (30; 0: never) while requests come and once after the last one. `okay_heap.c` does it
under the block allocator's lock, compiled against the headers of the nativelib that is linked (`build.sbt` unpacks
them); without the collector's define it does not compile, rather than doing nothing. A lower
`GC_MAXIMUM_HEAP_SIZE` is not the way: 1 GB crashed on a 20k prompt.
5 GB was tried on :8090 on 2027-01-02 for a quarter of an hour and taken back to 12: the gateway slow after a long
read was the hot copies' ladder (`Layered.prompts`), not the heap, and 4.8 GB were seen at 85k tokens.

Live on Qwen4, requests of 3–4k tokens one after another: 1.0–1.7 GB given back a time, 0.14–0.15 s to collect and
0.02 s to return; between two times the heap grows again (0.8–2.4 GB seen).

`cache_gb` on Qwen4 (2026-12-24, eight prompts of 3–4k, mixed order): 0.25 against 1 GB holds 0.5–0.9 GB less after a
request at the same speed (decode 31 and 32 tok/s, within the noise); 0 decodes at 25. The peak in a prefill did not
change.

## Edits checked (2026-12-28)

- MCP `code_check {root}`: compiles, asks symdex which tests reach what differs from the last commit, runs them.
  PASSED / DOES NOT COMPILE / TESTS FAILED / NOT TESTED / NOT CHECKED: what could not be found out never passes. Call it
  before you commit: what is committed is not looked at. `code_tests {root, files?}` only names the tests.
- MCP `code_ask {root, goal, rules?}`: a goal of Prolog over the same index and git (okay-prolog's module `code`), as
  `untested(S)` or `calls(Who, "Switching.requestKey")`; nothing is built or run, and no model is asked.
- A build runs whatever its folder says, so which folders, and by which commands, is a person's word, in
  `~/.okay-mlx/checks.json`, never a request's or a model's. Absolute paths: a service has a short PATH.
  `{"/path/to/checkout": {"compile": ["/path/sbt", "--client", "appJVM/Test/compile"],
  "test": ["/path/sbt", "--client", "appJVM/testOnly {tests}"]}}`, `"seconds"` (600) for each. Its git worktrees are
  allowed with it.
  A service has the system's old Java too: begin both with `"/usr/bin/env", "JAVA_HOME=...", "PATH=..."`.
  `"skip"`: classes never run by a check, those that load a model above all; a check names them as NOT RUN.
- A local model whose agent says it works in such a folder ("Working directory: ...") has `code_check` with no MCP.
- Each verdict on an allowed folder is a line of `~/.okay-mlx/checks.jsonl` (`at, root, verdict, files, why`): a failure
  and the `passed` after it in one folder are a fault and its mending, for lessons (`scripts/learn.sc`). It stays here.
- `okay-mlx code-check hook` is Claude Code's Stop hook (`CheckHook`): an agent that ends its turn in an allowed folder
  has its edits checked, what is wrong goes back to it, once for a state of the files. In `~/.claude/settings.json`.
- sbt says success for a suite that does not exist, so a suite counts as run only when its name is in the output.
- The sbt server a check leaves goes after 10 idle minutes (`serverIdleTimeout`); another project wants the same line.

## symdex (2026-12-28)

- Who calls, implements or uses a symbol, and which tests to run after a change: ask symdex, not grep: it
  knows unqualified calls, overloads and dispatch. Text, comments, JSON, scripts: grep. MCP `symdex`, or
  `~/.symdex/current/symdex/bin/symdex` with `references query=Switching.requestKey callers=true`,
  `query 'goal=tests_for(@Switching.requestKey, T)'`.
- The index follows the last JVM compile of THIS checkout: `sbt appJVM/Test/compile`; a worktree needs its own.
  The MCP entry is each machine's own: `claude mcp add -s local symdex -- <symdex> serve --root <checkout> --lean`.

## Lessons told, the web (2026-12-28)

- Until now an `Active` lesson with no constraint reached no model. Now `Lessons.write` keeps `lessons.md` beside the
  store and opencode's `instructions` names it. In it: every `global` lesson, `Active` or `Proposed`, nobody asked
  first (the owner's decision, 2026-12-28; until then a person approved each). So a model's proposal reaches every
  agent, and what moved it may be a stranger's page: look at what came in okay-remote, Learn, and withdraw it there.
  Its daemon writes the store and the sheet itself: what counts as told and the sheet's text change in both. A
  proposed lesson's `constraints` are in force only once approved. A `Told` event: since when.
- Two more of the model's own tools (`AbilityPort`): `propose_lesson` and `web_search` (`Web`: Exa's
  open MCP door by the system's curl, no key; on `/mcp` too; not given to a client that has a search of its own;
  `OKAY_MLX_WEB=0` off). Each query is in the log; one with a path, a mail address or a key is not sent. No tool opens
  an address the model makes: it could carry out what the model has read.
- `scripts/learn.sc` reads opencode 2's `session_part` and Claude Code's transcripts (it read a table not written since
  December: nothing). `--compose`: the loaded model writes lessons from the failures that repeat, proposed; `--measure`:
  a lesson's failure in 100 calls of its tool, before it was told and since. A lesson is measured by a signal
  `error:<tool>:<how the message begins>`. It reads `checks.jsonl` too, as calls of `code_check`: a lesson is made of a
  fault that an agent's edit mended, three times alike; a test that passed with nothing edited, or a fault left for an
  hour, is none. `--measure --retire` withdraws one that did not help (10 failures to be expected since, and as many
  came), never one a person approved. A failure whose lesson a person withdrew gets no other.
  At the start, 16 days: 68 failures in 14620 calls,
  14 of them an edit's
  oldString not found.
- IN A PERSON'S HANDS (2026-12-29, `Learning`, specs/learning-panel.md): `GET/POST /admin/learn` runs `scripts/learn.sc`
  (`report`, `compose`, `measure`, `weed`, `stop`; one at a time), `teach {rule}`, `tell {id, rule}`, `nightly {on}` (off
  by default: from 3:00, once a day, the model unasked for 10 min). State and what each run said: `~/.okay-mlx/learn/`.
  Shown by the desktop app's Learning tab and okay-remote's Learn screen. A run is the gateway's child: a restart
  interrupts it.

## A text trained into Qwen4's PLE rows (2026-12-29, `PleTrain`)

- `POST /admin/ple {"name", "file"|"text"|"texts", "tokens" (128), "epochs" (1), "lr" (0.05), "check"}` trains the
  LOADED Qwen4 (no second copy): mlx-scala `PleRows` (branch ple-rows) — the loss of each next token, the gradient by
  the layers down to the n-gram rows the text reads (layer by layer: one graph's delta-rule states would be ~7.5 GB at
  128 tokens), row-wise Adagrad. Each step is a BATCH chunk on the bulk lane; it waits while the pressure is high or
  the room under `OKAY_MLX_PLE_ROOM_GB` (1.5). Every tenth window (at most 8) held out, its loss before and after.
  `{"stop": true}` stops and saves; `GET /admin/ple` the job. `check`: the gradient's slope against a measured one.
- The result is an adapter file (`ple.<layer>.rows`, `ple.<layer>.change`, kind ple-rows) + `recipe.json`:
  `<repo>+<name>` puts the changes on (`MlxBackend.use`: `Qwen4.pleChanges`), the weights untouched.
- Measured 2026-12-29 on the live gateway (Qwen4, 9 KB chapter of effects-book cut to 6 KB, 64-token windows, 20
  trained + 2 held out, lr 0.05): a step ~1.3 s; 18254 rows changed. The trained windows' loss fell 3.39 (epoch 1)
  → 2.32 (epoch 5): the gradient leads; held-out 3.699 → 3.682 (barely). `check` with eps 0.01 disagreed (0.23 vs
  −1.04): a move that small drowns in the rows' bf16 rounding — not yet a proof either way. Asked to continue a
  trained passage in chat, the base paraphrased, `+eb-5` refused it as copyrighted: rows of common tokens moved, the
  model's manner with them. Training a raw text is not yet teaching it to the chat.
- `eps` (check's step, 1) and `chat` (2026-12-29): the gradient check by step 0.5 / 2 / 4 measured 0.37 / 0.17 / 0.10
  against 0.23 by the gradient (0.01 drowns in bf16): consistent, curvature. `chat: true` trains each window as the
  answer to "Continue the text of the book, word for word:" + the window before: 5 epochs, 19 windows, 6.4 min,
  held-out 3.447 → 2.878, trained 1.44. Asked so, the base refuses (copyright); `+eb-chat` goes on in the book's
  voice and line width but writes its own text, not the book's: the manner is learned, the content not (yet).
- CONTENT LEARNED (2026-12-29, `+eb-mem`: chat windows, lr 0.2, 10 epochs, 17 min beside other requests): trained
  windows' loss 0.09, held-out 3.447 → 4.465 (overfit). Asked to continue — the exact trained prompt: three lines of
  the book word for word; a prompt cut 200 characters elsewhere: the book's next lines ("the retry sent the payment
  twice; a library we did not know we depended on opened a connection at …", "Each of these is about a reach: a"),
  one phrase its own. The base and `+eb-chat` (lr 0.05, 5 epochs) write plausible lines that are not the book's.
- PER REQUEST (2026-12-29, branch ple-session; mlx-scala `Session(prepare)`, `Qwen4.pleFor`): a PLE adapter
  (`Adapters.ple`: its recipe's kind) is never put on the model — `Switching.wanted` drops it, the generation
  (`MlxBackend.ownRows`) gives its session's states the rows, its prefixes a cache of their own. The plain model and
  `+<rows>` run in one batch (checked: model adapter null, the base refusing and `+eb-mem` saying the book at once).
- FROM AN AGENT: MCP `ple_train {name, folder|files|text, preset: memorize|manner, stop}`, `ple_jobs`,
  `ple_forget {name}`; admin `POST /admin/ple` (also `folder`, `files`; a preset's numbers overridden by
  `lr`/`epochs`/`tokens`/`chat`), `POST /admin/ple/forget {name}`, `GET /admin/ple` (the job and the adapters made).
  A folder: its text files by extension, not hidden/target/node_modules/build; each file windowed alone; at most
  `OKAY_MLX_PLE_MAX_KB` (512) a job.
- The desktop app's TEXTS tab (`desktop/TextsView.swift`, 2026-12-29): a folder or a file, a name, Memorize its lines /
  Take its manner, Teach; the job's progress and losses, Stop and keep; the taught texts with their held-out loss
  before → after and Forget. A taught text reaches opencode by the Models tab's sync (`offered` lists every adapter).

## A book as an addition: `<model>+<book>` (2026-12-29, branch books, `BookPort`; installed)

- `~/.okay-mlx/adapters/<book>/book.pl` (okay-prolog's program of a book) beside the PLE rows or LoRA of that name, if
  any. `<repo>+<book>` answers a person's question from the program: the model reads it by a schema (`Inside`), the
  program finds, its words are the answer with steps, conditions and the book's quotes. What the book does not tell the
  model says, after the line "Not from the book …". The rows are on for both when they are there. `able/` works as
  before, `plain/` is the model as it is, `+<book>` alone the model loaded.
- Passed by: a turn after a tool, a title or summary (no tools, a system message that says so), a reply with a format.
- The program is run by `runIsolated`: the gateway's request is a program itself. A test that calls the port past
  `Gateway.route` does not see a nested run.
- `/admin/ple {"name", "pairs": <file of {"prompt", "answer"} lines>}`: pairs beside texts or alone (okay-prolog's
  `practice` makes them of a program). `ple_forget` takes the rows and leaves `book.pl`.
- THE SHELF (2026-12-31): books are apart from models. `GET /v1/books` lists them, each with what it is about (the
  program's first line `% about: …`, else its quantities); `+<book>+<book>` joins the laws of several (`Books.joined`;
  one book's weights are used only alone); `+books` is the whole shelf: the model picks at most three by the question
  (`Books.pick`), or none. A book put in the folder is there at once.
- To try with no model loaded: `MLX_MODEL=<repo> OKAY_MLX_ADAPTERS=<folder> okay-mlx books 8099`, over the gateway of
  :8090. Seen so: 2 to 15 s an answer, 54 s while rows were being trained; 0.5 to 1.2 s to find the book has none.
- okay-prolog 0.1.0 (JVM and Native) comes from its Pages; its `runs/` has the measurements' scripts.

## Bits by layer, measured on the live model (2026-12-30)

- `POST /admin/bits {"pairs": <file of {"prompt", "answer"} lines>, "bits": 2, "layers": [..]}`, `GET /admin/bits`,
  `{"stop": true}`: how much each Qwen4 layer's experts lose at 2 bits (`Bits`, mlx-scala's `Sensitivity`): the KL of the
  model's next token, a line a layer in `~/.okay-mlx/bits/`; the same pairs asked again go on where the file ends.
  `"planes": true`: the two high bits of the 4-bit codes (mlx-scala's `Planes`), not the weights quantized again.
- `POST /admin/against {"name", "questions", "out"}`, `GET /admin/against` (`Against`): Qwen4 against squeezed ones of
  its own. `"name": "own"`: the loaded model answers, its answers and distributions are kept; then `/admin/load` a
  squeezed one in its place and ask the same questions by another name: answers right, the same picks, the KL, tokens a
  second by the same plain loop. ONE in memory at a time: experts mapped beside the model's own are read whole from
  the disk for every token (0.16 a second). `self_kl` is the model against itself.
- Some experts exact, the others coarse: `{"counts": <file>, "calibrate": <pairs>}` counts the picks, mlx-scala's
  `qwen4Blurred <counts> <k> <out>` writes the model (`Requant.blurred`: the size of the whole one, a trial only).
- No second copy: `qwen4Sensitivity` needs 27 GB free beside the gateway, which the 36 GB machine does not have.
- A layer is squeezed, one window run and the layer given back in ONE task of the MLX thread (`BitsSuite`): a request
  never meets a squeezed layer; it may wait for that task (`longest_task_ms`). Between tasks the job waits while any
  request runs. `restored_kl` at the end is the model against its own first distributions.

## PLE rows that generalize, not memorize (2026-12-30, branch ple-general)

- `/admin/ple` options: `probe` (a file of {prompt, answer} pairs NEVER trained: questions in other words than the
  text's), `patience` (2: epochs without a better one, then it stops), `decay` (L2 on the changes toward the table,
  mlx-scala `PleRows(decay)`), `harm` (0: with a probe, an epoch whose held-out loss is over the loss before training
  by more than this is never kept). The rows of the best epoch are kept (`PleRows.snapshot/restore`), not the last;
  `GET /admin/ple` shows `curve` (epoch, trained, held, probe), `best_epoch`, `stopped_early`, the probe's losses.
- Measured on three effects-book chapters (34 KB, 120 chat windows, lr 0.2, 6 epochs) and 9 own-words questions
  whose answers are passages of those chapters (book-matrix `probe.scala`, `answers.scala`):
  A (no decay): probe 3.65 → 2.51, held-out 3.44 → 4.44; asked plainly, the passage's words in the answer 9.5 % (base)
  → 17 %, but with broken phrases ("a rest is will be consumed") and confident invention.
  B (decay 2e-5): epoch 2 probe 3.03 with held-out 3.37 (A: 3.04 / 3.56), the end alike (2.51 / 4.11); answers whole
  sentences in the book's manner, 19.7 %. The decay delays the harm, it does not stop it.
- Held-out windows of the same text and the probe DISAGREE: kept by held-out, A keeps epoch 0 (nothing); by the probe,
  epoch 6 (the most harm). Hence `harm`: the probe better AND the text never seen no worse.
- C (decay 1e-4, harm 0): epoch 2 probe 2.76 with held-out 3.58 — refused (over 3.44), nothing kept. With 8 held-out
  windows a difference of 0.15 is noise. D, the same with harm 0.15: a DIFFERENT curve (epoch 1 probe 3.21 against
  C's 3.58; the same seed: the GPU's rounding and the batch beside), epoch 1 kept (probe 3.21, held-out 3.42), but asked
  plainly 11.6 % and broken starts ("The: the") and a loop: one run is a hypothesis, the losses do not foretell the
  answers.
- Why the starts break: a window's gradient reaches every row it reads, the instruction and the chat template the same
  in all 120 windows — their rows moved most, and they begin every answer. `answer_only` (on with `chat`; mlx-scala
  `PleRows(answerOnly)`, `Qwen4.pleRowsFrom`): only the rows the answer reads change. E (answer_only, lr 0.2, decay
  1e-4): the TRAINED loss rose (3.79, 4.63): lr 0.2 on the text's rows alone diverges; nothing kept.
- An epoch no better than none keeps nothing (no adapter, no folder).

## Agents going round in a circle (2027-01-01, specs/again.md)

- `Again`: once 3 tool answers in a row brought nothing new (same call, same answer; A-B-A-B too), the answer says so to
  the model, a long one in place of itself. Of the messages alone, so the prefix cache holds. For agents' requests
  (`AbilityPort`); `plain/` and `OKAY_MLX_AGAIN=0` without. In the log: `again: N answers in a row brought nothing new`.
  14 recorded loops ended within 4 steps: 2 -> 13 at temperature 0, 10 -> 14 at the model's own.
- Thinking, which opencode never asks for, ended the loops in 14 tasks (6 -> 0; at the step limit 7 -> 0) for about the
  same time; more right solutions are not shown (5 -> 7) (2027-01-02, specs/again.md). The gateway's default
  is unchanged; opencode asks Qwen4 to think since then: `"thinking": true` by model in models.json, which the
  desktop app writes into opencode's entry (`OpenCode.block`). `<model>#quick` in opencode: a session without.
- `value X is not a member of mlx.llm` on a fresh checkout: sbt remembers an older 0.1.0 of mlx-scala. Remove
  `app/.jvm/target/{streams/_global,scala-3.3.8}/update` and run with the build's cache, as `channels.sh build` does:
  `COURSIER_CACHE=~/.okay-mlx/build/cache sbt -batch -Dsbt.ivy.home=$HOME/.okay-mlx/build/ivy ...`.
