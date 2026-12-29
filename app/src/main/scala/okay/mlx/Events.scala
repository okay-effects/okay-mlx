package okay.mlx

import okay.effects.json.Json
import okay.scala3.*
import okay.scala3.std.*
import okay.llm.{Http, Request}

/** THE GATEWAY'S EVENTS, as the draft MCP extension `io.modelcontextprotocol/events` has them (rozum's
 * docs/specs/mcp-events.md: what opencode ≥ 2.3 speaks): an MCP endpoint `/mcp` on the gateway's port with a `status`
 * tool and event types an agent — or okay-loop — sleeps on instead of polling /admin/status:
 *
 *  - `model.loaded` / `model.unloaded` {model};
 *  - `memory.room` {room_gb} — arguments `{min_gb}`: the room for MLX reached it (at once if it is there already);
 *  - `gpu.starved` {model, minutes} / `gpu.freed` {} — a generation with no token for 3 minutes (other work holds the
 *    GPU), and the end of that;
 *  - `generation.done` {model, tokens, decode_per_second}.
 *
 * Push only (`events/stream`: `active`, the events, a heartbeat every 20 s — opencode drops a stream silent 60 s); no
 * replay (`cursor: null`: what happened before the subscription is the status tool's). The machine is an effect
 * (`Gauge`), the stream a program over it, the clock and the response */
