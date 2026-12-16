# Decode port for lessons — spec (okay-mlx, 2026-12-11)

Status: D1-D3 implemented and committed (bf1e5c4, cb73cfe, f01d148); D4 measured live (see below), and the
whole-sequence refinement done (2026-12-14). The owner chose
"decode port / grammar masks" as the direction for lessons affecting generation (2026-12-10). This spec is the plan
for connecting lessons to mlx-scala's existing `Port` trait; the code follows after approval.

## Why

Lessons today are stored and served (stage 1-4 done), but they do not yet **affect generation**. The owner wants the
closed loop: a lesson becomes a constraint on the model's output, so the model cannot repeat a mistake.

mlx-scala already has the infrastructure:
- `Port` trait (`Port.scala`): `allowed` (tokens the next pick may take), `took` (the token taken), `choices`
  (alternative continuations).
- `Session` accepts `port: Port | Null` (`Generate.scala:31`).
- `masked(logits)` (`Generate.scala:92-101`): if `port.allowed == Some(ok)`, tokens not in `ok` get −∞.
- `Quote` (`Port.scala:23`): an existing `Port` implementation for exact quotes.

What is missing: a `Port` implementation that turns **lessons** into constraints, and the wiring in okay-mlx to
create it from the lessons store.

## What changes

### 1. LessonPort — a Port implementation from lessons

A new class in okay-mlx (or mlx-scala? see below) that:
- takes a list of `Active` lessons with their constraints;
- `allowed` returns the tokens allowed by the constraints (intersection of all constraints);
- `took` updates the state (for sequential constraints, e.g. "after X, forbid Y").

**Where to put it**: 
- **Option A**: in okay-mlx (`app/src/main/scala/okay/mlx/LessonPort.scala`). Pros: close to the lessons store,
  no mlx-scala change. Cons: okay-mlx depends on mlx-scala's `Port` trait (already does).
- **Option B**: in mlx-scala (`llm/src/main/scala/mlx/llm/LessonPort.scala`). Pros: reusable by other projects.
  Cons: mlx-scala should not know about lessons (it is a general LLM library).

**Decision**: Option A (okay-mlx). Lessons are okay-mlx's concern; mlx-scala stays general.

### 2. Constraint types

A lesson's constraint is a rule that restricts generation. Start with the simplest:

**Forbidden tokens**: a set of token ids that cannot be generated.
```scala
case class ForbiddenTokens(lessonId: String, tokenIds: Set[Int])
```

**Why tokens, not text**: the model generates tokens, not text. A text constraint ("forbid 'class'") must be
converted to token ids via the tokenizer. This is done once when the lesson is created (or when the port is built).

**How to get token ids from text**:
- tokenize the forbidden text (e.g. "class" → `[1234, 5678]`);
- forbid the **first token** of the sequence (1234), or the whole sequence (complex, needs state).
- **Start with first-token forbidding**: if the model tries to start "class", it cannot. This is a simple mask.

**Limitation**: forbidding the first token of "class" also forbids other words starting with that token. This is
acceptable for a start; a more precise approach (forbid the whole sequence) needs `took` state tracking.

### 3. Building the port from lessons

When a request arrives:
1. Read the lessons store (`Lessons.applicable` — only `Active` lessons).
2. For each lesson with a constraint, parse the constraint and build a `ForbiddenTokens` (or other constraint type).
3. If there are constraints, create a `LessonPort` with them.
4. Pass the port to `Session` in `Mlx.scala`.

**Where to parse constraints**: 
- Lessons today have `rule` (text) and `signals` (text). No structured constraint field.
- **Option A**: add a `constraints` field to `Lesson` (JSON: `[{"kind": "forbidden_tokens", "tokens": [1234]}]`).
- **Option B**: parse the `rule` text (e.g. "forbid class" → extract "class" → tokenize).
- **Option C**: hardcode a few constraints for testing (e.g. lesson L3 "use hooks not class" → forbid "class").

