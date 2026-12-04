# SPRINT — okay-mlx

- [x] **batch** — batched decode across requests (specs/desktop-panel.md §4). mlx-scala (in a worktree: the main
  checkout has another session's Lora edits): `Model.stepMany`, Qwen35/Qwen3 overrides, `Session` plain-mode hooks,
  `Batch`; a suite (stepMany ≈ logits per row; greedy tokens equal over 64 steps). okay-mlx: `MlxBackend` one Batch
  per model, a request starting while another runs → plain + joins. Done when: 2 and 4 concurrent requests measured
  before/after on 4B and 35B, rows in bench/history.tsv, the service reinstalled.
  OUTCOME 2026-11-15: mlx-scala 0047b40 (stepMany, Batch, BatchSuite: rows within the code's own noise — 0.6B 1.62% vs
  1.49%, 0.8B 0.99 vs 1.21, 35B 2.45 vs 2.76 —, copies identical; 35B three sessions 107 → 171 tok/s, same tokens).
  Gateway (bench/history.tsv): 4B 2 requests 80 → 123, 4 requests 73 → 162 tok/s total; 35B 101 → 117, 100 → 136.
  Before batching, concurrency was WORSE than one request (per-sequence passes interleaved). Found on the way: a
  generation whose client vanished stayed "running" for hours (no unload, no memory fitting) — fixed 93b1b02.
- [x] **batch-2** — the first request (alone: drafts/guesses) turned plain and joined when a second arrives — now 2
  requests give 123 tok/s total against 146 for one; drafting → plain is one-way (the draft layer dropped: y = a step
  over `last`). Measure n=2 again; target ≥ one request's total.
  OUTCOME 2026-11-15 (mlx-scala b610544): every session joins the batch from its start; with two alive, one
  guessing/drafting turns plain. Gateway: 4B 2 requests 191, 4 requests 251 tok/s total (one: 142); 35B 162 / 220 (one:
  145) — against 80/73 and 101/100 before batching. BatchJoinSuite: the turned session's tokens its own (0.6B 80/80;
  35B with drafts 29 then a bf16 near tie), rounds 1.71 wide.

## Done: the desktop panel (specs/desktop-panel.md)

Queue, in order (the owner, 2026-11-14: "делай всё по порядку"). Design: specs/desktop-panel.md §3.
`[~]` in progress, `[x]` done (with the commit and the outcome).

- [x] **hf-search** — find models on Hugging Face in the Models tab (spec §3.1). New `desktop/Catalog.swift`
  (search request, size from `safetensors.parameters`, arch filter), a search field + results list in
  `ModelsView.swift` above "Downloaded models"; Download reuses `InstallModel.model`. Done when: searching "Qwen3.5"
  lists mlx-community models with size, context-free, a fit badge, "downloaded" on the ones there; non-Qwen results
  are left out.
  OUTCOME 2026-11-14: Models tab → "Find on Hugging Face" (Catalog.swift, one request with config+safetensors
  expanded). HF counts quantized U32 two ways by repo (logical weights or packed words); the BF16/U32 ratio picks
  the formula — sizes exact within 0.2% (35B-A3B-4bit 20.39 vs 20.43 GB on disk; 4B both repos 3.03 GB).
- [~] **menu-bar** — `MenuBarExtra` (spec §3.2). Move `PanelModel`/`LibraryModel`/`InstallModel` to the `App`
  struct, pass them in; menu: state, model in memory, switch list, Unload, Open panel, Open OpenChamber. Done when:
  closing the window keeps the menu, switching from the menu loads the model (status shows it).
  BUILT 2026-11-14 (Hub in OkayMLX.swift owns the models, refreshes every 4 s, disk rescan every 30 s; MenuView.swift;
  menu-bar symbol: cpu down / memorychip none / memorychip.fill loaded / cpu.fill generating). NOT SEEN: the screen
  was locked (menu bar captured black; on macOS 26+ status items are drawn by the system, not in the app's window
  list). Owner to check: the icon is there, the window opens from "Panel…", switching loads.