object Events:
  val Extension = "io.modelcontextprotocol/events"
  val SubscriptionId = "io.modelcontextprotocol/subscriptionId"
  val HeartbeatMs = 20000L
  val StarvedMs = 180000L

  /** the machine at a moment: the model in memory, the room for MLX (bytes), a starved generation (its model and how
   * long), the last generation done (its time, model, tokens, speed) */
  final case class Snap(model: Option[String], room: Long, starved: Option[(String, Long)],
      done: Option[(Long, String, Long, Double)])

  object Snap:
    def of(st: Switching.State, room: Long): Snap = Snap(st.loaded.map(_.model), room,
      st.going.find(_.sinceTokenMs > StarvedMs).map(g => (g.model, g.sinceTokenMs)),
      st.lastTiming.map((t, at) => (at, st.last, t.tokens.toLong, math.round(t.decodePerSecond * 10) / 10.0)))

  /** THE MACHINE, read: a snapshot, or none when the stream is to end (the gateway closing; a script's end) */
  enum Gauge[X]:
    case Read() extends Gauge[Option[Snap]]

  object Gauge:
    def read[R[_]](using In[Gauge, R]): Option[Snap] ! R = perform[Gauge](Read())
    /** the gateway's own state */
    def of[R[_], Rest[_], A](sw: Switching)(p: A ! R)(using Split[Gauge, R, Rest]): A ! Rest =
      handle(p, Handler.tail[Gauge, Rest, A, A](pure)([X] => (op: Gauge[X]) => op match
        case Read() => Some(Snap.of(sw.state, Memory.room))))
    /** a script of snapshots, then the end */
    def script[R[_], Rest[_], A](snaps: Vector[Snap])(p: A ! R)(using Split[Gauge, R, Rest]): A ! Rest =
      handle(p, Handler.stateful[Gauge, Rest, A, A, Int](0)((_, a) => pure(a))(
        [X] => (op: Gauge[X], at: Cell[Int]) => op match
          case Read() => val i = at.get; at.set(i + 1); snaps.lift(i)))

  /** epoch milliseconds as ISO 8601 UTC (Scala Native has no java.time): days to a civil date, Hinnant's way */
  def iso(ms: Long): String =
    val days = Math.floorDiv(ms, 86400000L)
    val secs = Math.floorMod(ms, 86400000L) / 1000
    val z = days + 719468
    val era = Math.floorDiv(z, 146097L)
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if mp < 10 then mp + 3 else mp - 9
    val y = yoe + era * 400 + (if m <= 2 then 1 else 0)
    f"$y%04d-$m%02d-$d%02dT${secs / 3600}%02d:${secs % 3600 / 60}%02d:${secs % 60}%02dZ"

  private def s(x: String): Json = Json.Str(x)
  private def gb(bytes: Long): Double = math.round(bytes / 1e8) / 10.0

  val names: Vector[String] =
    Vector("model.loaded", "model.unloaded", "memory.room", "gpu.starved", "gpu.freed", "generation.done")

  def descriptors: Json =
    def obj(props: (String, String)*) = Json.obj("type" -> s("object"), "properties" -> Json.Obj(props.toVector.map(
      (n, t) => n -> Json.obj("type" -> s(t)))))
    def one(name: String, what: String, input: Json, payload: Json) = Json.obj("name" -> s(name),
      "description" -> s(what), "delivery" -> Json.arr(s("push")), "inputSchema" -> input, "payloadSchema" -> payload)
    val none = obj()
    Json.Arr(Vector(
      one("model.loaded", "A model was loaded into memory", none, obj("model" -> "string")),
      one("model.unloaded", "The model in memory was unloaded", none, obj("model" -> "string")),
      one("memory.room", "The machine's room for MLX reached min_gb (at once if it has it already)",
        Json.obj("type" -> s("object"), "properties" -> Json.obj("min_gb" -> Json.obj("type" -> s("number")))),
        obj("room_gb" -> "number")),
      one("gpu.starved", "A generation has had no token for 3 minutes: other work holds the GPU", none,
        obj("model" -> "string", "minutes" -> "number")),
      one("gpu.freed", "The starved generation got its tokens, or ended", none, none),
      one("generation.done", "A generation ended", none,
        obj("model" -> "string", "tokens" -> "integer", "decode_per_second" -> "number"))))

  /** what a stream listens for */
  final case class Sub(name: String, minGb: Double)

  /** the events from `before` to `after` for `sub`: (name, data) */
  def diff(before: Snap, after: Snap, sub: Sub): Vector[Json] =
    val min = (sub.minGb * 1e9).toLong
    val all: Vector[(String, Json)] =
      (if after.model != before.model then
        before.model.map(m => "model.unloaded" -> Json.obj("model" -> s(m))).toVector ++
          after.model.map(m => "model.loaded" -> Json.obj("model" -> s(m))).toVector
      else Vector.empty) ++
      (if after.room >= min && before.room < min then
        Vector("memory.room" -> Json.obj("room_gb" -> Json.num(gb(after.room)))) else Vector.empty) ++
      ((before.starved, after.starved) match
        case (None, Some((m, ms))) => Vector("gpu.starved" -> Json.obj("model" -> s(m),
          "minutes" -> Json.num(math.round(ms / 6000.0) / 10.0)))
        case (Some(_), None) => Vector("gpu.freed" -> Json.obj())
        case _ => Vector.empty) ++
      (after.done match
        // the whole payload, not the millisecond: two generations ending at once are not one event
        case Some(d) if !before.done.contains(d) =>
          Vector("generation.done" -> Json.obj("model" -> s(d._2), "tokens" -> Json.num(d._3),
            "decode_per_second" -> Json.num(d._4)))
        case _ => Vector.empty)
    all.collect { case (n, d) if n == sub.name => d }

  private def frame(method: String, params: Json, id: Json): String =
    val p = Json.Obj(params.record :+ ("_meta" -> Json.obj(SubscriptionId -> id)))
    s"data: ${Json.obj("jsonrpc" -> s("2.0"), "method" -> s(method), "params" -> p).render}\n\n"

  /** a push stream: `active`; `memory.room` at once if the room is there; then each change an event, a heartbeat
   * after `HeartbeatMs` of nothing; until the gauge ends. `poll`: between reads */
  def stream[R[_]](sub: Sub, id: Json, poll: Long = 1000)(using In[Gauge, R], In[Clock, R], In[Http, R])
      : Unit ! R =
    var n = 0
    def event(data: Json, now: Long) =
      n += 1
      Http.send[R](frame("notifications/events/event", Json.obj("eventId" -> s(s"${sub.name}-$now-$n"),
        "name" -> s(sub.name), "timestamp" -> s(iso(now)), "data" -> data,
        "cursor" -> Json.Null), id))
    for
      _ <- Http.open[R](200, "text/event-stream")
      _ <- Http.send[R](frame("notifications/events/active", Json.obj("cursor" -> Json.Null,
        "truncated" -> Json.Bool(false), "heartbeatMs" -> Json.num(HeartbeatMs)), id))
      first <- Gauge.read[R]
      t0 <- Clock.now[R]
      // already there: the waiter is not kept waiting for an edge that will not come
      _ <- first match
        case Some(f) if sub.name == "memory.room" && f.room >= (sub.minGb * 1e9).toLong =>
          event(Json.obj("room_gb" -> Json.num(gb(f.room))), t0)
        case _ => unit[R]
      _ <- loop[(Option[Snap], Long), Unit, R]((first, t0)) { (last, quiet) =>
        last match
          case None => pure(Right(()))
          case Some(before) =>
            for
              _ <- Clock.sleep[R](poll)
              next <- Gauge.read[R]
              now <- Clock.now[R]
              evs = next.fold(Vector.empty[Json])(diff(before, _, sub))
              _ <- evs.foldLeft(unit[R])((acc, d) => acc.andThen(event(d, now)))
              beat = evs.isEmpty && now - quiet >= HeartbeatMs
              _ <- if beat then Http.send[R](frame("notifications/events/heartbeat", Json.obj("cursor" -> Json.Null),
                  id)) else unit[R]
            yield Left((next, if evs.nonEmpty || beat then now else quiet))
      }
    yield ()

