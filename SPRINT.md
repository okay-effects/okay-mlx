# SPRINT — okay-mlx

## Now: code-aware abilities slice (opened 2026-12-28)

- [x] **`code_tests` asked again in the index's own names** (DONE 2026-12-28; the first one, the same day, is replaced).
  The first turned symdex's names into dotted ones and lost those of objects, and symdex's errors were told as "no
  tests": 17 files of 36 lacked tests, 11 of them were said to have none (`Settings.scala`: 11 suites). Now 0 of 37
  differ from the index. No cache (it gave the old answer after an edit), the root is asked for (the gateway runs in `/`),
  what cannot be found out is "NOT FOUND OUT".
- [x] **`code_check`: an edit compiled, the tests that reach it chosen and run** (`CodeCheck`, `CodeHost`; DONE
  2026-12-28, not installed). Tried on real edits of `Origin.scala`: a remark, a type error, a foreign page let in, a
  new file with no test, words only: each told as it is, 1 to 4 s with sbt's server up.
- [ ] Installed, and a person's `~/.okay-mlx/checks.json` for the first project.
- [x] DROPPED by the numbers 2027-01-02: one symdex kept open between the questions of `code_ask`. Opened anew, a question
  takes about 1 s here and 2 to 4 s on okay-weft; kept, it takes 0.1 to 0.3 s and holds 0.4 to 1.2 GB for each checkout,
  beside a model whose limit is memory. An agent asks a few goals in minutes: seconds are not worth a gigabyte.
- [x] MEASURED 2026-12-28/29: real mends out of okay-weft's history, 59 tasks, Qwen4, judged by the commits' own tests:
  17 right at the first "done", 31 after `code_check` sent the faults back; no wrong one was called passed.
- [x] MEASURED 2027-01-02: does `code_ask` help Qwen4 (grep and read, with it and without; 14 questions, one run each;
  two are left out, their right answers could not be shown apart from the index). Which tests reach X: 3 of 3 with it,
  1 of 3 without. Who calls X, who implements it: 5 of 7 with, 6 of 7 without: a text search does for these. Few
  questions: a direction and no proof. The first run had shown nothing: `calls(_, X)` was answered by a bare yes.
- [x] **A test that comes to the code through a library was not seen** by `tests_for`, and so neither by `code_tests` nor
  `code_check`: MlxBackendSuite runs `Llm.on(backend)`, okay-llm calls `MlxBackend.start`, which calls `JsonSchema.of`.
  DONE 2027-01-02 in symdex (0.7.1 republished, relation `handed`): who uses a class may reach its methods that override
  a library's. Here 4.3 suites a method, before 3.4; 105 methods of 816 no test reaches, before 147.
- [ ] After a refactoring: is the new code the same as the old (symdex's `equivalent`, not released).
- [x] Tests that load a model and are refused for want of memory are told as NOT CHECKED, not as failed (DONE
  2027-01-02, by Qwen4 through okay-loop in one attempt, 7.5 min; a dot in a test's name was mended after it).

## Now: agents on one gateway (opened 2026-12-22, the owner: "запиши всё в спринт ... и начинай")

Seen: an opencode agent waited ~50 min for its first token behind a benchmark's identical prompts computed again and
again (specs/agents-on-the-gateway.md, numbers from serve.log). In order:

- [x] **Waiting and work apart** (DONE 2026-12-22: mlx-scala 0.1.0 republished from 1fcad35, okay-llm 0.1.0 from
  f681d1d; seen on a crowded request, bench/classes.sh: "[classes-batch] 5743 in (13 cached), prefill 65524 ms
  (work 15773 ms)"; GatewaySuite covers it): mlx-scala `Timing.prefillWorkNanos` beside time to
  first token; the gateway log and /admin/status show both. Done when: the live log reads "first token X s (prefill Y s of work)" and a suite covers it.
- [x] **Who asked, in the log** (LIVE 2026-12-22, stable 470b87b: "[Info] [flightcheck] 25 in, ..."): a generation's line names its client. Done when: the live log reads "[opencode] ...".
  (Checked first: shared work is already computed once — twins b69964d, adoption at marks 2fcc4dc; the 4476-token
  requests were DIFFERENT prompts, `(13 cached)` = the chat header. In-flight dedupe stays in BACKLOG, no evidence.)
- [x] **Interactive before batch** (DONE 2026-12-22, stable 20261222-174643-c9bb587: the room gate by class
  0e4be4b, ControlSuite; the class REACHES the bulk lane only since c9bb587 — BUGS batch-class-lost: it was read on
  the MLX thread, every request was interactive. `bench/classes.sh` on Qwen4: a 2829-token interactive prompt's first
  token alone 17.1 s, behind 4 batch prompts of 5743 tokens 10.6 s (ratio 0.61; its work 4.8 s), the batch ones done
  after 28–66 s): THE CAUSE found in `OnThread`: the bulk lane took the shortest prompt first, so opencode's 17k
  prompt lost every turn to the batch's 4476-token chunks — starved. Now: interactive before batch, and a prompt read
  longer than `OKAY_MLX_BULK_AGE_SECONDS` (60) goes by arrival. Request classes (`X-Okay-Class: batch`,
  `OKAY_MLX_BATCH_CLIENTS`); interactive bulk first, batch never holds the room gate against interactive. Done when: fairness.sh, a batch queue of 4 + one
  interactive request: its first token within 2× unloaded. (Overlaps BACKLOG qwen4-shortest; this is its first slice.)
- [x] **Agent system prompts warm** (LIVE 2026-12-22, stable fb06fbb+: a new directory's `opencode run` took
  `13069 in (12799 cached)`, its prompt ready in 36 s against 327-538 s, the whole run 45 s against 5-7 min). The
  shared head's mark is the FIRST (written to disk at once): in memory it was evicted before the next session (the
  2 GB KV budget shared by the gateways holds three or four 13k Qwen4 states); heads kept in ~/.okay-mlx/heads/<model>.bin
  across restarts. Found by
  capturing two `opencode run` first requests (a recording proxy): in ONE directory on one day the system prompt and
  the 12 tools are byte-identical (cached at the system mark already); opencode writes the DATE and the WORKING
  DIRECTORY at char 39024 of its 39752-char system message, before the tools — so another directory or day shares only
  ~9k tokens, and no mark is there (a linear layer cannot be cut back). Now the gateway keeps each client's recent
  heads and marks where a new prompt parts from them (backed off to its line's start). Done when: three
  `opencode run`s in three new directories — the third reads only the part after the shared head.
- [x] **A session's next turn reuses only the system part** (DONE 2026-12-22, mlx-scala c2ac52b, stable
  20261222-165844-4000741): the prompts were fine (recorded through a proxy: each turn extends the one before); the
  agent's OWN TOOL pushed the conversation out — `loop_solve` calls the same gateway with ~4k-token prompts (client
  `?`), the 1 GB of prefixes in memory kept theirs, opencode's went, only the system mark (durable at once) was left.
  mlx-scala's `PrefixCache` now writes a snapshot the budget pushes out to the disk store (`spill`, its KV blocks once
  each). The same session after the loop's three calls: `14122 in (13985 cached)`, prefill 4.5 s (was `(13019 cached)`,
  53 s).

