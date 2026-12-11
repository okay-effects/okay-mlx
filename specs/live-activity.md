# Live activity - what the agent is doing, as the gateway sees it (spec, okay-mlx 2026-12-11)

Status: specification; nothing implemented. The owner wants the gateway to animate an agent's work for an observer,
not only report model metrics.

## Why

Every agent request passes the gateway, so it is the one place a live picture can be made without knowing each
agent. Today an observer has `/admin/status` (a snapshot), `/admin/history` (a ring of samples) and the MCP events
(`generation.done`, `model.loaded`, `gpu.starved`). What is missing is a per-generation PROGRESS stream and the
agent's own words about what a request is (role, task, node), so the picture says "the planner is on task 7,
node 3 of 8" and not just "a model is running".

## What

### L1 - progress events and a live view (okay-mlx only)

- `generation.progress` on the existing `/mcp` event stream (Events.scala): for each running generation, at most
  once a second, `{"id", "model", "prefill_done", "prefill_total", "tokens", "per_second", "at"}`; the existing
  `generation.done` closes it. A generation's id is the gateway's own (the same as /admin/status).
- `GET /admin/live` (Admin.scala): the running generations as of now, plus the last N (64) events - JSON; an
  observer polls it (a terminal `watch`, the desktop app's panel).
- Throttled and cheap: the events are built from what /admin/status already collects; no generation work added.

### L2 - request metadata (okay-llm, okay-mlx and the harness)

- `Ask.meta: Option[Json]` (okay-llm Effects.scala), sent by `Chat` as `"meta"` in the request body and read by the
  server (Api.scala) - the gateway never interprets it.
- The gateway echoes it in `/admin/status` and the events: `{"role":"planner","task":"trace-L1","node":"n3","run":"..."}`.
- `Chat` (okay-weft Remote.scala) sets it: role (planner, extender, executor, coder), the task id, the node id when
  the engine knows one - so a run's activity is attributable.
- It never changes what is generated (a metadata field, not a prompt).

### L3 - the surface: the agent itself (the point)

An agent (any agent that speaks the gateway's MCP events - opencode with `experimental.mcp_events`, or another)
subscribes to the stream and shows the progress IN ITSELF: the model, the meta (role, task, node), the prefill bar,
the tokens and the speed, as part of what it is doing. That is the goal of the spec; a panel in the desktop app or
`watch -n 1 'curl -s :8090/admin/live'` is only a fallback for when no agent is watching. So the events carry
everything an agent needs to draw the picture, and the picture lives where the work happens.

## Without a subscription: the stream carries it

An agent that does not subscribe to `/mcp` still reads the answer's stream, so the stream is the second channel:

- **SSE comments** (`: progress prefill 40% 12 tok/s`, like the existing `: keep-alive`): periodic, never part of the
  text. Any raw-stream reader sees them; a delta-only reader ignores them. The default, always safe.
- **A bounded marker in the text**, only when the request asks (`meta.display: "text"`): one short line before the
  answer and one after it (`[Qwen3.5-4B 245 tok 34 tok/s]`), never in the middle, and never for a request under a
  grammar or writing a tool call - a marker would break the form.
- **Reasoning models**: the progress in `reasoning_content` deltas when the client shows reasoning, `content` clean.

## Tests

- EventsSuite/AdminSuite on the JSON, no model: a progress event's fields, the throttle, done closing it, meta echoed.
- The meta round trip: Ask.meta -> body -> Api -> status (HttpBackendSuite in okay-llm).
- Live: a 4B request on :8091 while /admin/live is read.

## Non-goals

- No generated text in the feed: counts and meta only (a trace stays the run's own file).
- No new storage: the history ring is what /admin/history already keeps.
- No agent reasoning: the semantics come from the harness's meta, not from the gateway guessing.