/** THE GATEWAY'S MCP ENDPOINT (Streamable HTTP, `POST /mcp`): `initialize` (the events extension declared), the tool
 * `status` (/admin/status's JSON), `lessons` (/admin/lessons' JSON), `events/list`, `events/stream` */
object Mcp:
  def handles(req: Request): Boolean = req.path.takeWhile(_ != '?') == "/mcp"

  private def s(x: String): Json = Json.Str(x)
  private def reply(id: Json, result: Json): Json = Json.obj("jsonrpc" -> s("2.0"), "id" -> id, "result" -> result)
  private def failure(id: Json, code: Int, message: String): Json = Json.obj("jsonrpc" -> s("2.0"), "id" -> id,
    "error" -> Json.obj("code" -> Json.num(code), "message" -> s(message)))

  val statusTool: Json = Json.obj("name" -> s("status"),
    "description" -> s("The gateway's state: the model loaded, generations running, MLX's memory, the machine's room"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj()))

  val lessonsTool: Json = Json.obj("name" -> s("lessons"),
    "description" -> s("Lessons the gateway learned from the agent's work: mistakes and what worked, with counts"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj()))

  val lessonsAddTool: Json = Json.obj("name" -> s("lessons_add"),
    "description" -> s("Add a lesson to the store. `constraints` (optional): decode constraints — " +
      "[{\"kind\": \"forbidden_text\", \"text\": \"...\"}] (the whole text, in any spelling) or " +
      "[{\"kind\": \"forbidden_tokens\", \"tokens\": [ids]}] — the model cannot generate them while the lesson is Active"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj(
      "rule" -> Json.obj("type" -> s("string"), "description" -> s("The lesson rule")),
      "scope" -> Json.obj("type" -> s("string"), "description" -> s("project or global")),
      "signals" -> Json.obj("type" -> s("array"), "items" -> Json.obj("type" -> s("string"))),
      "source" -> Json.obj("type" -> s("object")),
      "constraints" -> Json.obj("type" -> s("array"), "items" -> Json.obj("type" -> s("object")),
        "description" -> s("Decode constraints: forbidden_text {text}, forbidden_sequence {tokens: [ids]} " +
          "or forbidden_tokens {tokens: [ids]}")))))

  val lessonsProposeTool: Json = Json.obj("name" -> s("lessons_propose"),
    "description" -> s("Propose a lesson, stored `Proposed` (hits 0): of scope `global`, agents are told it at once. " +
      "`constraints` (optional): decode constraints — " +
      "[{\"kind\": \"forbidden_text\", \"text\": \"...\"}] — they reach generation only after the owner approves " +
      "(lessons_approve) or declines (lessons_reject)"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj(
      "rule" -> Json.obj("type" -> s("string"), "description" -> s("The lesson rule")),
      "scope" -> Json.obj("type" -> s("string"), "description" -> s("project or global")),
      "signals" -> Json.obj("type" -> s("array"), "items" -> Json.obj("type" -> s("string"))),
      "source" -> Json.obj("type" -> s("object")),
      "constraints" -> Json.obj("type" -> s("array"), "items" -> Json.obj("type" -> s("object")),
        "description" -> s("Decode constraints: forbidden_text {text} or forbidden_tokens {tokens: [ids]}")))))

  val lessonsApproveTool: Json = Json.obj("name" -> s("lessons_approve"),
    "description" -> s("Approve a proposal: `Proposed` becomes `Active` (its constraints go live on the next " +
      "request). A lesson that is not Proposed is untouched"),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("id")),
      "properties" -> Json.obj(
        "id" -> Json.obj("type" -> s("string")))))

  val lessonsRejectTool: Json = Json.obj("name" -> s("lessons_reject"),
    "description" -> s("Decline a proposal: `Proposed` becomes `Retired` (kept for history, never applied). " +
      "A lesson that is not Proposed is untouched"),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("id"), s("reason")),
      "properties" -> Json.obj(
        "id" -> Json.obj("type" -> s("string")),
        "reason" -> Json.obj("type" -> s("string"), "description" -> s("Why the proposal is declined")))))

  val lessonsConfirmTool: Json = Json.obj("name" -> s("lessons_confirm"),
    "description" -> s("Confirm or deny a lesson (updates hits, helpful, confidence)"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj(
      "id" -> Json.obj("type" -> s("string")),
      "helpful" -> Json.obj("type" -> s("boolean")))))

  val lessonsRemoveTool: Json = Json.obj("name" -> s("lessons_remove"),
    "description" -> s("Remove a lesson from the store"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj(
      "id" -> Json.obj("type" -> s("string")))))

  val lessonsReviewTool: Json = Json.obj("name" -> s("lessons_review"),
    "description" -> s("Lessons needing review: NeedsReview, stale (confidence under 0.3), or harmful > helpful"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj()))

  val lessonsRefineTool: Json = Json.obj("name" -> s("lessons_refine"),
    "description" -> s("Refine a lesson's wording (same id, confidence kept)"),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("id"), s("rule"), s("reason")),
      "properties" -> Json.obj(
        "id" -> Json.obj("type" -> s("string")),
        "rule" -> Json.obj("type" -> s("string"), "description" -> s("The new rule text")),
        "reason" -> Json.obj("type" -> s("string"), "description" -> s("Why the wording changed")))))

  val lessonsReplaceTool: Json = Json.obj("name" -> s("lessons_replace"),
    "description" -> s("Replace a lesson with a new one (old becomes Superseded, history kept)"),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("id"), s("rule"), s("scope"), s("reason")),
      "properties" -> Json.obj(
        "id" -> Json.obj("type" -> s("string")),
        "rule" -> Json.obj("type" -> s("string"), "description" -> s("The new rule text")),
        "scope" -> Json.obj("type" -> s("string"), "description" -> s("project or global")),
        "reason" -> Json.obj("type" -> s("string"), "description" -> s("Why the lesson is replaced")))))

  val lessonsRetireTool: Json = Json.obj("name" -> s("lessons_retire"),
    "description" -> s("Retire a lesson (soft delete — kept for history, not applied)"),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("id"), s("reason")),
      "properties" -> Json.obj(
        "id" -> Json.obj("type" -> s("string")),
        "reason" -> Json.obj("type" -> s("string"), "description" -> s("Why the lesson is retired")))))

  val lessonsMergeTool: Json = Json.obj("name" -> s("lessons_merge"),
    "description" -> s("Merge several lessons into one (all inputs become Superseded)"),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("ids"), s("rule"), s("scope"), s("reason")),
      "properties" -> Json.obj(
        "ids" -> Json.obj("type" -> s("array"), "items" -> Json.obj("type" -> s("string"))),
        "rule" -> Json.obj("type" -> s("string"), "description" -> s("The merged rule text")),
        "scope" -> Json.obj("type" -> s("string"), "description" -> s("project or global")),
        "reason" -> Json.obj("type" -> s("string"), "description" -> s("Why the lessons are merged")))))

  val workshopCreateTool: Json = Json.obj("name" -> s("workshop_create"),
    "description" -> s("Make a new model from one the gateway has, then use it by its id. kind=derive: its layers applied " +
      "as `layers` says (pairs | repeat:A-B:N | 0,1,1,2…), a model local/<name>, also weft/local/<name>. kind=program: " +
      "`source` is Scala text of `class <Name>(config: String) extends weft.models.LmFamily` (delegate to " +
      "LmFamily.builtin(config)), run on okay-weft: weft/local/<name>. kind=train: LoRA from `examples` " +
      "[{prompt, answer}] (epochs, rank): the model <from>+<name>. Runs in the background: poll workshop_jobs."),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("kind"), s("name"), s("from")),
      "properties" -> Json.obj("kind" -> Json.obj("type" -> s("string"), "enum" -> Json.arr(s("derive"), s("program"), s("train"))),
        "name" -> Json.obj("type" -> s("string")), "from" -> Json.obj("type" -> s("string")),
        "layers" -> Json.obj("type" -> s("string")), "source" -> Json.obj("type" -> s("string")),
        "examples" -> Json.obj("type" -> s("array"), "items" -> Json.obj("type" -> s("object"))),
        "epochs" -> Json.obj("type" -> s("integer")), "rank" -> Json.obj("type" -> s("integer")))))

  val pleTrainTool: Json = Json.obj("name" -> s("ple_train"),
    "description" -> s("Teach the loaded Qwen4 a text: a folder (its text files), files or a text, trained into the " +
      "model's own PLE rows beside the requests. preset=memorize (the default): asked to go on, it says the text's own " +
      "lines; manner: its voice, not its lines. Done (poll ple_jobs, 10-30 minutes for tens of KB), use the model " +
      "<repo>+<name>; the plain model and it run at once. stop=true stops a job and keeps what it learned."),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("name")),
      "properties" -> Json.obj("name" -> Json.obj("type" -> s("string"), "description" -> s("the adapter's name")),
        "folder" -> Json.obj("type" -> s("string"), "description" -> s("an absolute path")),
        "files" -> Json.obj("type" -> s("array"), "items" -> Json.obj("type" -> s("string"))),
        "text" -> Json.obj("type" -> s("string")),
        "preset" -> Json.obj("type" -> s("string"), "enum" -> Json.arr(s("memorize"), s("manner"))),
        "stop" -> Json.obj("type" -> s("boolean")))))

  val pleJobsTool: Json = Json.obj("name" -> s("ple_jobs"),
    "description" -> s("The text being taught (steps, losses, the held-out loss before and after) and the taught ones there"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj()))

  val pleForgetTool: Json = Json.obj("name" -> s("ple_forget"),
    "description" -> s("Take a taught text away (its PLE rows): the model <repo>+<name> is gone"),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("name")),
      "properties" -> Json.obj("name" -> Json.obj("type" -> s("string")))))

  val workshopJobsTool: Json = Json.obj("name" -> s("workshop_jobs"),
    "description" -> s("The workshop's jobs: status (running, done, failed), the model ids a done job made, the log's tail"),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj()))

  def route[R[_]](req: Request, status: () => Json, lessons: () => Json)(using In[Events.Gauge, R], In[Clock, R],
    In[Http, R]): Unit ! R =
    if req.method != "POST" then Http.respond[R](405, "text/plain", "POST JSON-RPC to /mcp")
    else
      val m = try Json.fromText(req.body) catch case _: Exception => Json.Null
      val id = m.field("id").getOrElse(Json.Null)
      val params = m.field("params").getOrElse(Json.obj())
      m.field("method").collect { case Json.Str(x) => x } match
        case Some("initialize") => Http.json[R](200, reply(id, Json.obj(
          "protocolVersion" -> params.field("protocolVersion").getOrElse(s("2025-06-18")),
          "capabilities" -> Json.obj("tools" -> Json.obj(), "extensions" -> Json.obj(Events.Extension -> Json.obj())),
          "serverInfo" -> Json.obj("name" -> s("okay-mlx"), "version" -> s("0.1")))))
        case Some(x) if x.startsWith("notifications/") => Http.respond[R](202, "text/plain", "")
        case Some("ping") => Http.json[R](200, reply(id, Json.obj()))
        case Some("tools/list") => Http.json[R](200, reply(id, Json.obj("tools" -> Json.arr(
          (Vector(statusTool, lessonsTool, lessonsAddTool, lessonsProposeTool, lessonsApproveTool, lessonsRejectTool,
          lessonsConfirmTool, lessonsRemoveTool,
          lessonsReviewTool, lessonsRefineTool, lessonsReplaceTool, lessonsRetireTool, lessonsMergeTool,
          workshopCreateTool, workshopJobsTool, pleTrainTool, pleJobsTool, pleForgetTool, ModelTools.modelsTool, ModelTools.modelRunTool) ++ WorkshopPort.specs ++
          AbilityPort.specs ++ OrganPort.specs)*))))
        case Some("tools/call") =>
          val name = params.field("name").collect { case Json.Str(x) => x }.getOrElse("")
          name match
            case "status" => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
              "type" -> s("text"), "text" -> s(status().render))))))
            case "lessons" => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
              "type" -> s("text"), "text" -> s(lessons().render))))))
            case "lessons_add" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              (for
                rule <- args.field("rule").map(_.string)
                scope <- args.field("scope").map(_.string)
                signals <- args.field("signals").map(_.list.map(_.string))
                source <- args.field("source")
              yield Lessons.add(rule, scope, signals, source,
                args.field("constraints").map(_.list.toVector).getOrElse(Vector.empty))) match
                case Some(lesson) => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                  "type" -> s("text"), "text" -> s(Lessons.Lesson.json(lesson).render))))))
                case None => Http.json[R](200, failure(id, -32602, "rule, scope, signals, source are required"))
            case "lessons_propose" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              (for
                rule <- args.field("rule").map(_.string)
                scope <- args.field("scope").map(_.string)
                signals <- args.field("signals").map(_.list.map(_.string))
                source <- args.field("source")
              yield Lessons.propose(rule, scope, signals, source,
                args.field("constraints").map(_.list.toVector).getOrElse(Vector.empty))) match
                case Some(lesson) => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                  "type" -> s("text"), "text" -> s(Lessons.Lesson.json(lesson).render))))))
                case None => Http.json[R](200, failure(id, -32602, "rule, scope, signals, source are required"))
            case "lessons_approve" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              args.field("id").map(_.string) match
                case Some(lid) =>
                  Lessons.approve(lid) match
                    case Some(lesson) => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                      "type" -> s("text"), "text" -> s(Lessons.Lesson.json(lesson).render))))))
                    case None => Http.json[R](200, failure(id, -32602, "lesson not found"))
                case None => Http.json[R](200, failure(id, -32602, "id is required"))
            case "lessons_reject" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              (for
                lid <- args.field("id").map(_.string)
                reason <- args.field("reason").map(_.string)
              yield Lessons.reject(lid, reason)) match
                case Some(Some(lesson)) => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                  "type" -> s("text"), "text" -> s(Lessons.Lesson.json(lesson).render))))))
                case Some(None) => Http.json[R](200, failure(id, -32602, "lesson not found"))
                case None => Http.json[R](200, failure(id, -32602, "id and reason are required"))
            case "lessons_confirm" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              (for
                lid <- args.field("id").map(_.string)
                helpful <- args.field("helpful").map(_.boolean)
              yield Lessons.confirm(lid, helpful)) match
                case Some(Some(lesson)) => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                  "type" -> s("text"), "text" -> s(Lessons.Lesson.json(lesson).render))))))
                case Some(None) => Http.json[R](200, failure(id, -32602, "lesson not found"))
                case None => Http.json[R](200, failure(id, -32602, "id and helpful are required"))
            case "lessons_remove" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              args.field("id").map(_.string) match
                case Some(lid) =>
                  val removed = Lessons.remove(lid)
                  val content = if removed then """{"removed":true}""" else s"""{"error":"lesson $lid not found"}"""
                  Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                    "type" -> s("text"), "text" -> s(content))))))
                case None => Http.json[R](200, failure(id, -32602, "id is required"))
            case "lessons_review" =>
              Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                "type" -> s("text"), "text" -> s(Lessons.json(Lessons.review()).render))))))
            case "lessons_refine" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              (for
                lid <- args.field("id").map(_.string)
                rule <- args.field("rule").map(_.string)
                reason <- args.field("reason").map(_.string)
              yield Lessons.refine(lid, rule, reason)) match
                case Some(Some(lesson)) => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                  "type" -> s("text"), "text" -> s(Lessons.Lesson.json(lesson).render))))))
                case Some(None) => Http.json[R](200, failure(id, -32602, "lesson not found"))
                case None => Http.json[R](200, failure(id, -32602, "id, rule and reason are required"))
            case "lessons_replace" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              val lid = args.field("id").map(_.string)
              val rule = args.field("rule").map(_.string)
              val scope = args.field("scope").map(_.string)
              val reason = args.field("reason").map(_.string)
              (lid, rule, scope, reason) match
                case (Some(i), Some(r), Some(sc), Some(re)) =>
                  Lessons.replace(i, r, sc, re) match
                    case Some(pair) =>
                      val (superseded, newLesson) = pair
                      Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                        "type" -> s("text"), "text" -> s(Json.obj("superseded" -> Lessons.Lesson.json(superseded),
                          "lesson" -> Lessons.Lesson.json(newLesson)).render))))))
                    case None => Http.json[R](200, failure(id, -32602, "lesson not found"))
                case _ => Http.json[R](200, failure(id, -32602, "id, rule, scope and reason are required"))
            case "lessons_retire" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              (for
                lid <- args.field("id").map(_.string)
                reason <- args.field("reason").map(_.string)
              yield Lessons.retire(lid, reason)) match
                case Some(Some(lesson)) => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                  "type" -> s("text"), "text" -> s(Lessons.Lesson.json(lesson).render))))))
                case Some(None) => Http.json[R](200, failure(id, -32602, "lesson not found"))
                case None => Http.json[R](200, failure(id, -32602, "id and reason are required"))
            case "lessons_merge" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              val ids = args.field("ids").map(_.list.map(_.string))
              val rule = args.field("rule").map(_.string)
              val scope = args.field("scope").map(_.string)
              val reason = args.field("reason").map(_.string)
              (ids, rule, scope, reason) match
                case (Some(is), Some(r), Some(sc), Some(re)) =>
                  Lessons.merge(is, r, sc, re) match
                    case Some(pair) =>
                      val (newLesson, superseded) = pair
                      Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
                        "type" -> s("text"), "text" -> s(Json.obj("lesson" -> Lessons.Lesson.json(newLesson),
                          "superseded" -> Json.Arr(superseded.map(Lessons.Lesson.json(_)))).render))))))
                    case None => Http.json[R](200, failure(id, -32602, "lessons not found"))
                case _ => Http.json[R](200, failure(id, -32602, "ids, rule, scope and reason are required"))
            case "workshop_create" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              val (text, bad) = Workshop.create(args) match
                case Right(job) => (Workshop.started(job).render, false)
                case Left(why) => (why, true)
              Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj("type" -> s("text"), "text" -> s(text))),
                "isError" -> Json.Bool(bad))))
            case "ple_train" | "ple_jobs" | "ple_forget" =>
              val args = params.field("arguments").getOrElse(Json.obj())
              val said: Either[String, String] = name match
                case "ple_jobs" => Right(PleTrain.state.render)
                case "ple_forget" => PleTrain.forget(args.field("name").collect { case Json.Str(x) => x }.getOrElse(""))
                case _ => Option(PleTrain.switching).toRight("this gateway does not serve models")
                  .flatMap(PleTrain.act(_, args)).map(_.render)
              val (text, bad) = said.fold(_ -> true, _ -> false)
              Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj("type" -> s("text"), "text" -> s(text))),
                "isError" -> Json.Bool(bad))))
            case "workshop_jobs" => Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj(
              "type" -> s("text"), "text" -> s(Workshop.json.render))))))
            case "models" | "model_run" =>
              val (text, bad) = if name == "models" then ModelTools.models() else ModelTools.run(params.field("arguments").getOrElse(Json.obj()))
              Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj("type" -> s("text"), "text" -> s(text))),
                "isError" -> Json.Bool(bad))))
            case n if OrganPort.names(n) =>
              val (text, bad) = OrganPort.call(n, params.field("arguments").getOrElse(Json.obj()))
              Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj("type" -> s("text"), "text" -> s(text))),
                "isError" -> Json.Bool(bad))))
            case AbilityPort.Call(answer) =>
              val (text, bad) = answer(params.field("arguments").getOrElse(Json.obj()))
              Http.json[R](200, reply(id, Json.obj(
                "content" -> Json.arr(Json.obj("type" -> s("text"), "text" -> s(text))), "isError" -> Json.Bool(bad))))
            case n if WorkshopPort.names(n) =>
              val (text, bad) = WorkshopPort.call(n, params.field("arguments").getOrElse(Json.obj()))
              Http.json[R](200, reply(id, Json.obj("content" -> Json.arr(Json.obj("type" -> s("text"), "text" -> s(text))),
                "isError" -> Json.Bool(bad))))
            case other => Http.json[R](200, failure(id, -32602, s"unknown tool: $other"))
        case Some("events/list") =>
          Http.json[R](200, reply(id, Json.obj("resultType" -> s("complete"), "events" -> Events.descriptors)))
        case Some("events/stream") =>
          val name = params.field("name").collect { case Json.Str(x) => x }.getOrElse("")
          if !Events.names.contains(name) then
            Http.json[R](200, failure(id, -32602, s"no event type '$name': ${Events.names.mkString(", ")}"))
          else
            val min = params.field("arguments").flatMap(_.field("min_gb")).collect { case Json.Num(n) => n.toDouble }
              .getOrElse(0.0)
            Events.stream[R](Events.Sub(name, min), id)
        case Some(other) => Http.json[R](200, failure(id, -32601, s"Method not found: $other"))
        case None => Http.json[R](400, failure(id, -32600, "not a JSON-RPC request"))
