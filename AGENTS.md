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
- `MlxBackend` keeps one `PrefixCache` for all requests; `OKAY_MLX_DUMP=<dir>` writes each rendered prompt (a cache
  miss is where two prompts part — Claude Code's billing header and its mid-conversation system messages were two).
- The effects, the gateway, the server, the programs are okay-llm's; nothing here but the hardware and the wiring.

Build: `sbt test` (the backend on Qwen3-4B, skipped without it), `sbt "appNative/run serve 8090"`. Lines at most 120.

## Managed (2026-11-14)

- `Admin` (same port, /admin/…): `GET /admin/status` (the model loaded or none, loading, running, MLX memory, the
  machine's room and pressure, the last generation's speeds), `POST /admin/load {"model", "reload"}`,
  `POST /admin/unload {"force"}`. `Switching` can hold no model (the next request loads the one it names, else the
  last); a startup model that does not load leaves the gateway up. `Settings`: `"hidden": true` by model (not in
  /v1/models), `"*": {"unload_after_minutes": N}` (OKAY_MLX_UNLOAD_AFTER) — unloaded by itself when idle.
- `/mcp` (2026-11-23, `Events`): an MCP endpoint with the draft extension `io.modelcontextprotocol/events` — a `status`
  tool and push streams of `model.loaded`/`model.unloaded`, `memory.room {min_gb}`, `gpu.starved`/`gpu.freed`,
  `generation.done`; opencode ≥ 2.3 (`experimental.mcp_events`) sleeps on them; the machine an effect (`Gauge`).
- The desktop app (`desktop/`, SwiftUI, `desktop/build.sh`) manages models over these and the files: the HF cache,
  `~/.config/okay-mlx/models.json`, the LaunchAgent's MLX_MODEL, and opencode's provider (OpenChamber).

## Guests (2026-12-04)

- `Switching` keeps ONE model, except a SMALL one named by a request: at most half the size of the one loaded and 8 GB,
  with `OKAY_MLX_GUEST_MARGIN_GB` (4) of room, pressure < 2 — it is loaded BESIDE it as a guest (`guestFor`), serves its
  own requests, is unloaded after its own idle time (`Settings.unloadAfter`; its requests do not keep the main model
  busy) and with the main one (`ensure` of another main model, `unload`). `OKAY_MLX_GUESTS=0`: always switch as before.
  Why: opencode/rozum/okay-agent small requests on a 4B model unloaded Qwen4 with 100k tokens cached — ten minutes of
  prefill again. A request for another model than the loaded one is logged with the name asked and the client.
- Qwen4 snapshots are big (~24 KB a token): the service runs with `OKAY_MLX_PREFIX_GB=4` (LaunchAgent plist).

## The room for a request (2026-12-04)

- `Switching.awaitRoom` (`hold`): a request estimated at `OKAY_MLX_GATE_TOKENS` (8k, text/4) or more, arriving while
  generations run and the room short of `Memory.reserve` (OKAY_MLX_RESERVE_GB, 3 GB) for each of them
  (`Memory.roomFor`), waits — they let end; `OKAY_MLX_GATE_SECONDS` (300) and it starts anyway, logged. Why: two
  117k-token opencode streams on Qwen4-35B-oQ4e (32.8 GB in a 36 GB machine) gave 0.2–0.6 tok/s each, one gives 31;
  a request under the gate never waits (a title between an agent's steps), nor does a lone one.
- The idle thread fits memory every 30 s with nothing running: `slotsWanted` drops 64 → 32 hot experts the moment the
  room is under half the model, and grows back only after ten easy minutes (64 → 32 → 64 each quiet second was what
  kept Qwen4 paging).

## Qwen4 keeps no hot experts; a chunk yields (2026-12-04)

- `Memory.hotExperts`: hot experts exist only where mlx-scala's `ExpertCache` serves them — Qwen3.5/3.6's mixture.
  Qwen4's loader ignores `expertSlots` (`Qwen4Load` maps every expert), so `MlxBackend` loads it whole, `Loaded.hot` is
  false and `fitMemory` treats it as dense: a warning under pressure, never a reload. Before: every fit asked for
  32/64 slots, `reslot` said no, and the gateway reloaded 35.2 GB and dropped the prefix cache to change nothing
  (129 "reloaded" lines in the service's log). `Admin`'s `/admin/status` says `"hot_experts"` beside `"mixture"`.
- `MlxBackend.chunkTargetMs` (OKAY_MLX_CHUNK_MS, 400): while other requests are going a prompt's chunk shrinks to about
  400 ms of MLX work (32 .. OKAY_MLX_SHARED_CHUNK tokens, measured chunk by chunk). A 512-token chunk at 40k depth is
  1.7 s, and a session decoding beside it got exactly one step a chunk — 0.4 tok/s against 30 alone.


## The ladder, and what Qwen4 is not (2026-12-04)

- `Memory.slotsWanted` walks `ladder` (0 → 64 → 32 → 16) one step at a time: the room under `reserve`, the pressure
  up, or a last decode under `slow` (3 tok/s) walks it down at once; ten easy minutes at `fast` (20 tok/s) and room
  to spare walk it up. `fitMemory` acts on a generation's measurement once (`judgedAt`), so one slow decode does not
  walk the whole ladder down.
- A mixture whose loader maps every expert has NO hot experts to walk: `Memory.hotExperts` says which those are
  (everything but `qwen4_moe`), `MlxBackend.hot` carries it, and `fitMemory` treats such a model as dense — a warning
  under pressure, never a reload. Before, every fit asked for 32/64 slots, `reslot` said no, and the gateway reloaded
  35.2 GB and dropped the prefix cache to change nothing.