## Now: self-learning (opened 2026-12-09, the owner: "lets plan it, start with the smallest")

Neurosymbolic self-learning: the agent extracts lessons from its own work, okay-mlx stores and serves them. Stages:

- [x] **lessons store** — `~/.config/okay-mlx/lessons.json` (the shape of `models.json`): `{lessons: [{id, scope, rule,
  signals, source, added, hits, helpful, confidence}]}`. `Lessons.scala`: read/write, add (dedupe by rule text), remove.
  Admin routes: `GET /admin/lessons`, `POST /admin/lessons {"add"|"remove", ...}` — by the style of the existing ones.
  MCP tool `lessons.list` on `/mcp` (Events.scala) so an agent gets them without asking. A suite (no model). Done when:
  a lesson added through the API shows up in a new session's context, hits/helpful count up when the agent confirms.
  OUTCOME 2026-12-09: Lessons.scala (read/write/add/remove/confirm), Admin routes (GET/POST /admin/lessons), MCP tool
  `lessons` in Events.scala. LessonsSuite 7/7, EventsSuite 7/7 (14 tests green). File: ~/.config/okay-mlx/lessons.json.
- [x] **`/learn` skill** (in `~/.claude/skills/learn/`, not here): reads the session history, finds signals WITHOUT a
  model (user corrections after an answer, tool_result errors, the same file edited N times, git undos, success after a
  failure chain), cuts those spots, ONE LLM call names the lessons, shows them, after approval sends `POST
  /admin/lessons`. Ranking by signal strength and repeats, not by a model (a model ranks later, stage 3).
  OUTCOME 2026-12-09: skill created at ~/.claude/skills/learn/SKILL.md. Tested end-to-end on the running gateway.
- [~] **automatic extraction** (stage 3): periodic analysis of session logs — embeddings or an LLM pass over shortlists;
  dedupe, confidence up on confirmations, down when the user corrects again; stale lessons to review.
  STARTED 2026-12-09: scripts/analyze-session.sh — analyzes a session's history, extracts signals without LLM, makes ONE
  LLM call, proposes lessons, saves to the store. Tested with scripts/test-session.json. Next: integrate with session
  logs, add dedupe, confidence updates, stale lesson review.
  DONE 2026-12-09: scripts/learn.sc (scala-cli) reads the session from opencode's DB, extracts tool errors and text
  parts, prints a shortlist; the agent names lessons from it and saves via MCP. Dedupe in Lessons.add (same rule text
  updates, not duplicates). Stale: GET /admin/lessons/stale (confidence < 0.3). MCP tools verified from a session
  (lessons_add/confirm/remove). Full cycle tested: learn.sc → shortlist → lesson L3 saved. Skill updated to use
  learn.sc + MCP. Committed 7c95357, 5b7f79c.
  OUTCOME 2026-12-09: four lessons in the store from real sessions — L1 (AGENTS.md), L2 (MCP over curl), L3 (edit
  oldString), L4 (write FileSystem errors, from ses_0a08365eeffe: 3 repeated write errors). The loop is exercised:
  learn.sc → shortlist → lessons_add via MCP → lessons_confirm when applied.
  IMPROVED 2026-12-09: learn.sc now detects all five signals (tool errors, repeated edits ≥3x, undos via git
  checkout/restore/reset, successes, user messages) — tested on ses_0a0feac (lib.rs edited 5x → L5) and
  ses_e5ebbeee (git undo). Committed f8187cf, 2f4db68.
