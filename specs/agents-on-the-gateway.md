# Agents on one gateway: what a person waits for (2026-12-22)

## What was seen

`opencode run` asked the weft door's `loop_solve` a task on 2026-12-21 (Qwen4-35B-A3B-oQ4e-mtp on :8090). The loop
itself took 6 s; the agent's first answer came after about an hour. `~/.okay-mlx/serve.log` of that window:

- `17013 in, prefill 3206732 ms; 69 out` — opencode's first request (its system prompt and tools, ~17k tokens, nothing
  cached). Unloaded, the same prompt costs `17042 in, prefill 198116 ms`. So ~50 of the 53 minutes were WAITING.
- Before it, ~15 requests of 4476 tokens, 200 out each (a batch job), mostly `(13 cached)` with prefill 35 s ..
  43 min; three found `(4475 cached)` (420 ms .. 70 s). `(13 cached)` is the chat header alone: DIFFERENT prompts of
  one length (the three were repeats). The log does not name the client of a generation, so the job is not known.
- `opencode waits for room: 9.1 GB free, 4 generation(s) ... 1 waiting` then `starts ... 300 s passed` (the gate).

## Why, from the code

1. **The log's "prefill" is time to first token.** mlx-scala `Session.timing`: `firstAt - t0`, `t0` at the session's
   construction. With five sessions sharing the MLX thread, it is mostly queueing; the log cannot tell waiting from
   work, so a slow gateway and a crowded one read the same.
2. **A batch of distinct prompts shares the thread with a person.** Shared work is already computed once: TWINS
   (okay-mlx b69964d: the same prompt while another reads it waits for the leader's state) and ADOPTION (mlx-scala
   2fcc4dc: a prefill looks the cache up every `MLX_SCALA_RELOOK_EVERY` chunks and takes the snapshot another session
   left at a mark — `Chat.marks`, the end of the system prompt). Here nothing was shared: ~15 different prompts, ~2 min
   of work each, five at a time, each 1/5 of the thread.
3. **Shortest first starves a long prompt.** The bulk lane (`OnThread`) takes the chunk of the prompt with the
   fewest tokens left (four 190-token prompts once waited a minute behind a 150k one). With a batch of 4476-token
   prompts arriving, a 17k-token prompt is never the shortest: opencode's request lost every turn until the batch
   ended. And there is no class of request: a person's agent and a batch job are alike.
4. **A new agent session starts cold.** opencode's system prompt is the same across its sessions, yet a new session's
   first request had nothing cached (the first two turns of one session did: 17082 of 17873). To find: whether the
   rendered prompt differs (date, cwd, tool list) or the store dropped it (`OKAY_MLX_PREFIX_GB=4`, Qwen4 ~24 KB a token
   = ~400 MB for 17k tokens; the benchmark's 107 MB snapshots and the anchors of many sessions compete for 4 GB).

## What to build, in order

1. **Waiting and work apart** (mlx-scala `Timing` + okay-llm `Gateway` log + okay-mlx `/admin/status`): `Timing` gets
   `prefillWorkNanos` (the sum of the session's own chunk run times; the chunker already measures them) beside the
   wall time to first token. Log: `17013 in, first token 3206 s (prefill 198 s of work); 69 out`. Done when the live
   log shows both and a suite checks the fields (no model: a stub session).
2. **Who asked, in the log** (okay-mlx): a generation's line names its client (`opencode`, `okay-agent`, the
   User-Agent or `X-Okay-Client` otherwise), so a crowd is attributed. Done when: the live log reads
   "[opencode] 17013 in, ...".
3. **Interactive before batch** (okay-mlx `Switching` + `OnThread`): a request has a class — `interactive` (the default:
   opencode, okay-agent, a person) or `batch` (`X-Okay-Class: batch`, or a client named in `OKAY_MLX_BATCH_CLIENTS`).
   Bulk chunks of an interactive prefill go before batch ones; among one class a prompt read for longer than
   `OKAY_MLX_BULK_AGE_SECONDS` (60) goes by its arrival before the young ones (no starvation), the rest shortest
   first as before; a batch request never holds the room gate against an interactive one (a second slice). Done when: bench/fairness.sh with a batch queue of 4 and one interactive request shows the
   interactive first token within 2× its unloaded time.
4. **Agent system prompts warm** (okay-mlx `PrefixStore`): find why item 4 of "Why" happened (`OKAY_MLX_DUMP` two
   sessions' first prompts, diff); then either keep a client's longest common system prefix pinned on disk (not
   evicted by the LRU of answers) or report that the prompts differ. Done when: a second `opencode run` minutes after
   the first shows its system prompt cached.

Measure each on the live load only with the gateway's own logs (the owner's rule: tune on the live load, promote,
observe); A/B numbers on :8091 with a small model, Qwen4 only when the machine is quiet.
