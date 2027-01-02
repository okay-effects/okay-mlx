package okay.mlx

import okay.effects.json.Json
import okay.scala3.*
import okay.llm.{Http, Request}

/** THE GATEWAY MANAGED (the desktop app, a script): the model in memory and the machine's memory read, a model
 * loaded or loaded again, the memory given back — beside the APIs, on the same port, for 127.0.0.1 alone (the
 * server binds there).
 *
 *  - `GET /admin/status`: the model loaded (or none), the one loading, generations running, MLX's memory, the room the
 *    machine has and its pressure, the last generation's speeds, the self-unload's minutes, `kept_warm` (times the idle
 *    model was kept warm, how many over a second: paged out, the milliseconds);
 *  - `POST /admin/load {"model": "<repo>[+<adapter>]", "reload": false}`: that model in memory now (a switch waits for
 *    the generations running) — `reload` loads it again, its settings read anew;
 *  - `POST /admin/cancel`: every generation stopped, every request waiting dropped;
 *  - `POST /admin/session {"client": "opencode@abc", "paused": true, "priority": 3, "cancel": true}`: a client held (its next
 *    heavy request waits, with no time limit, until released), given a priority (-9..9: the waiters' order), its running
 *    generations stopped; `/admin/status` lists `controls` and `waiters`;
 *  - `POST /admin/slots {"slots": 32}`: the hot experts a layer by hand (0: all), refused while a generation runs;
 *  - `POST /admin/wired {"gb": 10}`: the Metal residency budget, at once and for the next loads (0: disabled; over
 *    OKAY_MLX_WIRED_LIMIT) — buffers made before it stay out of it: reload the model (`/admin/load` reload) to apply;
 *  - `POST /admin/favour {"favour": 0.2}`: the router leans on the hot cache (Qwen4; 0: off), at once;
 *  - `POST /admin/prefixes {"action": "persist"|"clear"}`: the prefix cache to disk now, or the memory's copies dropped;
 *  - `POST /admin/unload {"force": false}`: no model in memory (refused while a generation runs, unless `force`);
 *  - `GET /admin/calculators`: every calculator of the abilities, its state and how it is used (okay-weft
 *    specs/abilities.md §4.2); `POST {"action": "try", "name", "values": {"v": "95 km/h"}}` works one out on values,
 *    `{"action": "make", "question", "answer"?}` has the model make one. Confirming is no request's: a person's alone;
 *  - `GET /admin/lessons`: the lessons learned (the agent's own mistakes and what worked);
 *  - `GET /admin/lessons/review`: the lessons needing review (NeedsReview, stale, or harmful > helpful);
 *  - `POST /admin/lessons {"action": "add"|"propose"|"approve"|"reject"|"remove"|"confirm"|"refine"|
 *    "replace"|"retire"|"merge", ...}`: add, propose (awaits the owner's approval), approve or reject a proposal,
 *    remove, confirm, or revise a lesson (specs/lesson-revision.md, specs/decode-port-lessons.md D5) */
