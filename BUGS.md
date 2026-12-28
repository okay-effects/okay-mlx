# BUGS — okay-mlx (the gateway, `app/`)

The durable ledger of the gateway's defects, newest first. The status lives in each entry's header,
not in the prose: `open` (reproduced or accepted) · `needs-info` · `fixed` (landed, with a SHA) ·
`done` (the reporter confirmed) · `wontfix` · `duplicate` · `unknown` (a suspicion with no repro).

Found 2026-12-09 by a code review of the gateway (no user report behind them).

FIX 2026-12-09: all thirteen entries are fixed in af5b99b, fa44c9a and 278fd60 (local, not pushed yet).

## gate-starved-by-light — light requests one after another held a heavy one to the end of the gate
<!-- status: fixed 4b9308c
     lane: gateway
     area: scheduling
     gate: bench/gate.sh 1; GatewaySuite -->

Found 2026-12-28 in serve.log: 62 heavy requests started only at `OKAY_MLX_GATE_SECONDS` (300 s). Light ones never wait
for the room, so a script's stream of them (weft-steps, three at once) kept `running` from ever being empty, and with
Qwen4 loaded the room is never two reservations. Fix: once the next waiter has waited 10 s and no heavy request runs,
light ones wait until it starts (`giveWay`; `OKAY_MLX_YIELD_SECONDS`, 60 at most, 0 never); a question the gateway asks
inside a request never does. Next, 4B: not started after 75 s before, 21.9 s after (7 gave way).

## waiter-loses-its-model — a heavy request that waited for the room ran on the model loaded meanwhile
<!-- status: fixed 4b9308c
     lane: gateway
     area: switching
     gate: bench/gate.sh 2 -->

`hold` took `current` after `awaitRoom`, which gives the lock up: another request's switch in between, and the answer
came from the other model under the first one's name (an unload in between: a failure). Repro: hold the client
(`/admin/session` paused), load another model, release. Before: 3 of 3 on the wrong model; after: 0 of 3.

## pages-of-other-sites — any page in a browser could post to the gateway
<!-- status: fixed 4b9308c
     lane: gateway
     area: security
     gate: OriginSuite -->

No `Origin` or `Host` was looked at: `/admin/unload`, `/admin/cancel`, `/admin/workshop` (compiles the source it is given)
took a page's POST, and a name made to resolve to 127.0.0.1 could read the answers. Fix: `Origin.refused`, 403.

## idle-restart-stable-only — only the stable service gave its memory back when idle
<!-- status: fixed 4b9308c
     lane: gateway
     area: switching
     gate: GatewaySuite -->

`recycles` compared `XPC_SERVICE_NAME` with the stable service's name by equality (`Option.contains`), so `…-next` never
restarted: 2.3 GB held (compressed) after 8.5 h with no model loaded.

## promote-takes-stable-back — `channels.sh promote` could put an older build over a newer stable
<!-- status: fixed 4b9308c
     lane: gateway
     area: deploy
     gate: none -->

A stable installed by hand is newer than next; promote pointed stable at next all the same. Refused now (FORCE=1).

## batch-class-lost — the bulk lane never saw a batch request: its class was read on the MLX thread
<!-- status: fixed c9bb587 (bench/classes.sh: ratio 0.61)
     lane: gateway
     area: scheduling
     gate: bench/classes.sh -->