**Decision**: Option A (structured `constraints` field). The agent adds constraints when creating the lesson
(`lessons_add` with a `constraints` field). The store stores them; the port reads them.

### 4. Wiring in Mlx.scala

In `Mlx.scala`, where `Session` is created (line 165):
```scala
private val session = Session(model, tokens, ask.maxTokens, chat.stops, prefixes, chat.marks(tokens),
  sampling(ask), if alone then guesses else 0, port = quote, anchors = chat.anchors,
  drafts = if alone then drafts else 0, batch = batch)
```

Change to:
```scala
val lessonPort = if constraints.nonEmpty then Some(LessonPort(constraints, chat.tokenizer)) else None
val port = lessonPort.orElse(quote)  // lesson port takes precedence over quote? or combine?
private val session = Session(model, tokens, ask.maxTokens, chat.stops, prefixes, chat.marks(tokens),
  sampling(ask), if alone then guesses else 0, port = port.orNull, anchors = chat.anchors,
  drafts = if alone then drafts else 0, batch = batch)
```

**Question**: what if both a lesson port and a quote port are wanted? 
- **Answer**: combine them (intersection of allowed tokens). Or: lesson port only when no quote. Start with
  "lesson port only when no quote" (simpler).

### 5. Adding constraints to lessons

Update `lessons_add` MCP tool and `POST /admin/lessons` to accept a `constraints` field:
```json
{
  "rule": "Use hooks, not class components",
  "scope": "project",
  "signals": ["user_correction"],
  "source": {...},
  "constraints": [
    {"kind": "forbidden_tokens", "text": "class", "scope": "first_token"}
  ]
}
```

The store stores the constraints. The port reads them and builds the mask.

**Backward compatibility**: lessons without `constraints` have no decode constraint (they are just text rules).

### 6. Testing

**Unit test** (no model):
- `LessonPort` with a `ForbiddenTokens` constraint;
- `allowed` returns the tokens not forbidden;
- `took` updates the state.

**Integration test** (with a model):
- a request with a lesson that forbids a token;
- the model cannot generate that token;
- the generation does not break (other tokens are allowed).

**Measurement**:
- does the constraint actually prevent the mistake?
- does it break generation (e.g. too many tokens forbidden)?
- what is the effect on speed (masking is cheap, but building the mask from lessons is not)?

## Stages (smallest first)

### Stage D1 — LessonPort class (no wiring yet)

- `LessonPort` in okay-mlx (`app/src/main/scala/okay/mlx/LessonPort.scala`).
- Takes a list of `ForbiddenTokens` constraints.
- `allowed` returns the intersection of allowed tokens.
- Unit test: a port with one constraint, `allowed` is correct.

Done when: a suite (no model) covers the port's logic.

### Stage D2 — constraints field in lessons

- `Lesson` gains a `constraints: Vector[LessonConstraint]` field.
- `LessonConstraint` is a sealed trait: `ForbiddenTokens(lessonId, tokenIds)`.
- `lessons_add` accepts a `constraints` field (JSON).
- Backward compatible: lessons without constraints have empty `constraints`.

Done when: a suite covers adding a lesson with constraints, reading it back.

### Stage D3 — wiring in Mlx.scala

- When a request arrives, read `Lessons.applicable`, build constraints, create `LessonPort`.
- Pass the port to `Session`.
- Integration test: a request with a forbidden token, the model cannot generate it.

Done when: a live test on Qwen4 shows the constraint works (the forbidden token is not generated).

### Stage D4 — measurement and refinement