- [x] **live-work** — running generations in `/admin/status` and on the Overview (spec §3.3). Server: `Main` sets a
  `ThreadLocal` client from `User-Agent`; `Switching.Running` keeps client, prompt tokens, tokens, start. App: a
  list under the model in memory. Done when: a curl generation shows up with its client and growing tokens.
  OUTCOME 2026-11-14: /admin/status "generations" [model, client, prompt_tokens (-1 in prefill), cached, tokens,
  millis, per_second]; client = User-Agent's first product (Admin.clientOf). Seen live: opencode 173→363 tokens
  ~117 tok/s; the Overview lists them, the hub polls every 1 s while any runs.
- [x] **chamber-closer** — OpenChamber: reload without restart if it can, default model, iPhone pairing QR (spec
  §3.4). First investigate OpenChamber 2.5.3 / opencode 2.2.5 routes (npm -g @openchamber/web sources).
  OUTCOME 2026-11-14: no restart needed — opencode 2.2.5 watches opencode.jsonc (OpenChamber's GET /api/model
  listed the 9 synced models at once). ChamberAPI (Clients.swift): POST /auth/session {password from
  ~/.config/openchamber/ui-password.txt} → cookie; GET /api/model (okay-mlx models it offers: "offers 9 of 9");
  GET/PUT /api/config/settings {defaultModel: "okay-mlx/<id>"} (picker on the Clients tab); pairing = OpenChamber's
  node + cli.js `connect-url --relay --json --port 3000` → connectUrl/expiresAt/fingerprint → QR (CIQRCodeGenerator,
  320 pt + white border: the link is ~1 kB, a dense code). /api/config/reload exists (restarts managed opencode
  only) — not needed now. Pairing checked by a harness; the QR not yet scanned by the iPhone (owner).
- [x] **chamber-env** — clean OpenChamber's LaunchAgent environment, backup, restart once (spec §3.5).
  OUTCOME 2026-11-14: 31 variables removed from ~/Library/LaunchAgents/dev.openchamber.web.plist (CLAUDECODE,
  CLAUDE_CODE_* incl. a messaging token, ROZUM_MEETING_TOKEN, GIT_EDITOR=true, AI_AGENT, GHOSTTY_*, terminal and
  XPC ones, SSH_AUTH_SOCK); kept PATH, HOME, LANG, JAVA_HOME, SDKMAN_*, HOMEBREW_*, OPENCODE_BINARY,
  OPENCHAMBER_UI_PASSWORD. Backup ~/.config/openchamber/dev.openchamber.web.plist.before-clean-20261114 (outside
  LaunchAgents). bootout+bootstrap once; HTTP 200, the process has none of them, 9 okay-mlx models offered. Cause:
  the service was installed from inside an agent session (its environment copied) — reinstalling it from an agent
  would bring them back.
- [x] **release** — rebuild + re-upload v0.1.1 server archive and app zip, move the tag (spec §3.6).
  OUTCOME 2026-11-14: v0.1.1 assets replaced (server 7d8f6bef…, app e2c8774c…, SHA256SUMS both), tag moved
  3c4bb2a → aeb546e. Gotcha: build with MLX_C_SOURCE=~/work/my/mlx-scala/native-lib/src — the cached CMake build in
  target/macos14 was made from it; the default (a fresh clone in target/macos14/src) fails "source does not match".
- [x] **events** — DONE 2026-11-23: `Events.scala` (Gauge effect, pure `diff`, the stream a program over Gauge + Clock +
  Http; `Mcp` route on `/mcp`); EventsSuite (6, virtual clock, no model); native gateway reinstalled
  (okay-mlx.before-events kept); live: an opencode 2.3 session asleep on `model.loaded` woke the second a model loaded.
  Was: (operator 2026-11-23) — the gateway as an MCP server of the draft extension `io.modelcontextprotocol/
  events` (see rozum SPRINT "MCP Events", its spike first): `/mcp` on the same port with a `status` tool and event
  types `model.loaded`, `model.unloaded`, `memory.room` (arguments `min_gb`: fires when the machine's room for MLX
  reaches it), `gpu.starved` / `gpu.freed` (a generation with no token for 3 min, and its end), `generation.done`;
  poll + push, cursor = an event counter since start (no replay across restarts: `cursor: null` after one). Who
  consumes: opencode sessions (`opencode_watch_mcp_event`: an agent waits for room instead of polling), okay-loop's
  `--wait-room` (now polls /admin/status each minute), the desktop app. Done when: an opencode session wakes on
  `memory.room`, and okay-loop's wait watches the event.