- [x] **closed loop** (stage 4): lessons affect work — formatting lessons to the decode port (BACKLOG's grammar masks),
  often-corrected code as few-shot examples in the prompt.
  STARTED 2026-12-09: the loop is closed at the store level — a lesson added, applied, confirmed (helpful) → its
  confidence rises; a lesson that keeps not helping goes stale (confidence < 0.3) for review. LessonsSuite 11/11
  (the full cycle tested). The skill says: confirm a lesson when it works. The deeper loop (lessons changing the
  prompt itself: grammar masks, few-shot) is the BACKLOG's decode port — when it asks.

- [x] **told and measured** (2026-12-28): `lessons.md` for opencode's `instructions`, approved by a person in a terminal;
  `web_search` and `propose_lesson` among a model's own tools; `learn.sc` on the records written now, `--compose`,
  `--measure`. Next: after two weeks read `--measure`; the same sheet for Claude Code, if wanted.

## Now: decode port for lessons (opened 2026-12-11, the owner: "decode port / grammar masks")

Lessons affect generation: a lesson becomes a constraint on the model's output (mask forbidden tokens). mlx-scala
already has the infrastructure (`Port` trait, `masked` logits); what is missing is a `Port` implementation from
lessons and the wiring in okay-mlx. Spec: `specs/decode-port-lessons.md`. Stages, smallest first:

- [x] **D1 — LessonPort class** (no wiring yet): `LessonPort` in okay-mlx, takes constraints (ForbiddenTokens),
  `allowed` returns the tokens not forbidden. `Vocab` trait abstracts the tokenizer for testing. Done when: a suite
  (no model) covers the port's logic.
  OUTCOME 2026-12-11: LessonPortSuite 8/8. Committed bf1e5c4.
- [x] **D2 — constraints field in lessons**: `Lesson` gains a `constraints: Vector[LessonConstraint]` field;
  `lessons_add` accepts a `constraints` field (JSON). Backward compatible. Done when: a suite covers adding a lesson
  with constraints, reading it back.
  OUTCOME 2026-12-12: `constraints: Vector[Json]` on `Lesson`, `LessonConstraint.of` parses `forbidden_text`/
  `forbidden_tokens`; backward-compatible read (old lessons = empty). LessonsSuite 26/26, EventsSuite 9/9.
  Committed cb73cfe (Lessons), f01d148 (routes/MCP).
- [x] **D3 — wiring in Mlx.scala**: when a request arrives, read `Lessons.applicable`, build constraints, create
  `LessonPort`, pass to `Session`. Done when: a live test on Qwen4 shows the constraint works.
  OUTCOME 2026-12-12: `Mlx.startWith` builds `Ports.both` from `Lessons.decodeConstraints(vocab)` per request
  (`Settings.lessonConstraints`, `OKAY_MLX_LESSON_CONSTRAINTS`, on). Committed 1711ff0.
- [x] **D4 — measurement and refinement**: measure effect, refine if needed, document the workflow.
  OUTCOME 2026-12-14: the refinement done - `forbidden_text` is the whole token sequence and `forbidden_sequence
  {tokens}` the explicit form; `LessonPort` keeps the last tokens and blocks only the one completing a sequence, so a
  word spelled in pieces ("Ban"+"ana") is stopped (the first-token mask was not). LessonPortSuite 12/12,
  LessonsSuite, EventsSuite green.
- [x] **D5 — automatic constraint extraction** (opened 2026-12-15): extraction proposes, the owner approves.
  `scripts/learn.sc` scans user messages for corrections (EN+RU patterns), each becomes a `forbidden_text`
  proposal template; `lessons_propose` stores `Proposed` (hits 0, never applied); `lessons_approve` → `Active`
  (constraint live on the next request), `lessons_reject` → `Retired`. Nothing saved without the owner. Done when:
  a suite covers propose/approve/reject and a live gateway serves the cycle.
  OUTCOME 2026-12-15: LessonsSuite 34/34 (8 new D5 tests), EventsSuite 9/9. Routes + MCP tools added. learn.sc
  rewritten (user-only query, correction regex, sentence extraction, no `--auto`). Verified on real sessions.

## Now: lesson revision (opened 2026-12-10, the owner: "lessons must be revisable by results too")

A lesson must not be frozen: it is refined, replaced, retired by its results. Spec: `specs/lesson-revision.md`.
Lifecycle (`Proposed`/`Active`/`NeedsReview`/`Superseded`/`Retired`) + revision events; only `Active` is applied.
This is the layer the decode port's constraints hang off (a retired lesson never masks tokens). Stages, smallest first:

- [x] **R1 — lifecycle in the store** (no routes yet): `LessonStatus`, `status`/`events`/`replacedBy` fields with
  backward-compatible read (old lessons = `Active`, empty events); `confirm` appends a `Helpful`/`Harmful` event;
  `stale` also returns `NeedsReview`. Done when: a suite (no model) covers read-old-file, add, confirm-with-event,
  stale-includes-needs-review.
  OUTCOME 2026-12-10: LessonsSuite 15/15 (4 new lifecycle tests). Committed 2330256.
- [x] **R2 — revision verbs in the store**: `refine`, `replace`, `retire`, `merge`, `review()`, `applicable`. Done when:
  a suite covers each verb and "only Active is applied".
  OUTCOME 2026-12-10: LessonsSuite 22/22 (7 new revision tests). Committed d923197.
- [x] **R3 — routes and MCP tools**: `GET /admin/lessons/review`; `refine|replace|retire|merge` actions on
  `POST /admin/lessons`; MCP `lessons_review|refine|replace|retire|merge`. Done when: the running gateway answers a
  `lessons_replace` over MCP and the file shows the superseded lesson.
  OUTCOME 2026-12-10: Admin routes + 5 MCP tools. LessonsSuite 22/22, EventsSuite 9/9. Committed c8db2c5.
- [x] **R4 — skill and learn.sc awareness**: `/learn` checks `lessons_review` and proposes revisions; `learn.sc`
  prints a review section; the approval flow covers revisions. Done when: a real session with a misfired lesson
  produces a revision proposal, and after approval the store shows the refined/replaced lesson.
  OUTCOME 2026-12-10: skill updated (section 5.5: revise, review); learn.sc Step 5 checks the store and flags lessons
  needing revision (tested: L2 flagged). Committed 3e8dee5.

## Now: ideas from LookAtMyQuant (opened 2026-12-10, the owner: "implement it all, in okay-mlx AND okay-weft, then measure")

Source: the Qwen4-35B-A3B-LookAtMyQuant cards (MIT code, weights' licence unstated; their runtime is Python, NOT run
here). Their claim: 3.5 GB peak RAM with the hot set in memory and cold experts read from flash; 141 MB a token cold
read (ours ~350 MB: ~70 misses x 5 MB). Order: the cheap lever first, then the quantization, then the evaluation.

- [x] **router leant on the hot cache** (code DONE 2026-12-10, NOT MEASURED): mlx-scala `Qwen4.favourLive` (f38e7cb,
  6f69f6b, branch feature/qwen4), weft `Expr.Resident` + `WEFT_EXPERT_FAVOUR` (2d4f180), okay-mlx `expert_favour` /
  `OKAY_MLX_EXPERT_FAVOUR` (2dce3be). Picks from gates x (1 + alpha) for the experts in a slot now, the mixture weights
  the model's own. Measure on a quiet machine (swap < 2 GB, no foreign big JVM): `qwen4Prune 36 12 100` once (counts;
  keep QWEN4_COUNTS in okay-desk-private), `qwen4Favour 12 100 32` (static proxy), `qwen4Lean 12 100 32` (the REAL cache:
  hit rate, agreement, mean log-prob, tok/s per alpha 0, .1, .2, .4, .8). Done when: a table in history.tsv; ship an
  alpha as the default only if the hit rate rises >= 8 points and agreement falls <= 2 points, else keep it off.