object Admin:
  private def s(x: String): Json = Json.Str(x)
  private def n(x: Long): Json = Json.num(x)

  /** the client a request names itself as: its User-Agent's first product ("opencode/2.2.5 ai-sdk/…" → opencode,
   * "claude-cli/2.1 (external, cli)" → claude-cli) */
  def clientOf(req: Request): String =
    val product = req.headers.get("user-agent").map(_.trim.takeWhile(c => c != ' ' && c != '/')).filter(_.nonEmpty)
      .getOrElse("?")
    // `x-okay-session`: the session of okay-remote behind the request (letters, digits, - and _), told after an @
    val session = req.headers.get("x-okay-session").map(_.trim).filter(x => x.nonEmpty && x.length <= 40 &&
      x.forall(c => c.isLetterOrDigit || c == '-' || c == '_'))
    product + session.fold("")("@" + _)

  def handles(req: Request): Boolean = req.path.takeWhile(_ != '?').startsWith("/admin/")

  def route[R[_]](req: Request, sw: Switching)(using In[Http, R]): Unit ! R =
    def body: Json = try Json.fromText(if req.body.isBlank then "{}" else req.body) catch case _: Exception => Json.obj()
    def error(status: Int, message: String) = Http.json(status, Json.obj("error" -> s(message)))
    (req.method, req.path.takeWhile(_ != '?')) match
      case ("GET", "/admin/status") => Http.json(200, status(sw))
      case ("GET", "/admin/history") =>
        val from = req.path.split("since=").lift(1).flatMap(_.takeWhile(_.isDigit).toLongOption).getOrElse(0L)
        Http.json(200, Sampler.json(from))
      // what the MLX thread's time went to (`Timeline`): ?minutes=60
      case ("GET", "/admin/timeline") =>
        val minutes = req.path.split("minutes=").lift(1).flatMap(_.takeWhile(_.isDigit).toIntOption).getOrElse(60)
        Http.json(200, MlxBackend.OnThread.shared.timeline.json(minutes))
      case ("GET", "/admin/monitor") => Http.respond(200, "text/html; charset=utf-8", Monitor.page)
      case ("POST", "/admin/load") =>
        body.field("model").collect { case Json.Str(m) => m } match
          case None => error(400, "a model is wanted: {\"model\": \"<repo>\"}")
          case Some(m) =>
            sw.switchTo(m, body.field("reload").contains(Json.Bool(true))) match
              case Right(name) => Http.json(200, Json.obj("model" -> s(name)))
              case Left(why) => error(409, why)
      case ("POST", "/admin/unload") =>
        sw.unload(body.field("force").contains(Json.Bool(true))) match
          case Right(()) => Http.json(200, Json.obj("unloaded" -> Json.Bool(true)))
          case Left(why) => error(409, why)
      case ("GET", "/admin/spawn") => Http.json(200, Spawn.json)
      case ("POST", "/admin/spawn") =>
        body.field("model").collect { case Json.Str(m) => m } match
          case None => error(400, "a model is wanted: {\"model\": \"<repo>\"}")
          case Some(m) => Spawn.spawn(m, body.field("ttl").collect { case Json.Num(v) => v.toLong }) match
            case Right((c, shared)) =>
              Http.json(200, Json.obj("port" -> n(c.port.toLong), "model" -> s(c.model), "shared" -> Json.Bool(shared)))
            case Left((status, why)) => error(status, why)
      case ("POST", "/admin/spawn/release") =>
        body.field("port").collect { case Json.Num(v) => v.toInt } match
          case None => error(400, "a port is wanted: {\"port\": n}")
          case Some(p) => Spawn.release(p) match
            case Right(users) => Http.json(200, Json.obj("users" -> n(users.toLong)))
            case Left(why) => error(404, why)
      case ("GET", "/admin/metrics") => Http.respond(200, "text/plain; version=0.0.4", metrics(sw))
      case ("POST", "/admin/cancel") => Http.json(200, Json.obj("stopped" -> n(sw.cancelAll())))
      case ("POST", "/admin/session") =>
        body.field("client").collect { case Json.Str(c) => c.trim }.filter(c => c.nonEmpty && c.length <= 80 &&
          c.forall(ch => ch.isLetterOrDigit || "-_@.?".contains(ch))) match
          case None => error(400, "{\"client\": \"opencode@abc\", \"paused\"?, \"priority\"? (-9..9), \"cancel\"?} is wanted")
          case Some(c) =>
            val paused = body.field("paused").collect { case Json.Bool(b) => b }
            val priority = body.field("priority").collect { case Json.Num(v) => v.toInt }
            val stopped = if body.field("cancel").exists { case Json.Bool(true) => true; case _ => false } then sw.cancelClient(c) else 0
            val k = sw.control(c, paused, priority)
            Http.json(200, Json.obj("client" -> s(c), "paused" -> Json.Bool(k.paused), "priority" -> n(k.priority),
              "stopped" -> n(stopped)))
      case ("POST", "/admin/slots") =>
        body.field("slots").collect { case Json.Num(v) => v.toInt } match
          case None => error(400, "{\"slots\": 0|16|32|64} is wanted (0: all the experts)")
          case Some(k) => sw.setSlots(k, body.field("layers").collect { case Json.Num(v) => v.toInt },
              body.field("hold").contains(Json.Bool(true))) match
            case Right(now) => Http.json(200, Json.obj("expert_slots" -> n(now)))
            case Left(why) => error(409, why)
      case ("POST", "/admin/wired") =>
        // the Metal residency budget, live (OKAY_MLX_WIRED_LIMIT sets it at load): buffers under it stay wired — not
        // compressed or swapped when the machine is short; 0 disables it (Metal pages them in and out)
        body.field("gb").collect { case Json.Num(v) => v } match
          case None => error(400, "{\"gb\": 0..} is wanted (0: disabled)")
          case Some(gb) if gb < 0 => error(400, "the wired limit is 0 or more gigabytes")
          case Some(gb) =>
            try
              val prev = _root_.mlx.Mlx.setWiredLimit((gb * 1e9).toLong)
              MlxBackend.wiredByHand = Some((gb * 1e9).toLong)   // the next load too: only it puts the weights under it
              System.err.println(s"[Info] wired limit ${prev / 1e9} -> $gb GB (by hand)")
              Http.json(200, Json.obj("wired_limit_bytes" -> n(_root_.mlx.Mlx.wiredLimit), "was_bytes" -> n(prev)))
            catch case e: Exception => error(409, s"refused: ${e.getMessage}")
      case ("POST", "/admin/favour") =>
        body.field("favour").collect { case Json.Num(v) => v.toFloat } match
          case None => error(400, "{\"favour\": 0..4} is wanted (0: off; 0.2 favours the experts in a slot by 20%)")
          case Some(a) => sw.setFavour(a) match
            case Right(now) => Http.json(200, Json.obj("expert_favour" -> Json.num(now.toDouble)))
            case Left(why) => error(409, why)
      case ("POST", "/admin/qwen4") =>
        // QWEN4'S DECODE SWITCHES, live, to compare ways on the one model loaded (mlx-scala's Qwen4 flags): each
        // field given is set; the answer is all of them as they are now
        import _root_.mlx.llm.Qwen4
        def flag(k: String) = body.field(k).collect { case Json.Bool(b) => b }
        flag("fused_low").foreach(Qwen4.fusedLow = _)
        flag("fused_hyper").foreach(Qwen4.fusedHyper = _)
        flag("end_ahead").foreach(Qwen4.endAhead = _)
        flag("ahead").foreach(Qwen4.ahead = _)
        flag("fused_proj").foreach(Qwen4.fusedProj = _)
        flag("fused_delta").foreach(Qwen4.fusedDelta = _)
        flag("fused_moe_end").foreach(Qwen4.fusedMoeEnd = _)
        flag("fused_back_norm").foreach(Qwen4.fusedBackNorm = _)
        flag("fused_route").foreach(Qwen4.fusedRoute = _)
        flag("fused_rows").foreach(Qwen4.fusedRows = _)
        flag("thread_class").foreach(MlxBackend.OnThread.interactive = _)
        // the longest pass in tokens: of the joined kernels, and of the kept states started without a wait
        def most(k: String) = body.field(k).collect { case Json.Num(v) if v >= 0 && v <= 4096 => v.toInt }
        most("fused_most").foreach(Qwen4.fusedMost = _)
        most("ahead_most").foreach(Qwen4.aheadMost = _)
        most("prefill_chunk").foreach(MlxBackend.chunkNow = _)
        // from this depth on a prompt is read without the copies of layers side by side (0: they stay)
        body.field("copies_deep").collect { case Json.Num(v) if v >= 0 && v <= 1e6 => v.toInt }
          .foreach(Qwen4.copiesDeep = _)
        body.field("drafts").collect { case Json.Num(v) if v >= -1 && v <= 6 => v.toInt }
          .foreach(MlxBackend.draftsNow = _)
        val now = Json.obj("fused_low" -> Json.Bool(Qwen4.fusedLow), "fused_hyper" -> Json.Bool(Qwen4.fusedHyper),
          "end_ahead" -> Json.Bool(Qwen4.endAhead), "ahead" -> Json.Bool(Qwen4.ahead),
          "fused_proj" -> Json.Bool(Qwen4.fusedProj), "fused_delta" -> Json.Bool(Qwen4.fusedDelta),
          "fused_moe_end" -> Json.Bool(Qwen4.fusedMoeEnd),
          "fused_back_norm" -> Json.Bool(Qwen4.fusedBackNorm),
          "fused_route" -> Json.Bool(Qwen4.fusedRoute),
          "fused_most" -> Json.num(Qwen4.fusedMost.toDouble), "ahead_most" -> Json.num(Qwen4.aheadMost.toDouble),
          "copies_deep" -> Json.num(Qwen4.copiesDeep.toDouble),
          "fused_rows" -> Json.Bool(Qwen4.fusedRows), "prefill_chunk" -> Json.num(MlxBackend.chunkNow.toDouble),
          "thread_class" -> Json.Bool(MlxBackend.OnThread.interactive),
          "drafts" -> Json.num(MlxBackend.draftsNow.toDouble))
        System.err.println(s"[Info] qwen4 switches: ${now.render}")
        Http.json(200, now)
      case ("POST", "/admin/prefixes") =>
        sw.prefixes(body.field("action").collect { case Json.Str(a) => a }.getOrElse("")) match
          case Right(what) => Http.json(200, Json.obj("result" -> s(what)))
          case Left(why) => error(409, why)
      case ("GET", "/admin/calculators") =>
        AbilityPort.serving.fold(error(503, "no abilities are served here"))(p => Http.json(200, p.calculators))
      case ("POST", "/admin/calculators") =>
        AbilityPort.serving.toRight("no abilities are served here").flatMap(_.calculator(body)) match
          case Right(said) => Http.json(200, said)
          case Left(why) => error(400, why)
      case ("GET", "/admin/workshop") => Http.json(200, Workshop.json)
      case ("POST", "/admin/workshop") => Workshop.create(body) match
        case Right(job) => Http.json(202, Workshop.started(job))
        case Left(why) => error(400, why)
      case ("GET", "/admin/against") => Http.json(200, Against.state)
      case ("POST", "/admin/against") => Against.act(sw, body) match
        case Right(j) => Http.json(202, j)
        case Left(why) => error(409, why)
      case ("GET", "/admin/bits") => Http.json(200, Bits.state)
      case ("POST", "/admin/bits") => Bits.act(sw, body) match
        case Right(job) => Http.json(202, job)
        case Left(why) => error(409, why)
      case ("GET", "/admin/ple") => Http.json(200, PleTrain.state)
      case ("POST", "/admin/ple/forget") =>
        PleTrain.forget(body.field("name").collect { case Json.Str(x) => x }.getOrElse("")) match
          case Right(said) => Http.json(200, Json.obj("said" -> s(said)))
          case Left(why) => error(409, why)
      case ("POST", "/admin/ple") => PleTrain.act(sw, body) match
        case Right(job) => Http.json(202, job)
        case Left(why) => error(409, why)
      case ("GET", "/admin/learn") => Http.json(200, Learning.ofUser.json)
      case ("POST", "/admin/learn") => Http.json(200, Learning.ofUser.act(body).fold(
        why => Json.obj("wrong" -> s(why)), said => Json.obj("said" -> s(said))))
      case ("GET", "/admin/lessons") => Http.json(200, Lessons.json(Lessons.read()))
      case ("GET", "/admin/lessons/stale") => Http.json(200, Lessons.json(Lessons.stale()))
      case ("GET", "/admin/lessons/review") => Http.json(200, Lessons.json(Lessons.review()))
      case ("POST", "/admin/lessons") =>
        body.field("action").collect { case Json.Str(a) => a }.getOrElse("") match
          case "add" =>
            (for
              rule <- body.field("rule").map(_.string)
              scope <- body.field("scope").map(_.string)
              signals <- body.field("signals").map(_.list.map(_.string))
              source <- body.field("source")
            yield Lessons.add(rule, scope, signals, source,
              body.field("constraints").map(_.list.toVector).getOrElse(Vector.empty))) match
              case Some(lesson) => Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(lesson)))
              case None => error(400, "{\"rule\", \"scope\", \"signals\", \"source\"} are wanted")
          case "propose" =>
            (for
              rule <- body.field("rule").map(_.string)
              scope <- body.field("scope").map(_.string)
              signals <- body.field("signals").map(_.list.map(_.string))
              source <- body.field("source")
            yield Lessons.propose(rule, scope, signals, source,
              body.field("constraints").map(_.list.toVector).getOrElse(Vector.empty))) match
              case Some(lesson) => Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(lesson)))
              case None => error(400, "{\"rule\", \"scope\", \"signals\", \"source\"} are wanted")
          case "approve" =>
            body.field("id").map(_.string) match
              case Some(id) =>
                Lessons.approve(id) match
                  case Some(lesson) => Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(lesson)))
                  case None => error(404, "lesson not found")
              case None => error(400, "{\"id\": \"L1\"} is wanted")
          case "reject" =>
            (for
              id <- body.field("id").map(_.string)
              reason <- body.field("reason").map(_.string)
            yield Lessons.reject(id, reason)) match
              case Some(Some(lesson)) => Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(lesson)))
              case Some(None) => error(404, "lesson not found")
              case None => error(400, "{\"id\", \"reason\"} are wanted")
          case "remove" =>
            body.field("id").map(_.string) match
              case Some(id) =>
                if Lessons.remove(id) then Http.json(200, Json.obj("removed" -> Json.Bool(true)))
                else error(404, s"lesson $id not found")
              case None => error(400, "{\"id\": \"L1\"} is wanted")
          case "confirm" =>
            (for
              id <- body.field("id").map(_.string)
              helpful <- body.field("helpful").map(_.boolean)
            yield Lessons.confirm(id, helpful)) match
              case Some(Some(lesson)) => Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(lesson)))
              case Some(None) => error(404, "lesson not found")
              case None => error(400, "{\"id\", \"helpful\"} are wanted")
          case "refine" =>
            (for
              id <- body.field("id").map(_.string)
              rule <- body.field("rule").map(_.string)
              reason <- body.field("reason").map(_.string)
            yield Lessons.refine(id, rule, reason)) match
              case Some(Some(lesson)) => Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(lesson)))
              case Some(None) => error(404, "lesson not found")
              case None => error(400, "{\"id\", \"rule\", \"reason\"} are wanted")
          case "replace" =>
            val id = body.field("id").map(_.string)
            val rule = body.field("rule").map(_.string)
            val scope = body.field("scope").map(_.string)
            val reason = body.field("reason").map(_.string)
            (id, rule, scope, reason) match
              case (Some(i), Some(r), Some(sc), Some(re)) =>
                Lessons.replace(i, r, sc, re) match
                  case Some(pair) =>
                    val (superseded, newLesson) = pair
                    Http.json(200, Json.obj("superseded" -> Lessons.Lesson.json(superseded),
                      "lesson" -> Lessons.Lesson.json(newLesson)))
                  case None => error(404, "lesson not found")
              case _ => error(400, "{\"id\", \"rule\", \"scope\", \"reason\"} are wanted")
          case "retire" =>
            (for
              id <- body.field("id").map(_.string)
              reason <- body.field("reason").map(_.string)
            yield Lessons.retire(id, reason)) match
              case Some(Some(lesson)) => Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(lesson)))
              case Some(None) => error(404, "lesson not found")
              case None => error(400, "{\"id\", \"reason\"} are wanted")
          case "merge" =>
            val ids = body.field("ids").map(_.list.map(_.string))
            val rule = body.field("rule").map(_.string)
            val scope = body.field("scope").map(_.string)
            val reason = body.field("reason").map(_.string)
            (ids, rule, scope, reason) match
              case (Some(is), Some(r), Some(sc), Some(re)) =>
                Lessons.merge(is, r, sc, re) match
                  case Some(pair) =>
                    val (newLesson, superseded) = pair
                    Http.json(200, Json.obj("lesson" -> Lessons.Lesson.json(newLesson),
                      "superseded" -> Json.Arr(superseded.map(Lessons.Lesson.json(_)))))
                  case None => error(404, "lessons not found")
              case _ => error(400, "{\"ids\", \"rule\", \"scope\", \"reason\"} are wanted")
          case action => error(400, s"unknown action: $action (want add|propose|approve|reject|remove|confirm|" +
            s"refine|replace|retire|merge)")
      case (_, path) => error(404, path)

  /** Prometheus' text: the counters and what the machine and the model are now */
  def metrics(sw: Switching): String =
    val st = sw.state
    Metrics.text(Seq(
      ("okay_mlx_model_loaded", "1 when a model is in memory", if st.loaded.isDefined then 1.0 else 0.0),
      ("okay_mlx_expert_slots", "hot experts a layer (0: all)", st.loaded.fold(0.0)(_.slots.toDouble)),
      ("okay_mlx_expert_favour", "the router's lean on the hot cache (0: off)", st.loaded.fold(0.0)(_.favour.toDouble)),
      ("okay_mlx_generations_running", "generations running", st.going.size.toDouble),
      ("okay_mlx_requests_waiting", "heavy requests waiting for room", st.waiting.toDouble),
      ("okay_mlx_mlx_active_bytes", "MLX active memory", st.held.toDouble),
      ("okay_mlx_memory_room_bytes", "the room the machine has", Memory.room.toDouble),
      ("okay_mlx_memory_pressure", "macOS pressure 1 normal, 2 warning, 4 critical", Memory.pressure.toDouble),
      ("okay_mlx_prefix_memory_bytes", "prefix snapshots in memory", st.cache.fold(0.0)(_.memoryBytes.toDouble)),
      ("okay_mlx_prefix_disk_bytes", "prefix snapshots on disk", st.cache.fold(0.0)(_.diskBytes.toDouble)),
      ("okay_mlx_prefix_disk_entries", "prefix files on disk", st.cache.fold(0.0)(_.diskEntries.toDouble))))

  /** MLX's active memory by part (`Memory.parts`), with its buffer cache and peak (the heap: `footprint`, Untagged) */
  private def memoryParts(st: Switching.State): Json =
    if st.held < 0 || st.loaded.isEmpty then Json.Null
    else
      val l = st.loaded.get
      val own = st.going.map(g => g.state.total - g.state.kvShared).foldLeft(0L)(_ + _)
      val weights = if st.weights >= 0 then st.weights else if MlxBackend.mapped then l.bytes else 0L
      val p = Memory.parts(st.held, weights, st.hot,
        st.cache.fold(0L)(_.memoryBytes), own)
      Json.obj("weights_mapped_bytes" -> n(p.weights), "hot_copies_bytes" -> n(p.hot),
        "prefixes_bytes" -> n(p.prefixes), "contexts_bytes" -> n(p.contexts),
        "contexts_kv_bytes" -> n(st.going.map(_.state.kv).sum),
        "contexts_kv_shared_bytes" -> n(st.going.map(_.state.kvShared).sum), "other_bytes" -> n(p.other),
        "mlx_cache_bytes" -> n(_root_.mlx.Mlx.cacheMemory), "mlx_peak_bytes" -> n(_root_.mlx.Mlx.peakMemory))

  def status(sw: Switching): Json =
    val st = sw.state
    val loaded = st.loaded.fold(Json.Null: Json)(l => Json.obj("model" -> s(l.model),
      "adapter" -> l.adapter.fold(Json.Null: Json)(s), "bytes" -> n(l.bytes), "mixture" -> Json.Bool(l.mixture),
      "expert_slots" -> n(l.slots), "expert_layers" -> n(l.layers),
      "expert_favour" -> Json.num(l.favour.toDouble), "since" -> n(l.since)))
    val last = st.lastTiming.fold(Json.Null: Json) { (t, at) =>
      Json.obj("prompt_tokens" -> n(t.promptTokens), "cached_tokens" -> n(t.cachedTokens),
        "prefill_ms" -> n(t.prefillNanos / 1000000), "prefill_work_ms" -> n(t.prefillWorkNanos / 1000000),
        "wait_ms" -> n(t.waitNanos / 1000000), "tokens" -> n(t.tokens),
        "decode_per_second" -> Json.num(math.round(t.decodePerSecond * 10) / 10.0),
        "decode_ms" -> n(t.decodeNanos / 1000000), "at" -> n(at)) }
    Json.obj("loaded" -> loaded, "last_model" -> s(st.last),
      "loading" -> st.loading.fold(Json.Null: Json)(s), "switching" -> Json.Bool(st.switching),
      "running" -> n(st.going.size), "generations" -> Json.Arr(st.going.map(g => Json.obj("model" -> s(g.model),
        "client" -> s(g.client), "prompt_tokens" -> n(g.prompt), "cached_tokens" -> n(g.cached),
        "tokens" -> n(g.tokens), "millis" -> n(g.millis),
        "per_second" -> Json.num(math.round(g.perSecond * 10) / 10.0),
        "prefill_done" -> n(g.fed), "prefill_total" -> n(g.prefillTotal),
        "state_kv_bytes" -> n(g.state.kv), "state_kv_shared_bytes" -> n(g.state.kvShared),
        "state_other_bytes" -> n(g.state.other)))),
      "waiting" -> n(st.waiting),
      "controls" -> Json.Arr(st.controls.map((c, p, k) => Json.obj("client" -> s(c), "paused" -> Json.Bool(p), "priority" -> n(k)))),
      "waiters" -> Json.Arr(st.waiters.map((c, p) => Json.obj("client" -> s(c), "held" -> Json.Bool(p)))),
      "ceiling" -> Ceiling.status(),
      "weft" -> Json.Arr(Weft.state.map((m, port, active, since) => Json.obj("model" -> s(Weft.prefix + m),
        "port" -> n(port), "running" -> n(active), "since" -> n(since)))),
      "recent" -> Json.Arr(Metrics.recent.reverse.take(20).map(d => Json.obj("at" -> n(d.at), "model" -> s(d.model),
        "client" -> s(d.client), "prompt_tokens" -> n(d.prompt), "cached_tokens" -> n(d.cached), "tokens" -> n(d.tokens),
        "prefill_ms" -> n(d.prefillMs), "decode_per_second" -> Json.num(math.round(d.perSecond * 10) / 10.0),
        "decode_ms" -> n(d.decodeMs)))),
      "prefix_cache" -> st.cache.fold(Json.Null: Json)(c => Json.obj("memory_entries" -> n(c.memoryEntries),
        "memory_bytes" -> n(c.memoryBytes), "disk_entries" -> n(c.diskEntries), "disk_bytes" -> n(c.diskBytes))),
      "mlx_active_bytes" -> n(st.held), "idle_seconds" -> n(st.idleSeconds),
      "wired_limit_bytes" -> n(_root_.mlx.Mlx.wiredLimit),
      "memory_room_bytes" -> n(Memory.room), "memory_pressure" -> n(Memory.pressure),
      "unload_after_minutes" -> n(Settings.unloadAfter), "gateways" -> n(math.max(1, Peers.live)),
      "kept_warm" -> Json.obj("times" -> n(Metrics.warms.get), "slow" -> n(Metrics.warmsSlow.get),
        "millis" -> n(Metrics.warmMillis.get)),
      "last_generation" -> last,
      "memory_parts" -> memoryParts(st),
      "machine" -> Memory.machine.fold(Json.Null: Json)(m => Json.obj("free_bytes" -> n(m.free),
        "file_cache_bytes" -> n(m.fileCache), "anonymous_bytes" -> n(m.anonymous), "wired_bytes" -> n(m.wired),
        "compressed_bytes" -> n(m.compressed), "swap_used_bytes" -> n(m.swap))))