## Hot experts' limits (2026-11-24, the owner: "запиши всё в спринт и начинай")

A mixture of experts on hot experts (mlx-scala `ExpertCache`, 64 a layer: 45 tok/s against 119 whole) has two limits,
and the machine's memory a third. In order (the work is in mlx-scala; okay-mlx turns it on):

- [ ] **guesses / MTP with hot experts** (mlx-scala BACKLOG "MTP with hot experts") — the wait for the router's picks
  is per layer per pass, so a pass checking k tokens pays it once for k: the ~70 tok/s bound of a CPU-steered cache
  over k. The union of k + 1 tokens' picks wants more slots. Check: Qwen3.6-35B, 64 and 128 a layer, guesses 0 / 2 /
  4 / 6 — tok/s, hits, the same greedy tokens; okay-mlx stops turning guesses off on hot experts if it pays.
- [ ] **a prompt streamed by layer on hot experts** — now a prefill runs on the mapped file and Metal brings whole
  expert tensors in, out of order (500 new tokens on 2.7k cached: 8.5 s hot, 0.4 s whole). Instead, each layer: the
  router for all the prompt's tokens, the experts they pick passed through the slots in batches, the next batch read
  on a thread while the GPU computes — each expert read once, in order. Check: that case's seconds, the same tokens
  as the model whole.
- [ ] **one big job at a time** — the swap of 2026-11-17 was the teacher (35B) beside another session's MLX job, not
  the model: a memory lock (okay-mlx's events: `memory room ≥ min_gb`) that big jobs take and wait on. Check: two
  jobs started together, one waits, no swap growth.
- [ ] **a missing expert skipped** (an approximation, LAST and only measured) — no wait at all: a pick not in the
  slots left out and the rest's weights renormalized. Only after its quality is measured against the whole model on
  the teacher's tasks; never where exactness is the point.

## The room for a request (2026-12-04, the owner: "чтобы qwen4 оптимально работал и динамически подстраивался")

Qwen4-35B-oQ4e is 32.8 GB on a 36 GB machine: 64 hot experts a layer hold ~21 GB, and a prompt's prefill brings the
mapped experts' pages in whole (mlx-scala's `ExpertCache` doc), so a generation's peak is the whole model (35.3 GB
measured). One stream of 30–100k tokens: 31–34 tok/s, prefill 10–20 s (51 675 completions in the log). Two of them
(two opencode sessions, 117k each): room 1.6 GB, both at 0.2–0.6 tok/s, a prefill of 115k tokens 798 s.
`fitMemory` runs only when a request arrives and nothing runs, so the collapse held for hours; the model was back on
64 hot experts the first quiet second.

- [~] **a heavy request waits for the room** — `Switching.hold`: before a generation joins one running, wait while
  `room < reserve × (running + 1)` (`OKAY_MLX_RESERVE_GB` 3: a 35B's KV ~20 KB a token and a prefill's buffers), a
  request estimated under `OKAY_MLX_GATE_TOKENS` (8k, text/4) never waiting — a title must not queue behind an agent;
  `OKAY_MLX_GATE_SECONDS` (300) then it starts anyway, logged. Done when: two 117k-token requests to Qwen4 give one at
  31 tok/s and one waiting (the log says who, the room, the need), no request under the gate waits, an idle gateway
  starts at once; `MemorySuite` on the pure decision.
  OUTCOME 2026-12-04 (the branch `adaptive-memory`, a 0.8B model on port 8095, `OKAY_MLX_RESERVE_GB=100` to force the
  gate): three requests, a 10k-token one alone, a 30-char one, a second 10k one — the lone heavy one started at once
  (2.7 s), the small one ran between its steps (1.3 s), the second heavy one logged "waits for room: 12.4 GB free, 2
  generation(s) …, 300.0 GB wanted" and started when the first ended (3.6 s). Two heavy ones together: 1.8 s and 1.2 s
  serialized, the second hitting the prefix cache. MemorySuite 7 tests, the machine's own weather ones included.
  NOT YET LIVE on Qwen4 — the other session holds the model; the numbers above are the 0.8B's.