- [ ] **KL against the reference** as the one quality gate (their method): mean KL of the candidate's next-token
  distribution to the unleant, unpruned 4-bit model on long traces; `qwen4Lean` prints agree and log-prob now.
- [~] **bits by sensitivity** for cold experts (their `measure` + knapsack `allocate`): per expert group the KL when only
  it is squeezed to 2/3 bits, a knapsack under a byte budget picks the code per group; MLX affine quant, our format.
  Target: a miss reads less (350 MB -> ~150 MB a token), the whole model 22.4 -> ~16-19 GB.
  CODE DONE 2026-12-10/11 (mlx-scala, branch feature/qwen4): `Squeeze` (host quantizer, `allocate` knapsack = brute
  force in its suite, c7efb0b); `Qwen4.squeezeExperts(layer, bits)` in memory; `qwen4Sensitivity held tokens bits` (KL
  per layer, resumable TSV in okay-desk-private/qwen4/sensitivity-<bits>.tsv); `qwen4Squeezed tsv saveGB bits out` (the
  knapsack, then `Requant.experts`: a model directory with the chosen layers' experts at 2/4/8 bits, config
  `quantization` overrides, untouched shards hard-linked; RequantSuite) (73ed00c, 24d2c1c). The loader and the hot
  cache already follow per-module widths (oQ4e itself is mixed; a slot's size is its layer's). NOT RUN: the sensitivity
  needs a quiet machine (~40 layers x one teacher-forced pass each). Then: write the 2-bit-where-cheap model, run
  `qwen4Lean` and a bench on it, compare KL to the 4-bit. Widths 3, 5, 6 pack differently — not written. The source is
  our 4-bit oQ4e, not bf16: a squeeze from 4 bits compounds the error — read the numbers as an upper bound.
- [x] **PLE/n-gram table** (DONE 2026-12-11, NOT MEASURED): rows read with F_NOCACHE (`okm_open_fd_nocache`,
  `okm_pread`; libokm rebuilt aside and renamed in; mlx-scala 9af5c85, `Rows`; weft fe48f8d `TableTier.reader` set by
  `Open`) and a cache of hot dequantized rows (`MLX_SCALA_PLE_ROWS` a layer, default 8192; `WEFT_PLE_ROWS` total, default
  65536; 0 off; `MLX_SCALA_PLE_NOCACHE=0` back to the page cache). Measure under load: tokens/s of a long decode and the
  cache's hit rate (`RowCache.hits/misses`) before turning anything else.