Found 2026-12-22 by `bench/classes.sh` (4 batch requests with `X-Okay-Class: batch`, then one interactive): after 27
min the interactive prompt was read 525 of 2827 tokens, a batch one 4429 of 5743. `Switching.batch` is a ThreadLocal
set by Main on the request's thread; the generation (`MlxBackend.startWith`) is made inside `mlx(...)`, on the MLX
thread, where it is never set — every request was interactive to `OnThread.takeBulk`, so the order "interactive
first" (LanesSuite) did nothing live. Fix: the class and the start time read on the request's thread and passed in
(`startOn`). The same run was on a machine in swap (another session's MLX JVM, 32 hot experts): its times are no
measurement; rerun `bench/classes.sh` on a quiet machine to close the SPRINT item.

## lanes-share-shortfall — `LanesSuite` shared-lane share test fails on unmodified HEAD
<!-- status: open
     lane: gateway
     area: scheduling
     gate: app/src/test/scala/okay/mlx/LanesSuite.scala -->

Found 2026-12-11 on a shared machine (load ~8, production Qwen4 + sibling builds running). Repro on unmodified
HEAD: `sbt 'appJVM/testOnly okay.mlx.LanesSuite'`; `steps beside a long prompt` reports only 18–21 steps in 4 s
against `steps >= 30`, though `chunks >= 6` passes. Full suite has shown 18 steps. In a temporary experiment with
caller sleep removed it passes, but quiet-hardware cause and test-vs-scheduler cause are not isolated; run
`bench/fairness.sh` or this test on a quiet machine before changing `OnThread`. Other `LanesSuite` tests pass.

## switching-suite-red — two SwitchingSuite tests fail on master: they expect a switch that `lightStays` does not make
<!-- status: fixed
     lane: gateway
     area: tests
     gate: app/src/test/scala/okay/mlx/MlxBackendSuite.scala
     fixed-in: 278fd60 -->

On b35dc94, pristine tree, with Qwen3-4B cached: "a request naming another model switches to it" expects
`backend.name == b` after a request naming `mlx-community/Qwen3.5-4B-MLX-4bit`, but the request is light and
the model was used lately, so `lightStays` serves it from the loaded model (the log says so); "a switch waits
for the old model's generation to end" expects the switch to still be pending, but it completes at once for
the same reason. Either the tests predate `lightStays`, or a light request should switch here: decide, then
fix the test or the code. Not caused by the fixes above (the same two fail with them stashed).

## generation-double-close — a generation abandoned from another thread is closed twice: `live` goes negative
<!-- status: fixed
     lane: gateway
     area: switching
     gate: app/src/test/scala/okay/mlx/GatewaySuite.scala ("once")
     fixed-in: af5b99b -->

`Switching.Running.abandon` closes the raw `Llm.Generation` (Switching.scala, `abandon`), and the request
thread later closes the wrapper (`Switching.start`'s `wrapped`), which closes the same raw generation again.
`MlxBackend.start`'s `Cancellable.close` is not idempotent: it runs `session.close()` and `live -= 1` twice.
`live` gates `alone` (drafts and guesses): once it is negative the next request is treated as not alone and
decodes without them. Repro: run a long generation, `POST /admin/unload {"force": true}` (or let the idle
watchdog close a silent one), then let the request end. Fix: close once (`MlxBackend.Once`), in the wrapper
and in the backend.

FIX (2026-12-09, working tree): `MlxBackend.Once` guards both closes, so `live` is counted once; the wrapper
releases its running generation in a `finally`.

## lessons-race — Lessons: parallel writes are lost, and ids are reused after a removal
<!-- status: fixed
     lane: gateway
     area: lessons
     gate: app/src/test/scala/okay/mlx/LessonsSuite.scala
     fixed-in: af5b99b -->

`add`/`remove`/`confirm` read the file, change it and write it back with no lock (Lessons.scala): two admin
or MCP calls at once lose one of the updates. And `id = s"L${lessons.size + 1}"`: with L1 removed of
[L1, L2] the next id is L2 again, so `remove("L2")` then drops two lessons. Repro: `remove("L1")`, `add`,
see the second lesson's id collide.

FIX (2026-12-09, working tree): a lock around `add`/`remove`/`confirm`; `nextId` is the highest id + 1.

## idle-restart-shared — the idle-restart mark is shared by the two gateways (:8090 and :8091)
<!-- status: fixed
     lane: gateway
     area: switching
     gate: app/src/test/scala/okay/mlx/GatewaySuite.scala ("the idle mark is per service")
     fixed-in: af5b99b -->

`Switching.idleFile` is `~/.cache/okay-mlx/idle-restart` for every process, and `recycles` is true for both
services (the `-next` service's `XPC_SERVICE_NAME` contains `io.github.okay-effects.okay-mlx`). One channel
idles out and writes the mark; the other can read and delete it: it starts with no model, and the first
reloads the startup model it just gave back. Repro: let both idle out around the same time; the logs show
which service got which model back.

FIX (2026-12-09, working tree): the file is `idle-restart-<service>`, the service from `XPC_SERVICE_NAME`.

## weft-launch-holds-monitor — a Weft launch holds the Weft monitor for up to five minutes
<!-- status: fixed
     lane: gateway
     area: weft
     gate: none
     fixed-in: af5b99b -->

`Weft.proc` is `synchronized`, and `launch` polls for the port for up to 300 s (Weft.scala). While a Weft
model starts, `Weft.state` (/admin/status, the MCP status tool) and `Weft.stop` (the reaper) block on the
same monitor. Repro: a launcher slow to listen (or a port that stays taken), then `GET /admin/status`: it
hangs until the launch ends. Fix: launch outside the monitor, one at a time.

FIX (2026-12-09, working tree): launches are serialized by a separate `starting` lock; the Weft monitor is
held only to choose the port and register the process.

## adapter-recorded-not-applied — an adapter is reported as on when the model takes none
<!-- status: fixed
     lane: gateway
     area: switching
     gate: none
     fixed-in: fa44c9a -->

`MlxBackend.use` warns for a model that is not `Adaptable` and leaves `adapterNow` as it was, but
`Switching.ensure` records the adapter in `snapshot` and `last` anyway. `/admin/status`'s `loaded.adapter`
and `name` then say `+a` while the generation runs without it. Repro: `POST /admin/load {"model":
"<a dense model>+<adapter>"}`.

## free-not-exception-safe — `Switching.free` leaves a closed backend as `current` if `close` throws
<!-- status: fixed
     lane: gateway
     area: switching
     gate: none
     fixed-in: fa44c9a -->

`c.close()` runs before `current = null` (Switching.scala, `free`): a throw from MLX's close leaves the
gateway pointing at a dead model, and the exception escapes the request or the idle thread. Fix:
`try/finally`.

## files-list-streams-leaked — directory streams are never closed
<!-- status: fixed
     lane: gateway
     area: memory
     gate: none
     fixed-in: fa44c9a -->

`Files.list(...)` in `Memory.files` and `Adapters.of` is consumed without `close()`: a file descriptor per
call stays open until GC. `Adapters.of` runs per cached model on every `/v1/models` request.

## event-starved-misses-after-first-token — `gpu.starved` only sees a generation that never produced a token
<!-- status: fixed
     lane: gateway
     area: events
     gate: app/src/test/scala/okay/mlx/EventsSuite.scala
     fixed-in: fa44c9a -->

`Events.Snap.of` looks for `tokens == 0 && millis > 3 min`. A generation that decoded some tokens and then
stalls is not reported, though the docs say "no token for 3 minutes": `Going` carries no time of the last
token. Fix: `Running.last` into `Going`.

## session-key-32-bit-hash — `sessionKey` can collide: a live generation cancelled for another session
<!-- status: fixed
     lane: gateway
     area: switching
     gate: none
     fixed-in: fa44c9a -->

`Switching.sessionKey` hashes a client's first two messages with a 32-bit `hashCode`. A collision makes
`awaitRoom` drop a waiting request and cancel a running generation of a different session. No repro
(probabilistic); fix: a wider digest (128-bit) or the full key.

## event-done-same-millisecond — `generation.done` is deduped by millisecond: two endings at once lose one
<!-- status: fixed
     lane: gateway
     area: events
     gate: app/src/test/scala/okay/mlx/EventsSuite.scala
     fixed-in: fa44c9a -->

`Events.diff` compares the completion time in ms; two generations ending in the same millisecond produce a
single event. Minor; a counter in the snapshot would fix it.

## lessons-models-writes-not-atomic — `lessons.json` and `models.json` are overwritten in place
<!-- status: fixed
     lane: gateway
     area: lessons
     gate: none
     fixed-in: fa44c9a -->

`Lessons.write` and `Settings.unhide` write the file directly: a crash or a full disk mid-write loses every
lesson. Fix: a temp file and `Files.move(..., ATOMIC_MOVE)`.

## state-heavywaiters-race — `/admin/status` reads the waiter queue outside the lock
<!-- status: fixed
     lane: gateway
     area: switching
     gate: none
     fixed-in: fa44c9a -->

`Switching.state` reads `heavyWaiters.size` from an HTTP thread while requests enqueue and dequeue; the
neighbouring `running` read is wrapped in try/catch for the same reason. Use an `AtomicInteger` or read
under the lock.

## session-key-prefix — two sessions with one beginning of their system prompt had one session key
<!-- status: fixed
     lane: gateway
     area: scheduling
     gate: app/src/test/scala/okay/mlx/GatewaySuite.scala -->

`Switching.sessionKey` took the first 4000 characters of the first two messages; opencode's system prompt is longer
and its sessions differ further in (working directory, date, tools), so two sessions shared a key — and a heavy request
"asking again for its session" stops the other's waiting request and prefill. The test was left red in the main
checkout (Dec 11). FIX 2026-12-22 (f610b76): the key is the client and the SHA-256 of the whole head.

## json-schema-ignored — `response_format: json_schema` and `json_object` were ignored in silence
<!-- status: fixed
     lane: gateway
     area: decoding
     gate: app/src/test/scala/okay/mlx/JsonSchemaSuite.scala -->

The request was answered 200 with free text. FIX 2026-12-28: `JsonSchema` reads the schema into a grammar and the
answer is held to it; a shape it cannot read is refused with 400 and the reason. The Responses API's
`text.format` was dropped by okay-llm's `Responses.chat` until later the same day.

## parallel-agents-cancelled — agents of one client begun alike stopped each other's heavy requests
<!-- status: fixed
     lane: gateway
     area: scheduling
     gate: app/src/test/scala/okay/mlx/GatewaySuite.scala -->

"Asked again" was judged by the client and the first two messages, so a parallel step of an agent (and each of the `n`
answers of one heavy request) stopped the one before. FIX 2026-12-28: by the whole request (`Switching.requestKey`), the
answers of one request apart; a client that hung up is seen by its connection.