- [~] **32 hot experts, not 64, when the room is under half the model** (carried from the other session's uncommitted
  change) — and measured: 8 completions on Qwen4 at 32 hot experts give 32.7 tok/s decode on 30–100k prompts (105 at
  64: 31.7) and 6.2 s prefill (20.4) — no loss, and the collapse to 0.3 tok/s when two big prompts met is what the
  gate above prevents. The idle thread now fits memory too, so the drop happens without waiting for a request.


## Qwen4 on this machine (2026-12-04, the owner: "оптимизировать okay-mlx для qwen4")

Measured on the 36 GB M4 Max with the gateway serving Qwen4-35B-oQ4e: prefill 191 tok/s and decode 30–37 tok/s for
one session; two long ones batched at 0.3–0.4 tok/s. The model's trunk is ~20.6 GB mapped (the 12.8 GB n-gram tables
are read by rows), so it does fit — what collapses is a session decoding while another's prompt is read.

- [x] **Qwen4 keeps no hot experts, and is never reloaded for a slot count** — `Memory.hotExperts` (a mixture whose
  loader maps every expert: everything but `qwen4_moe`), `MlxBackend.hot`, `Switching.Loaded.hot`; `fitMemory` treats
  a non-hot mixture as dense — a warning under pressure, no reload. Why: `Qwen4Load` ignores `expertSlots`, so
  `reslot` always said no and every fit reloaded 35.2 GB and dropped the prefix cache to change nothing (129
  "reloaded" lines in the log). MemorySuite: hot for Qwen3.6's mixture, not for Qwen4's. `/admin/status`:
  `"hot_experts"` beside `"mixture"`.
- [x] **A chunk yields** — `MlxBackend.chunkTargetMs` (OKAY_MLX_CHUNK_MS, 400): while others are going a prompt's chunk
  is sized to ~400 ms of MLX work (32 .. OKAY_MLX_SHARED_CHUNK tokens, from the chunk just measured). Why: a 512-token
  chunk at 40k depth is 1.7 s and a session decoding beside it got exactly one step a chunk — 0.4 tok/s against 30
  alone. bench/fairness.sh measures A's pieces while B is read.

OUTCOME (2026-12-04, installed 22:14, branch `optimal` = master 451912f + the hot-experts ladder and the
one-heavy-at-a-time queue from the other session's uncommitted work + the two above):

- Qwen4 loads with `hot_experts: false, expert_slots: 0` and the log says so (`loaded: MLX holds 21.1 GB (0 hot
  experts a layer)`). No `reloaded` line since — 129 of them before, each a 35.2 GB reload and the prefix cache lost.
- Live agent traffic through the gateway is healthy: `72287 in (71926 cached), prefill 2786 ms; 229 out, 24.3 tok/s`
  and `73421 in (72392 cached), prefill 8030 ms; 451 out, 25.5 tok/s` — the cache holds, the chunk change costs
  nothing on a prompt that is already there.
- Fairness, measured (`bench/fairness.sh 8090 Qwen4 20000`): session A decoded 192 tokens through B's prefill with a
  largest gap of **123 ms**; B's first token after 74 s. Before: A got exactly one step per 1.7 s chunk (0.4 tok/s).
- The ladder (0/64/32/16, walked by the room, the pressure and the last decode's tok/s) is in and tested, and for
  Qwen4 it is inert on purpose — there are no hot experts to walk. It serves Qwen3.5/3.6.
- What is NOT fixed, and is not in okay-mlx: a 35.2 GB model on a 36 GB machine still pages. mlx-scala's `Qwen4Load`
  maps every expert and has no `ExpertCache` (Qwen35 has one), so the 12.8 GB of n-gram tables and the experts are
  read through the file map at every step. That is a mlx-scala change (`feature/qwen4`), owned by another session.