- [x] **shipping chain** (DONE 2026-12-11): `POST /admin/favour {"favour":0.2}`, `expert_favour` in `/admin/status` and
  metric `okay_mlx_expert_favour` (Qwen4 only; others answer "not Qwen4"); mlx-scala 0.1.0 and weft 0.1.0 republished
  on Pages (tags moved, native asset re-uploaded); okay-mlx built against the releases (`channels.sh build`), NEXT 8091
  = 20261210-234021-93ff9c2, healthy; stable 8090 untouched (promote only on the owner's word). Native test link
  was broken by `EventsSuite` using java.time (fixed, ee40e8d); `appNative` tests pass, weft `appNative` relinked
  2026-12-11. The measurements above wait for swap < 2 GB
  (`mlx-scala/scripts/lean-ab.sh` refuses otherwise; retried, swap 11 GB at 2026-12-11).
- [ ] **Not now**: their runtime as a weft child (Python, unpinned git main, a binary .ptx in the package: read first,
  isolated environment); their 52 MB drafter (we have the MTP head; measure after the above).

## Now: speed and memory (opened 2026-12-09, the owner: "write it all into the sprint and the backlog, and start")

Where it stands (Qwen4-35B-A3B oQ4e, 36 GB Mac): whole 45 tok/s plain, 54 with one MTP draft, 138 when the answer copies
the context; hot experts 20-25 (37 copying); prefill 700-1000 tok/s; KV 24 KB a token live, ~12 KB in a snapshot. The
reasons for each item are in BACKLOG "Speed and memory ideas, thought through". In order; each: a measurement before and
after (bench/history.tsv), its test, commit + push, the service reinstalled with `scripts/update.sh`.

- [x] **seed-hot** (MEASURED 2026-12-09, NOT SHIPPED: the first 60 tokens of another text on 32 hot, hit rate empty 82.1% vs seeded from another text's profile 82.4% — LRU fills in a few tokens and the popular experts do not carry over between texts; steady state is only 78% at 32 slots: ~1.8 of 8 picks a layer miss, ~70 expert reads a token — that, not the first minutes, is the cost; see next item) — was: — the hot set starts from a profile: per-layer expert pick counts of past generations saved per model
  (`~/.cache/okay-mlx/experts/<model>.json`, written on persist/unload, merged by decay), a load or `reslot` fills the
  slots with the most used before the first token. Done when: the first request after a load on 32 hot is not slower than
  the tenth (today: cold misses), a hit-rate table before/after, a suite on the profile's merge and the seeding.
- [x] **hot-policy** (MEASURED 2026-12-09, NOTHING TO BUILD: on a recorded trace LRU 67.2%, LFU 66.6%, LRU + top-8 pinned 67.8%, slots moved between layers 67.3%; Belady, the offline ceiling, 80.2%; 2x the slots 81.9% — the policy is not the lever, routing entropy is, so only more slots, a cheaper miss, or fewer experts (prune-experts) move it; bench/expert-policy.scala, MLX_SCALA_EXPERT_TRACE) — was: — the hot set's hit rate (78% at 32 slots, LRU; every miss is a ~5 MB read, ~70 a token): simulate on a recorded pick trace (LRU, LFU, LRU with the globally popular pinned, slots by layer by miss rate, Belady as the ceiling), then build the winner in ExpertCache. Done when: a table of policies on real traces in history.tsv and the best one live with a higher hit rate and tok/s at the same memory, else the ceiling says LRU is enough.
- [ ] **hot-no-roundtrip** — hot-expert decode without the CPU read of the picks (the 2x gap to whole): a GPU-side slot
  table and a gather kernel in okm with a miss path (misses on the mapped full tensors, slots filled off the critical
  path). Done when: 32 hot decodes within 20% of whole at the same memory, logits equal to the CPU-mapped path.
- [ ] **prune-experts** (SET ASIDE 2026-12-09 by the owner, "later". Ready: mlx-scala has `Qwen4.routingCounts`, `Qwen4.prune`, the `qwen4Prune` check (counts routing over our Scala files, drops the rarest fraction a layer, judges a held-out set by teacher-forced agreement and log-prob); counting 36 files gave 20M picks, the top 25% of experts take 72%; a full run is ~40+ min, counts cached in QWEN4_COUNTS) — experts the work never uses cut: routing counts over agent traces (Scala code, tool calls),
  the rarest 20-25% a layer masked in the router, 22 GB -> ~17 GB; a `local/` derivative. Done when: okay-eval on the real
  tasks shows no loss beyond noise, the whole model fits beside a browser and a 9B guest; else recorded as not worth it.
- [x] **prefill-curve** — prefill 700-1000 tok/s, 16k = 23 s, 32k = 44 s: the chunk above 8k context, the indexer mask built
  once a chunk. Done when: a curve (2k..64k) before/after in history.tsv, +20% or the reason it cannot.
  CLOSED 2026-12-09, measured (qwen4PrefillProfile): the time is spread over every stage (hypers, linear, MoE, indexer)
  with no single hotspot above ~25%, so no cheap +20%; a gain needs the MoE and hyper kernels fused, a separate project.
- [x] **batch-qwen4** — concurrent agents decode as one batch on Qwen4 (hyper-connections, PLE, indexer state per
  sequence). Done when: two simultaneous 300-token generations take less than 1.5x one, outputs equal to separate runs.
  DONE 2026-12-09: `Qwen4.stepMany` (hyper-connections, back-writes, MoE, lm_head batched; PLE, attention, linear per row).
  Two 300-token requests through the gateway: 11 s together vs 10 s alone. Outputs agree with separate runs in picks;
  logits differ ~2.5 (bf16 + MoE routing), so greedy text diverges after 20-35 tokens, deterministically.
- [x] **live-kv8** — the live KV cache 8-bit (the snapshot is already): only if memory at long contexts is the limit;
  needs attention over quantized K/V. Done when: 100k tokens hold 1.2 GB less with decode not slower at 32k, else dropped.
  DROPPED 2026-12-09 by the numbers: only 10 of 40 layers keep a KV cache; the snapshot measured 163 -> 94 MB at 6.7k
  tokens (0.58), so 100k tokens save ~1.0 GB of ~2.4 GB, under the 1.2 GB bar, and it needs quantized attention kernels.
- [x] **tree-drafts** — the MTP head's top-2 at the first place, both checked in one pass (tree mask): acceptance 84% -> ~92%
  at one draft. Low priority; done when it beats one draft at equal pass cost, else dropped.
  DROPPED 2026-12-09 by the estimate: the 30 linear layers cannot branch their recurrent state, so two candidates cost a
  2-row pass on copied states (~1.1x); acceptance 84 -> 92% lifts tokens a round 1.84 -> ~1.92 (+4%), under the cost.

## Now: Qwen4 reliable and managed (opened 2026-12-08, the owner: "write it into the sprint and do it")

Context: Qwen4-35B-A3B on a 36 GB Mac stopped answering in OpenChamber (a reload per memory fit dropped the prefix cache,
100k-token cold prefills, retries queued behind ghosts). Landed 2026-12-08: cache to disk before close and in pauses
(mlx-scala d182524), per-session dedupe of stale requests, checkpoints every 16k tokens of a prefill, `/admin/cancel|slots|
prefixes`, prefill progress and `prefix_cache` in `/admin/status`, light requests stay on the loaded model, keep-alive
for streams + client-gone cancel (4ff6869), hot experts and in-place reslot for Qwen4 (mlx-scala; whole 38 tok/s 17 GB,
64 hot 25.6 tok/s 7 GB, 32 hot 24 tok/s 4.5 GB). Details: AGENTS.md "Qwen4 managed", "Keep-alive and Qwen4's hot experts".
In order; each: its own test or measurement, then commit + push, the service reinstalled with `scripts/update.sh`.

- [x] **q4-resident** — the load and ladder rules size Qwen4 by its files (35.2 GB) but its resident set is ~17 GB (the 12.8 GB
  n-gram table stays on disk, rows read by range). `Memory.bytes(dir)` for the ladder should be the resident bytes
  (files minus `Qwen4Names.tables`), so a machine with room goes back to WHOLE (38 tok/s) by itself after ten easy
  minutes, and `tooHot` stops counting mapped-file bytes as held. Done when: unit tests on the numbers, and a live run
  that goes 32 → 0 with room and 0 → 32 when a balloon process takes the room, with no request failing and the prefix
  cache hit after each change.
  OUTCOME 2026-12-08: `Memory.bytes` = files − Qwen4's n-gram tables (`Qwen4Load.tableBytes`, from the headers: 35.2 → 22.4 GB);
  the service loads Qwen4 WHOLE when the room is there. Live, with a 15 GB balloon (urandom, perl): whole → 32 hot in 0.2 s at
  pressure 2, cache hit 16384 of 17414 after; balloon gone → 64 after one quiet minute (`OKAY_MLX_QUIET_SECONDS`, 600 by
  default) → whole in 0.1 s; found and fixed: a middling decode (7 tok/s, squeezed) was never "judged" and blocked growth; the
  64 → whole test now asks for the rest of the model (3/4) plus a reservation, not the whole model beside the hot set.
- [x] **q4-readahead** — read ahead for Qwen4's hot experts as Qwen3.5's (the next layer's router on this layer's input
  guesses the picks, misses read on a daemon thread while the GPU computes; `ExpertCache.prefetch`). Hot decode is
  24 tok/s at 32 slots against 38 whole: the misses and the CPU round trip per layer are the gap. Done when: greedy
  answer unchanged (Qwen4HotSuite), tok/s at 32 and 64 slots before/after in bench/history.tsv.
  OUTCOME 2026-12-08: built (the next layer's router on this layer's moe input, `MLX_SCALA_READ_AHEAD=0` off), answer unchanged
  (Qwen4HotSuite), but only +3–5% (32 hot 21.2 → 22.3 tok/s; 96 hot 21.5 → 22.0): the bound is the CPU round trip for the
  picks (40 a token), not the misses. The real gain is a sync-free path — BACKLOG "sync-free hot experts".
- [x] **q4-mtp-hot** (MEASURED 2026-12-08: on hot experts 1 draft gives 1.08x at 32 slots, 1.09x at 64, 2 drafts 1.00x — within noise, the per-step CPU round trip dominates; drafts stay off on hot experts, OKAY_MLX_HOT_DRAFTS off; whole-model result below) (the MTP head itself DONE 2026-12-08, mlx-scala 40d99a7: Qwen4 whole 45 -> 54 tok/s at 1 draft; 2: 47, 3: 38 — `drafts` 1 in models.json; what is left is the same on hot experts, OKAY_MLX_HOT_DRAFTS=1, not measured) — MTP drafts with hot experts. Today drafts and guesses are off whenever slots > 0 ("a pass of seven
  tokens wants up to 56 experts a layer"). But Qwen4's moe already falls back to the mapped full tensors when a pass picks
  more distinct experts than slots, so drafting may work at the price of those fallbacks: measure acceptance and tok/s
  with 3 drafts at 64 and 128 slots (and with the union of the draft pass's picks read into the slots first). Done when:
  a table whole / hot-no-drafts / hot+drafts in bench/history.tsv, and the setting per model that wins (Settings.drafts).
  (superseded: the head is now read; was) FINDING 2026-12-08: there was NO Qwen4 MTP head in mlx-scala (the mtp.* tensors are in the checkpoint, nothing reads them):
  `drafts: 3` in models.json does nothing for Qwen4, only the prompt-lookup guesses exist, and those were off on hot experts.
  `OKAY_MLX_HOT_DRAFTS=1` (default off) now lets guesses/drafts run on hot experts. A 5-configuration run (whole, hot 32, hot 96,
  with and without) gave the same 19–25 tok/s everywhere at temperature 0 on a busy machine (swap 2 GB): inconclusive — the
  harness shows no gain from guesses on prose or on a rewrite prompt. Next: (a) the MTP head for Qwen4 in mlx-scala (its own
  step: hyper-connection layer + head, checked against mlx_vlm), (b) re-measure guesses on a quiet machine with code-edit
  prompts where lookups hit.
- [x] **q4-kv8** (DONE 2026-12-08, mlx-scala 40d99a7+: DIFFERENT DESIGN — snapshots only, the live cache stays dense: a snapshot quantizes K/V to 8 bits (group 64), restore dequantizes; no attention-over-quantized kernel, no speed risk. Snapshot 163 -> 94 MB at 6.7k tokens (0.58; KV alone 0.53); logits max |Δ| 1.4 of ~25, same top token, greedy equal to dense for 22 of 80 tokens (near-ties, as MTP); disk format: `kvbits` meta + kq/ks/kb tensors, old files still read; MLX_SCALA_KV_SNAP_BITS=0 turns it off; requantizing does not drift) — original plan: — 8-bit KV for Qwen4's full-attention layers (24 KB a token: a 100k snapshot is 2.4 GB, in memory and on
  disk; 8 bits halve it). Needs attention over quantized K/V (okm kernel or MLX quantized matmul), the sparse indexer
  unchanged, the snapshot format versioned ("prefix 2"; old files ignored). Done when: logits within the bf16 noise
  of the dense run on the Qwen4 reference prompts, decode and prefill speed not worse at 32k, snapshot bytes halved.
  (okay-mlx BACKLOG's earlier sizing — "not now" for the 35B — was for Qwen3.6 whose KV is 20 KB in one layer of four;
  Qwen4's disk store and persist-before-close make the bytes matter now.)
- [x] **metrics** — `/admin/metrics` (Prometheus text) and `/admin/status` history: decode and prefill speed per
  generation (a ring of the last 50), prefix cache hits/misses/bytes (memory, disk), checkpoints written/resumed, persists
  (count, seconds), ladder moves and reloads (with the reason), requests waited/dropped/cancelled/keep-alives sent,
  memory room and pressure sampled every 30 s (the idle thread has it), swap used. Events: `slots.changed`,
  `prefix.persisted`, `generation.cancelled` on `/mcp`. Done when: a curl shows them moving over a scripted run and
  Events carry the new kinds.
  OUTCOME 2026-12-08: `Metrics` (counters + a ring of 50 generations): GET /admin/metrics (Prometheus text: requests, prompt/cached/output
  tokens, slot moves, reloads, persists, waits, gate timeouts, drops, cancels, keep-alives, light stays; gauges: model loaded,
  slots, running, waiting, MLX active, room, pressure, prefix bytes memory/disk) and `recent` (20 of them) in /admin/status.
  NOT done: Events kinds on /mcp (slots.changed, prefix.persisted, generation.cancelled) and the memory/swap sampling every
  30 s — left in BACKLOG.
- [~] **panel-qwen4** (INSTALLED 2026-12-09 in ~/Applications/okay-mlx.app, old one kept as okay-mlx.app.old; running; not looked at by a person or a screenshot yet) — the desktop panel (desktop/): prefill progress bar per generation, ladder state (slots, why),
  prefix cache sizes, buttons Cancel all / Slots (0, 16, 32, 64) / Persist cache / Clear memory cache, over the new
  routes; the menu-bar item shows "prefill 43%". Done when: seen live on the Mac (screenshot).
  Built and committed (4a36384, ru/uk/en strings); NOT yet installed or seen live.
- [x] **tests-gateway** — unit tests with no model for what landed without them: `Early` (head once, comment after idle,
  gateway head dropped, write failure cancels the token), `Switching.sessionKey` (same session same key, other system
  prompt other key), `Switching.Token` attach/cancel order, `Memory` rules for the resident-size change.
  OUTCOME 2026-12-08: GatewaySuite (5) and ResidentSuite (3), no model.
- [~] **soak** (bench/soak.scala written 2026-12-08: random mix of short/long/pair/hang-up/guest/cancel-all rounds, invariants after each; 8-minute run, 40 rounds: ok. It FOUND a real bug first — a hung-up stream held the model until the 60 s watchdog; fixed by Token.end. Left: a 3-hour night run, an opencode-like growing conversation, model switches, the memory squeeze) — — a scripted reliability run (bench/soak.scala, scala-cli, no Python): an opencode-like conversation grown to
  100k tokens over 30 turns on Qwen4, a memory balloon taking and giving back 8–16 GB, a client killed mid-prefill, an
  unload and a service restart in the middle; asserts: every answered turn ≤ 60 s after the first, cached_tokens
  ≥ 90% of the conversation after each interruption, no generation left running, no request failed that had a client.
  Done when: green twice in a row; the numbers in bench/history.tsv.

## Backlog (see BACKLOG.md "Qwen4 managed") — not scheduled: room-measure calibration, a heartbeat for non-streaming
requests, disk-store eviction by value, batched Qwen4 decode, Metal sparse-attention kernel, Qwen4 LoRA.

## Done (older)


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


## Found on the way (2026-12-08)
- `Chat.marks` on Qwen4: its template adds its own system message ("Reasoning effort is set to off.") so the mark "after
  the system prompt and tools" fell after that 13-token preamble: nothing of a new conversation's system prompt was
  reused (cached 13 of 16k). Now the first non-system message is marked: cached 16120 of 16125, prefill 25 s -> 2.3 s.
- The ladder cut a whole model to 32 hot experts at the first tick after loading (the room beside it was counted as the
  model's room): fixed (975adbf's parent).

## Also landed 2026-12-09
- **Text repeats checked beside the draft layer** (mlx-scala Session, `lookupMin` 6): an answer that copies the context
  (an edit) runs 138 tok/s on Qwen4 through the gateway instead of 45 (MTP alone 75); prose unchanged.
- **Repeats checked on hot experts** (okay-mlx, `OKAY_MLX_HOT_GUESSES=0` turns it off; drafts stay off there): copying
  on 32 hot experts 21 -> 32-37 tok/s live (JVM: 13-18 -> 47-94).
- Ideas for what next, with reasons: BACKLOG "Speed and memory ideas, thought through".

## Now: the serving path under several agents (opened 2026-12-11)

The live gateway (Qwen4, 5 generations): one 192k-token prefill took the MLX thread in chunks and four short
decoders (156-439-token prompts) got ~1 tok/s each; swap full; 64 hot experts. In order:

- [x] **Prefill against decode** (MEASURED 2026-12-11 on :8091, Qwen3.5-4B, depth 6000, A_TOKENS 300: 0.5/600 gave A
  281 tokens in B's window, worst gap 561 ms, B's first token 36.6 s; 0.35/300 gave 294, 477 ms, 39.0 s - decode +5%,
  prefill -7%, within one run's noise: NOT the lever. next keeps 0.35/300). The remaining levers are the context cap
  and the per-row batch.
- [ ] **The context cap enforced**: a 192k request while Qwen4's context_cap default is 100k - find whether the
  client bypasses it, and refuse or compact above it at the gateway. Done when: such a request is cut.
- [ ] **Qwen4's batched projections** (mlx-scala branch qwen4-batch-proj, 939123b: the per-row attention/linear
  projections hoisted). Done when: a Qwen4 A/B on a free machine shows the gain, then merged.
- [x] **The KV budget shared** between the gateways alive (Peers, 4192f90).
- [ ] **Paged KV and the context log** (specs/context-log.md): the block table in KvCache, the simulator's
  invariants as tests on 4B. Done when: BatchSuite/PrefixCacheSuite/PrefixLawSuite green and a long prompt's
  snapshots share blocks.
- [ ] **Live activity** (specs/live-activity.md): `generation.progress` on /mcp, `GET /admin/live`, then request
  metadata (`Ask.meta`: role, task, node) echoed by the gateway. Done when: a 4B request on :8091 is watched in
  /admin/live with its meta, and the events are covered by a suite without a model.

## Qwen4 parallel-request bottlenecks — sprint intake

Full details + repro + measurements + Done-when: `specs/qwen4-parallel-bottlenecks.md`. Do not claim `[x]` without
tests; Qwen4 A/B on a quiet machine where relevant; append measured refutations.

- [x] **qwen4-parallel-inventory** — current source + verified + live checks; spec + SPRINT + BACKLOG written.

### Promoted ready slices

- [ ] **qwen4-lanes-repro** — `LanesSuite` shared-lane shortfall. Spec item 1.
- [ ] **qwen4-prefill-decode** — Prefill against decode (existing SPRINT item). Spec item 2.
- [ ] **qwen4-render-port** — move rendering/port construction off MLX; cache reusable port pieces. Spec item 3.
- [ ] **qwen4-context-cap** — enforce context ceiling (existing SPRINT item). Spec item 10.
- [ ] **qwen4-rendered-progress** — `rendered` progress + `prefill` observability. Spec item 11.
- [ ] **qwen4-same-session** — session id + duplicate retry + concurrent agents. Spec item 13.
- [ ] **qwen4-count-selection** — `count` no longer render-only. Spec item 14.
- [ ] **qwen4-guest-room** — guest admission + reservation. Spec item 15.
- [ ] **qwen4-guest-replace** — active guest replacement. Spec item 16.
- [ ] **qwen4-stepmany-projections** — per-row projections (partly done; remaining). Spec item 19.
- [x] **qwen4-drafts** — MTP + prompt lookup after overlap. Spec item 30.
  DONE 2026-12-26 in mlx-scala (4e211cc, `Session.draftsBack`; `BatchAloneSuite` on the 4B), in 0.1.0 since f0e57cf.
- [ ] **qwen4-memory-admission** — per-request reservation + actual context. Spec item 34.
- [ ] **qwen4-prefix-inflight** — in-flight prefix dedupe. Spec item 36.
- [ ] **qwen4-prefix-disk** — `PrefixStore`, disk budget, disk value, shared stores. Spec item 40.

### Full recommendation index (all items; promote small slices, don't implement groups)

- [ ] **qwen4-lanes-repro** — `LanesSuite` shared-lane shortfall. Spec item 1.
- [ ] **qwen4-prefill-decode** — Prefill against decode (existing SPRINT item). Spec item 2.
- [ ] **qwen4-render-port** — move rendering/port construction off MLX; cache reusable port pieces. Spec item 3.
- [ ] **qwen4-rendered-retokenize** — incremental rendered prompt/tokenization. Spec item 4.
- [ ] **qwen4-tokenizer** — `tokenizing` rendering serialization / `Tokenizer` thread safety. Spec item 5.
- [ ] **qwen4-chunk** — chunk scheduler details. Spec item 6.
- [ ] **qwen4-shortest** — shortest-left-first + aging + per-client fairness. Spec item 7.
- [ ] **qwen4-prefill-share** — `OnThread` share semantic verify. Spec item 8.
- [ ] **qwen4-onemlx** — more than one MLX thread / lanes. Spec item 9.
- [ ] **qwen4-context-cap** — enforce context ceiling (existing SPRINT item). Spec item 10.
- [ ] **qwen4-rendered-progress** — `rendered` progress + `prefill` observability. Spec item 11.
- [ ] **qwen4-non-streaming-gone** — non-streaming clients + cancellation. Spec item 12.
- [ ] **qwen4-same-session** — session id + duplicate retry + concurrent agents. Spec item 13.
- [ ] **qwen4-count-selection** — `count` no longer render-only. Spec item 14.
- [ ] **qwen4-guest-room** — guest admission + reservation. Spec item 15.
- [ ] **qwen4-guest-replace** — active guest replacement. Spec item 16.
- [ ] **qwen4-model-switch** — model switching + rendered cache isolation. Spec item 17.
- [ ] **qwen4-lightstays-count** — `lightStays`, `rendered`, count + model switching. Spec item 18.
- [ ] **qwen4-stepmany-projections** — per-row projections (partly done; remaining). Spec item 19.
- [ ] **qwen4-recurrence** — batched linear recurrence / convolution across rows. Spec item 20.
- [ ] **qwen4-ple** — PLE per row + tiny reads. Spec item 21.
- [ ] **qwen4-indexer** — indexer per row + block scores + masks. Spec item 22.
- [ ] **qwen4-kv-read** — per-row full-depth KV read + selected gather. Spec item 23.
- [ ] **qwen4-kv-donation** — MLX `SliceUpdate` donation. Spec item 24.
- [ ] **qwen4-paged-kv** — paged attention + block sharing. Spec item 25.
- [ ] **qwen4-kv8** — quantized live KV. Spec item 26.
- [ ] **qwen4-kv-shared** — shared KV across sessions. Spec item 27.
- [ ] **qwen4-moe** — per-layer MoE picks, hot cache, B×8. Spec item 28.
- [ ] **qwen4-hot-experts** — hot-expert ladder, aggregate speed, running. Spec item 29.
- [x] **qwen4-drafts** — MTP + prompt lookup after overlap. Spec item 30.
  DONE 2026-12-26 in mlx-scala (4e211cc, `Session.draftsBack`; `BatchAloneSuite` on the 4B), in 0.1.0 since f0e57cf.
- [ ] **qwen4-port-batch** — ports + batched decode. Spec item 31.
- [ ] **qwen4-heterogeneous** — heterogeneous passes / `rendered`. Spec item 32.
- [ ] **qwen4-sampling** — concurrent RNG + per-session sampling correctness + performance. Spec item 33.
- [ ] **qwen4-memory-admission** — per-request reservation + actual context. Spec item 34.
- [ ] **qwen4-memory-room** — `Memory.room`, `Ceiling`, `Memory.pressure`, machine sharing. Spec item 35.
- [ ] **qwen4-prefix-inflight** — in-flight prefix dedupe. Spec item 36.
- [ ] **qwen4-prefix-fairness** — shared `PrefixCache` LRU + disk + per-session fairness. Spec item 37.
- [ ] **qwen4-prefix-checkpoint** — checkpoints + marks + `Chat.anchors`. Spec item 38.
- [ ] **qwen4-rendered-cache** — rendered prompt + cache correctness. Spec item 39.
- [ ] **qwen4-prefix-disk** — `PrefixStore`, disk budget, disk value, shared stores. Spec item 40.
- [ ] **qwen4-prefix-disk-sync** — synchronous disk I/O on MLX + `persist`. Spec item 41.
- [ ] **qwen4-prefix-rendered** — `rendered` cache vs `PrefixCache` separate measure. Spec item 42.
- [ ] **qwen4-weft** — `weft/<repo>` Qwen4 + `WeftBatch` + native-only features. Spec item 43.
