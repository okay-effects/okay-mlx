package okay.mlx

import okay.effects.json.Json

import java.nio.file.{Files, Path, StandardCopyOption}

/** THE LEARNING IN A PERSON'S HANDS (specs/learning-panel.md): `scripts/learn.sc` run from a panel (the desktop app's,
 * okay-remote's; `/admin/learn`), one run at a time, what each said kept; a rule of the person's own; and by night.
 * A request names a run of this list and nothing of its command.
 *
 * The script: OKAY_MLX_LEARN, else `scripts/learn.sc` of a checkout, as the Workshop finds its own. */
final class Learning(dir: Path, command: Vector[String] => Option[Vector[String]], port: () => Int,
    clock: () => (String, Int) = () => Learning.local(java.util.Date().toString)):
  import Learning.*

  private final case class Run(status: String, started: Long, finished: Long)
  private final case class State(nightly: Boolean, port: Int, night: String, runs: Map[String, Run])

  private val file = dir.resolve("state.json")
  private var process: Option[(String, Process)] = None
  private var stopped = false
  // a run that was going when another process of the gateway wrote this did not end under anybody's eyes
  private var state: State =
    val s = read()
    s.copy(runs = s.runs.map((k, r) => k -> (if r.status == "running" && (s.port == 0 || s.port == port())
      then r.copy(status = "interrupted") else r)))

  private def read(): State = scala.util.Try {
    val j = Json.fromText(Files.readString(file))
    def long(o: Json, k: String) = o.field(k).collect { case Json.Num(n) => n.toLong }.getOrElse(0L)
    State(j.field("nightly").contains(Json.Bool(true)), long(j, "port").toInt, j.field("night").fold("")(_.string),
      j.field("runs").collect { case Json.Obj(fs) => fs.toVector.map((k, r) =>
        k -> Run(r.field("status").fold("")(_.string), long(r, "started"), long(r, "finished"))).toMap }
        .getOrElse(Map.empty))
  }.getOrElse(State(false, 0, "", Map.empty))

  private def keep(s: State): Unit =
    state = s
    Files.createDirectories(dir)
    val beside = dir.resolve("state.json.new")
    Files.writeString(beside, Json.obj("nightly" -> Json.Bool(s.nightly), "port" -> Json.num(s.port),
      "night" -> Json.Str(s.night), "runs" -> Json.Obj(s.runs.toVector.sortBy(_._1).map((k, r) => k -> Json.obj(
        "status" -> Json.Str(r.status), "started" -> Json.num(r.started), "finished" -> Json.num(r.finished))))).render)
    val _ = Files.move(beside, file, StandardCopyOption.REPLACE_EXISTING)

  /** what a panel shows: each run's last time and words, what runs now, whether it is done by night */
  def json: Json = synchronized {
    Json.obj("available" -> Json.Bool(command(Vector.empty).nonEmpty),
      "running" -> process.fold[Json](Json.Null)((k, _) => Json.Str(k)), "nightly" -> Json.Bool(state.nightly),
      "night" -> Json.Str(state.night), "runs" -> Json.Arr(kinds.map(_._1).flatMap(k => state.runs.get(k).map(r =>
        Json.obj("kind" -> Json.Str(k), "status" -> Json.Str(r.status), "started" -> Json.num(r.started),
          "finished" -> Json.num(r.finished), "output" -> Json.Str(said(k, r))))))) }

  private def said(kind: String, r: Run): String =
    def last(name: String, lines: Int) = scala.util.Try(Files.readString(dir.resolve(name))).getOrElse("")
      .linesIterator.toVector.takeRight(lines).mkString("\n").takeRight(12000)
    if r.status == "failed" then last(s"$kind.err", 12) else last(s"$kind.out", 200)

  /** one thing asked: what is to be told of it, or why not */
  def act(body: Json): Either[String, String] =
    def text(k: String) = body.field(k).collect { case Json.Str(s) => s.replaceAll("\\s+", " ").trim }.getOrElse("")
    text("action") match
      case k if kinds.exists(_._1 == k) => start(Vector(k)).map(_ => s"$k started")
      case "stop" => synchronized {
        process.toRight("nothing runs").map { (k, p) => stopped = true; p.destroy(); s"$k stopped" } }
      case "nightly" => synchronized {
        val on = body.field("on").contains(Json.Bool(true))
        // by the gateway it was asked of: another beside it reads the same file
        keep(state.copy(nightly = on, port = port()))
        Right(if on then "every night from now on" else "no more by night") }
      case "teach" =>
        val rule = text("rule")
        if rule.length < 15 || rule.length > 300 then Left("a rule is one sentence, 15 to 300 characters")
        else
          val l = Lessons.add(rule, "global", Vector("person"), Json.obj("by" -> Json.Str("a person, in a panel")))
          Lessons.byPerson(l.id, rule)
          Right(s"${l.id} is told to agents from their next session on")
      case "tell" =>
        val (id, rule) = (text("id"), body.field("rule").fold("")(_.string))
        Lessons.read().find(l => l.id == id && l.rule == rule).toRight("the lesson was changed since: look at it again")
          .map { l => Lessons.byPerson(l.id, l.rule); s"$id is told to agents from their next session on" }
      case _ => Left(s"action: ${kinds.map(_._1).mkString(", ")}, stop, nightly, teach or tell")

  /** these runs one after another, off this thread; one that fails does not stop the next, a person does */
  private def start(ks: Vector[String]): Either[String, Unit] = synchronized {
    if process.nonEmpty then Left(s"${process.get._1} runs already")
    else launch(ks.head).map { p =>
      stopped = false
      val t = Thread(() => follow(ks, p), "okay-mlx-learn")
      t.setDaemon(true); t.start() } }

  private def follow(ks: Vector[String], first: Process): Unit =
    val code = scala.util.Try(first.waitFor()).getOrElse(-1)
    val next = synchronized {
      val r = state.runs(ks.head)
      val status = if stopped then "stopped" else if code == 0 then "done" else "failed"
      keep(state.copy(runs = state.runs.updated(ks.head, r.copy(status = status,
        finished = System.currentTimeMillis()))))
      process = None
      System.err.println(s"[Info] learning: ${ks.head} $status")
      if stopped then None else ks.drop(1).headOption.flatMap(launch(_).toOption) }
    next.foreach(follow(ks.drop(1), _))

  private def launch(kind: String): Either[String, Process] =
    for
      args <- kinds.find(_._1 == kind).map(_._2).toRight(s"no run $kind")
      words <- command(args :+ "--gateway" :+ s"http://127.0.0.1:${port()}")
        .toRight("scripts/learn.sc is not found (OKAY_MLX_LEARN)")
      p <- scala.util.Try {
        Files.createDirectories(dir)
        val b = ProcessBuilder(words*).redirectOutput(dir.resolve(s"$kind.out").toFile)
          .redirectError(dir.resolve(s"$kind.err").toFile)
        b.environment.put("PATH", Weft.toolPath)
        b.start()
      }.toEither.left.map(e => s"$kind not started: ${e.getMessage}")
    yield
      process = Some(kind -> p)
      keep(state.copy(runs = state.runs.updated(kind, Run("running", System.currentTimeMillis(), 0L))))
      System.err.println(s"[Info] learning: $kind")
      p

  /** by night: once a day from three o'clock on, at the first time nobody has asked the model for a while */
  def tick(quiet: => Boolean): Unit = synchronized {
    val (today, hour) = clock()
    val mine = state.nightly && state.port == port()
    if mine && hour >= 3 && state.night != today && process.isEmpty && quiet then
      keep(state.copy(night = today))
      start(Vector("weed", "compose")).left.foreach(e => System.err.println(s"[Warn] learning by night: $e")) }

object Learning:
  /** what may be run, and the script's words for it */
  val kinds: Vector[(String, Vector[String])] = Vector("report" -> Vector("--days", "16"),
    "compose" -> Vector("--compose"), "measure" -> Vector("--measure"), "weed" -> Vector("--measure", "--retire"))

  /** the day and the hour here, of `Tue Dec 29 05:12:02 CET 2026`: Native has no time zones for java.time */
  private[mlx] def local(date: String): (String, Int) =
    (s"${date.substring(4, 10)} ${date.takeRight(4)}", date.substring(11, 13).toInt)

  private def script: Option[Path] =
    val here = Path.of(sys.props.getOrElse("user.dir", ".")).toAbsolutePath
    (sys.env.get("OKAY_MLX_LEARN").map(Path.of(_)).toVector ++ Vector(here.resolve("scripts/learn.sc"),
      Path.of(sys.props("user.home"), "work/my/okay-mlx/scripts/learn.sc"))).find(Files.isRegularFile(_))

  val ofUser: Learning = Learning(Path.of(sys.props("user.home"), ".okay-mlx", "learn"),
    args => script.map(f => Vector("scala-cli", "run", "--server=false", f.toString, "--") ++ args),
    () => ModelTools.port)
