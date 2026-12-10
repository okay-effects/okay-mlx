# Lesson revision — spec (okay-mlx, 2026-12-10)

Status: specification, nothing implemented yet. The owner asked (2026-12-10): lessons must be revisable by results —
refined, replaced, retired — not frozen forever. This spec is the plan for that layer; the code follows after approval.

## Why

The store today (Lessons.scala) has a flat lesson: `{id, scope, rule, signals, source, added, hits, helpful, confidence}`.
`confirm(id, helpful)` moves confidence up or down; `stale(min)` lists lessons under a threshold for review. But there is
no way to:

- mark a lesson as needing review and WHY;
- refine its wording without losing the old one;
- replace it with a better rule and keep the history;
- retire it when the situation it addressed no longer occurs;
- connect a lesson's lifecycle to a future decode constraint (a retired lesson must not keep masking tokens).

Without this, a bad lesson stays `Active` forever, and a good one that was worded poorly never improves.

## What changes

### 1. Lifecycle status on a lesson

Add a `status` field. Old lessons (no field) read as `Active`.

```
Proposed    — agent suggested it, awaiting approval (not applied yet)
Active      — in use, may affect work (including a future decode constraint)
NeedsReview — results changed or it looks stale; a human/agent should decide
Superseded  — replaced by a newer lesson (kept for history, not applied)
Retired     — no longer needed (kept for history, not applied)
```

Rules:

- only `Active` lessons are served as "apply these" (the decode port, the prompt, the skill's context);
- `Superseded` and `Retired` are kept in the file (history) but excluded from the "apply" list;
- `Proposed` is served to the agent for approval but not applied;
- the store never drops a lesson on its own (same law as today: `stale` lists, a person decides).

### 2. Revision events

Each change to a lesson appends an event. Events are the history of WHY a lesson moved.

```
Applied     — it was used in a generation
Helpful     — confirm(helpful=true)
Harmful     — confirm(helpful=false)
Ambiguous   — results were mixed / unclear
Conflicting — another lesson or a result contradicts it
Stale       — flagged by the stale check
Refined     — wording improved (see below)
Replaced    — superseded by a newer lesson
Retired     — withdrawn
```

A lesson carries `events: Vector[LessonEvent]`. Old lessons get an empty vector.

### 3. Revision operations (store level)

These are the verbs the routes and MCP tools expose.

**refine(id, newRule, reason)** — same lesson, better wording.
- the lesson stays the same `id`;
- `rule` becomes `newRule`;
- a `Refined` event is appended with `reason` and the old rule (so the wording change is visible);
- status stays `Active` (or goes back to `Active` from `NeedsReview`);
- confidence is NOT reset (the lesson is the same knowledge, just worded better).

**replace(id, newRule, newScope, reason)** — a new lesson supersedes this one.
- a NEW lesson is created (new id, `Proposed` or `Active` per the caller);
- the old lesson's status becomes `Superseded`, `replacedBy` points to the new id;
- a `Replaced` event is appended to the old one with `reason` and the new id;
- the old one is kept in the file (history), excluded from "apply".

Why replace creates a new lesson instead of editing in place: the history stays, a replace can be undone, the
decode constraint can be switched cleanly, and the link "why" is recorded.

**retire(id, reason)** — withdraw a lesson.
- status becomes `Retired`;
- a `Retired` event is appended with `reason`;
- kept in the file, excluded from "apply".

**merge(fromIds[], newRule, newScope, reason)** — several lessons become one.
- a NEW lesson is created from `newRule`;
- each lesson in `fromIds` becomes `Superseded`, `replacedBy` points to the new one;
- a `Replaced` event on each with `reason`.

**review()** — list the lessons that need attention.
- status `NeedsReview`, OR confidence under a threshold (default 0.3), OR `harmful > helpful` with enough samples.
- This replaces/extends today's `stale(min)`.

### 4. Confidence by results, not just a ratio

Today: `confidence = helpful / hits`. Keep that as the base, but:

- `harmful` events count against it (confirm(helpful=false) already does — keep);
- a lesson with `status != Active` is not counted in "apply" regardless of confidence;
- a `NeedsReview` lesson's confidence is shown but it is excluded from the apply list until decided.

No new scoring formula in this stage — just the status gate. (A richer score can come later.)

### 5. Connection to the decode port (forward-looking, not implemented here)

When the decode port lands (BACKLOG "decode port", okay-agent/specs/in-generation.md stage 2), a lesson's constraint
is applied ONLY while `status == Active`. Concretely:

- `Active` → its decode constraint (mask/force/bias) is live;
- `NeedsReview` → constraint disabled (advisory only) until decided;
- `Superseded` / `Retired` → constraint removed.

This spec does NOT build the decode port. It builds the lifecycle the decode port will hang off, so a retired lesson
can never keep masking tokens.

## API surface

### Admin routes (Admin.scala)

Existing:

- `GET /admin/lessons` — all lessons (unchanged shape, plus new fields)
- `GET /admin/lessons/stale` — lessons under confidence threshold (keep, but now also `NeedsReview`)
- `POST /admin/lessons {"action": "add"|"remove"|"confirm", ...}` (unchanged)

New:

- `GET /admin/lessons/review` — lessons needing review (status `NeedsReview`, or stale, or harmful > helpful)
- `POST /admin/lessons {"action": "refine", "id", "rule", "reason"}`
- `POST /admin/lessons {"action": "replace", "id", "rule", "scope", "reason"}`
- `POST /admin/lessons {"action": "retire", "id", "reason"}`
- `POST /admin/lessons {"action": "merge", "ids": [...], "rule", "scope", "reason"}`

`remove` stays as a hard delete (rare); `retire` is the soft one (default for "this lesson is done").

### MCP tools (Events.scala)

Existing: `lessons`, `lessons_add`, `lessons_confirm`, `lessons_remove`.

New:

- `lessons_review` — list lessons needing review
- `lessons_refine` — `{id, rule, reason}`
- `lessons_replace` — `{id, rule, scope, reason}`
- `lessons_retire` — `{id, reason}`
- `lessons_merge` — `{ids[], rule, scope, reason}`

### JSON shape (lessons.json)

```json
{"lessons": [
  {
    "id": "L3",
    "scope": "global",
    "rule": "When edit fails with 'Could not find oldString', read the file and copy the exact text",
    "signals": ["tool_error", "repeated_edit:src/x.ts"],
    "source": {"session": "ses_...", "turns": [3, 7]},
    "added": "2026-12-09",
    "hits": 5,
    "helpful": 4,
    "confidence": 0.8,
    "status": "Active",
    "events": [
      {"kind": "Helpful", "note": "applied in ses_...", "date": "2026-12-09"},
      {"kind": "Refined", "note": "wording tightened", "date": "2026-12-10"}
    ],
    "replacedBy": null
  }
]}
```

Old files (no `status`, no `events`, no `replacedBy`) read with defaults: `status = Active`, `events = []`,
`replacedBy = null`. The file is rewritten with the new shape on the first write after upgrade.

## Stages (smallest first)

### Stage R1 — lifecycle in the store (no routes yet)

- `LessonStatus` enum in Lessons.scala.
- `status`, `events`, `replacedBy` fields on `Lesson`, with backward-compatible read (defaults).
- `confirm` appends a `Helpful`/`Harmful` event.
- `stale` also returns `NeedsReview` lessons.
- Tests: old file reads as Active; events append; confirm records the event.

Done when: a suite (no model) covers read-old-file, add, confirm-with-event, stale-includes-needs-review.

### Stage R2 — revision verbs in the store

- `refine`, `replace`, `retire`, `merge` in Lessons.scala.
- `review()` returns lessons needing attention.
- Tests: refine keeps id and confidence; replace creates a new lesson and supersedes the old; retire excludes from
  apply; merge supersedes all inputs.

Done when: a suite covers each verb and the "only Active is applied" rule.

### Stage R3 — routes and MCP tools

- Admin routes: `/admin/lessons/review`, and the `refine|replace|retire|merge` actions on `POST /admin/lessons`.
- MCP tools: `lessons_review`, `lessons_refine`, `lessons_replace`, `lessons_retire`, `lessons_merge`.
- Tests: a route call returns the right JSON; an MCP tool call returns the right content.

Done when: the running gateway answers a `lessons_replace` over MCP and the file shows the superseded lesson.

### Stage R4 — skill and learn.sc awareness

- `/learn` skill: after a task, check `lessons_review`; propose refine/replace/retire for lessons that misfired.
- `learn.sc`: print a "review" section (lessons that misfired) beside the shortlist.
- The skill's approval flow covers revisions (a revision is proposed, the owner approves, then it is saved).

Done when: a real session with a misfired lesson produces a revision proposal, and after approval the store shows the
refined/replaced lesson.

## What this stage does NOT do

- No decode port (that is a separate, bigger piece — BACKLOG).
- No automatic LLM-driven revision (the agent proposes, a human approves; same as adding lessons today).
- No new confidence formula (status gate only).
- No removal of old lessons (retire is soft; `remove` stays for hard deletes).

## Gotchas

- Backward compatibility: the existing 5 lessons (L1–L5) have no `status`/`events`. They must read as `Active` with
  empty events. The first write after upgrade rewrites them with the new shape.
- `replace` must NOT reuse the old id (history would collide). It creates a new id.
- A `Superseded` lesson is still readable (history) but never in the "apply" list. The decode port (later) must
  respect this.
- Concurrency: the store's lock (`Lessons.lock`) already serializes read-modify-write. The new verbs use the same lock.
- Scala Native: no `java.time`. Use `Events.iso()` for dates (as today).