- Measure: does the constraint prevent the mistake? Does it break generation? Speed?
- Refine: if forbidding the first token is too broad, implement whole-sequence forbidding (needs `took` state).
- Document: how to add constraints to lessons (the agent's workflow).

Done when: a measurement report and a refined implementation.

## What this stage does NOT do

- No bias (only masks). Bias needs a different `Port` design (not just `allowed`, but a probability shift).
- No whole-sequence forbidding (only first-token). Whole-sequence needs state tracking in `took`.
- No automatic constraint extraction (the agent adds constraints manually when creating the lesson). — **lifted by
  D5 below**: extraction proposes, the owner approves; nothing is saved or applied without approval.
- No combination with quote port (lesson port only when no quote, for now).

## Gotchas

- **Tokenizer**: forbidding a text like "class" requires tokenizing it. The tokenizer is per model (`chat.tokenizer`).
  The port must be built with the right tokenizer.
- **Token ids**: a text may tokenize to multiple tokens. Forbidding the first token also forbids other words starting
  with that token. This is acceptable for a start; refine later if needed.
- **Performance**: building the mask from lessons is O(constraints × vocab). For a few constraints, this is cheap.
  For many, cache the mask.
- **Scala Native**: no `java.time`. Use `Events.iso()` for dates (as today).
- **Concurrency**: the lessons store is read under a lock; the port is built per request (no shared state).

## Connection to lesson revision

When a lesson is `Superseded` or `Retired`, its constraint is no longer applied (only `Active` lessons are in
`Lessons.applicable`). The port is built per request, so a retired lesson's constraint disappears on the next request.

When a lesson is `refined` (wording changed), its constraint may change (if the agent updated it). The port is
rebuilt per request, so the change takes effect immediately.

This is the closed loop: lesson → constraint → generation → outcome → lesson revised → constraint updated.
## Ports composed (2026-12-11, implemented)

The "lesson port only when no quote" limit above is gone: `Ports.both` (okay-mlx) puts several ports on one step - a
token only if each allows it, every port told the token taken, so each keeps its own state. The gateway composes the
ports it builds (the plan's grammar, an exact quote, the lessons' mask) instead of choosing one.

`Phase` is a port that ends (the plan grammar reaches its end), and `Ports.andThen` moves from it to the next port: a
session through phases. `PlanPort` is Weft's plan grammar (`PlanConstraint`) as a port, so a planning model can only
write a plan that passes the rules - not a form refused afterwards.

## D4 measured live (2026-12-12, Qwen3-4B-4bit on a test gateway :8095)

**The mask works.** A lesson's `forbidden_tokens` constraint reaches generation and blocks the token:

- Baseline (no constraint), "Describe a banana in one sentence": `A banana is a long, curved fruit with a yellow skin
  that turns brown as it ripens, ...`
- With lesson L6 forbidding token 264 (`Ġa`): `A banana isa long, curved fruit with yellow skin and soft, creamy
  flesh inside.` — every `Ġa` gone ("isa" for "is a", "with yellow skin" for "with a yellow skin"), the sentence
  still coherent, generation not broken.
- The gateway log shows the port is built per request (`1 lesson constraint(s) mask the next token`), and the port's
  `allowed` is called at each step (debug print confirmed: vocab 151669, forbidden {43096, 67342, 75824, 87747},
  allowed 151665).

**The limitation found**: forbidding the *first token* of a word does not block the word when the model can spell it
via sub-tokens. "Banana" in Qwen3's vocab is token 75824 (`ĠBanana`), but the model writes "Banana" as `Ban` (50241)
+ `ana` (3362) — two tokens, neither forbidden. So a `forbidden_text` constraint on "banana" did NOT stop the model
from writing "Banana." First-token forbidding blocks the single-token path only.

**What this means for the spec**:
- `forbidden_tokens` with explicit ids works and is the reliable form (the agent must know the ids, or use
  `forbidden_text` knowing it only blocks the first-token path).
- Whole-sequence forbidding (forbid `Ban`+`ana` as a sequence, via `took` state) is the refinement that would close
  this gap — it is the natural next step (D4 refine), not a bug in the wiring.
- A constraint that forbids a token the model *must* produce to answer (e.g. a stop token) would break generation;
  the measured case shows a common word forbidden does not break it (the model reroutes).

**Speed**: the mask is built per request (O(constraints × vocab) for the complement array, ~151k ints for one model);
`masked` runs per step (a `where` over the logits). No measurable slowdown in the test (the port path also disables
guess overlap, as mlx-scala does for any port — that is the mlx-scala side's cost, not the lessons').

**Cleanup**: test lesson L6 (the banana/`Ġa` experiments) retired; the test gateway on :8095 stopped.

## D5 — automatic constraint extraction (2026-12-15)

The line above "No automatic constraint extraction" is lifted — but extraction **proposes**, it never saves. The
owner's law stands: nothing enters the store as `Active` (and nothing masks a token) without the owner's approval.

### The flow

1. `scripts/learn.sc` scans the session's **user** messages for corrections that name forbidden text —
   "never write X", "don't say X", "stop using X", "не пиши X", "перестань говорить X", "больше не X".
   (English and Russian patterns; quoted phrases are exact, bare words are captured and flagged.) Each candidate
   becomes a lesson carrying `constraints: [{"kind": "forbidden_text", "text": "X"}]`.
2. The agent shows the candidates to the owner. Only then does it call `lessons_propose` (MCP) or
   `POST /admin/lessons {"action": "propose", ...}` — the lesson is stored `Proposed`, hits 0, never applied.
3. The owner approves (`lessons_approve` / `{"action": "approve", "id"}`) → `Active`, the constraint goes live on
   the next request (the port is built per request); or declines (`lessons_reject` / `{"action": "reject", "id",
   "reason"}`) → `Retired`, kept for history.
4. Dedupe: a phrase already forbidden by any stored lesson (any status) is not proposed again (learn.sc checks the
   store file directly); `propose` itself dedupes by rule text.

### Store verbs (Lessons.scala)

- `propose(rule, scope, signals, source, constraints)` — like `add`, but `Proposed` and hits 0. An existing
  `Proposed` lesson with the same rule is updated (signals merged, given constraints win); any other existing lesson
  is returned untouched — a proposal never downgrades an applied lesson.
- `approve(id)` — `Proposed` → `Active` with an `Approved` event. Not `Proposed`: untouched (approving twice is a
  no-op).
- `reject(id, reason)` — `Proposed` → `Retired` with a `Rejected` event. Not `Proposed`: untouched.

`Proposed` is never in `applicable`, so its constraint never reaches a generation — the lifecycle gate already
enforces this (only `Active` is applied; D2).

### Routes and MCP

`POST /admin/lessons` gains actions `propose`, `approve`, `reject`; MCP gains `lessons_propose`, `lessons_approve`,
`lessons_reject` (same JSON as the routes).

### The D4 limit is closed

`forbidden_text` is the whole text as a token sequence (`ForbiddenSequence`, the section below): a word the model
spells in pieces ("Ban" + "ana") is stopped too.

### What this stage does NOT do

- No LLM pass over the session (regex patterns only; the agent names the final wording).
- No automatic saving of any kind (`--auto` is gone: proposals are shown, the owner decides).
- No new constraint kinds (still masks only).

## Whole-sequence forbidding (2026-12-14, the D4 refine)

`forbidden_text` is now the WHOLE text as a token sequence (`ForbiddenSequence`), not its first token, and
`forbidden_sequence {tokens: [ids]}` is the explicit form. `LessonPort` keeps the last tokens (`took`, at most the
longest sequence minus one) and blocks the next token only when it would COMPLETE a sequence: a prefix may still be
written, so the model can reroute after "Ban" instead of being trapped at the start. A one-token sequence is a
token; overlapping sequences (`[a,a]`, `[b,c,a]`) and a broken prefix (a token that does not continue it) are the
suffix match. The mask is built only on a step where something is blocked (`allowed` is None otherwise), and the
state is O(sequence length). Tests: LessonPortSuite (a sequence stopped at its last token, overlap, longer prefix,
JSON forms) and LessonsSuite (decodeConstraints).
