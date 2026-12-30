package okay.mlx

import okay.effects.json.Json

import java.nio.file.{Files, Path}

/** A TEXT TRAINED INTO THE LOADED QWEN4'S PLE ROWS (`POST /admin/ple`, `GET /admin/ple`): the model of the gateway, no
 * second copy loaded. mlx-scala's `PleRows` takes a step on a window of the text's tokens (the loss of each next token,
 * the gradient by the layers down to the n-gram rows read, row-wise Adagrad); only the rows the text reads change. The
 * result is an adapter file, `<adapter>/<org>--<name>.safetensors` (`Adapters.path`) with a `recipe.json`: the model
 * `<repo>+<name>` runs with those rows changed, the weights as they are.
 *
 * Beside the requests: each step is a BATCH chunk on the MLX thread's bulk lane (a person's prompt is read first, the
 * sessions decoding keep their share), and before each the machine's room is looked at — a step waits while the
 * pressure is high or the room under `OKAY_MLX_PLE_ROOM_GB` (1.5). Held-out windows (every tenth, at most eight) are
 * measured before and after: what the job says is their loss, not the trained windows'. One job at a time. */
object PleTrain:
  final class Job(val name: String, val repo: String, val windows: Int, val held: Int, val epochs: Int, val lr: Float):
    val started = System.currentTimeMillis()
    @volatile var status = "running"
    @volatile var steps = 0
    @volatile var trainLoss = Double.NaN      // the mean loss of the last epoch's steps, before each
    @volatile var heldBefore = Double.NaN
    @volatile var heldAfter = Double.NaN
    @volatile var rows = 0
    @volatile var check: Option[(Double, Double)] = None
    @volatile var message = ""
    @volatile var stop = false
    @volatile var finished = 0L
    @volatile var waitedSeconds = 0L
    // GENERALISING: each epoch's losses (trained, held-out windows, the probe), the epoch whose rows are kept
    @volatile var probeBefore = Double.NaN
    @volatile var probeAfter = Double.NaN
    @volatile var best = 0
    @volatile var stoppedEarly = false
    val curve = java.util.concurrent.CopyOnWriteArrayList[(Int, Double, Double, Double)]()
    def json: Json = Json.obj("name" -> Json.Str(name), "model" -> Json.Str(s"$repo+$name"),
      "status" -> Json.Str(status), "windows" -> Json.num(windows.toDouble), "held_out" -> Json.num(held.toDouble),
      "epochs" -> Json.num(epochs.toDouble), "lr" -> Json.num(lr.toDouble),
      "steps" -> Json.num(steps.toDouble), "of" -> Json.num((windows * epochs).toDouble),
      "train_loss" -> num(trainLoss), "held_loss_before" -> num(heldBefore), "held_loss_after" -> num(heldAfter),
      "rows" -> Json.num(rows.toDouble), "waited_seconds" -> Json.num(waitedSeconds.toDouble),
      "check" -> check.fold(Json.Null)((g, m) => Json.obj("slope_by_gradient" -> Json.num(g),
        "slope_measured" -> Json.num(m))),
      "probe_loss_before" -> num(probeBefore), "probe_loss_after" -> num(probeAfter),
      "best_epoch" -> Json.num(best.toDouble), "stopped_early" -> Json.Bool(stoppedEarly),
      "curve" -> Json.Arr(curve.toArray.toVector.map(_.asInstanceOf[(Int, Double, Double, Double)]).map((e, t, h, p) =>
        Json.obj("epoch" -> Json.num(e.toDouble), "train" -> num(t), "held" -> num(h), "probe" -> num(p)))),
      "message" -> Json.Str(message),
      "seconds" -> Json.num(((if finished > 0 then finished else System.currentTimeMillis()) - started) / 1000.0))

  /** what a chat window asks: the window before it follows */
  val ask = "Continue the text of the book, word for word:\n\n"
  private def num(x: Double): Json = if x.isNaN then Json.Null else Json.num(x)
  private val nameOk = "[A-Za-z0-9][A-Za-z0-9._-]*".r
  @volatile private var last: Option[Job] = None
  /** the gateway's models, for the MCP tools (`Events`): set when it serves */
  @volatile var switching: Switching | Null = null

  /** what the tools and `GET /admin/ple` show: the job, and the PLE adapters there */
  def state: Json = Json.obj("job" -> last.fold(Json.Null)(_.json), "made" -> made)


  private def room: Long = (sys.env.get("OKAY_MLX_PLE_ROOM_GB").flatMap(_.toDoubleOption).getOrElse(1.5) * 1e9).toLong

  /** THE PRESETS, a person's words for the numbers: `memorize` — the text's own lines come back when asked to go
   * on (chat windows, lr 0.2, 10 epochs: trained loss 0.09, the lines word for word; 2026-12-29), `manner` — its
   * voice, not its lines (lr 0.05, 5 epochs). A field given beside a preset wins */
  private val presets: Map[String, (Boolean, Float, Int, Int)] =
    Map("memorize" -> (true, 0.2f, 10, 64), "manner" -> (true, 0.05f, 5, 64))

  /** the files a folder holds that are text to learn: by extension, not in hidden or build folders */
  private val textual = Set("md", "markdown", "txt", "rst", "adoc", "org", "tex", "html", "scala", "java", "kt",
    "rs", "ts", "js", "py", "go", "zig", "lean", "pl", "hs", "sql", "json", "yaml", "yml", "toml")
  private val skipped = Set("target", "node_modules", "build", "dist", "out", "vendor")
  private def texts(folder: Path): Vector[Path] =
    val s = Files.walk(folder)
    try s.toArray.toVector.map(_.asInstanceOf[Path]).filter(Files.isRegularFile(_)).filter { p =>
      val rel = folder.relativize(p)
      val parts = (0 until rel.getNameCount).map(rel.getName(_).toString)
      parts.init.forall(d => !d.startsWith(".") && !skipped(d)) && !parts.last.startsWith(".") &&
        textual(parts.last.drop(parts.last.lastIndexOf('.') + 1).toLowerCase)
    }.sortBy(_.toString)
    finally s.close()

  /** at most this much text a job (`OKAY_MLX_PLE_MAX_KB`, 512): a step is seconds, a book of a megabyte hours */
  private def maxBytes: Long = sys.env.get("OKAY_MLX_PLE_MAX_KB").flatMap(_.toLongOption).getOrElse(512L) * 1024

  /** `{"name", "folder" | "files" | "file" | "text" | "texts", "preset" (memorize | manner; memorize),
   * "pairs" (a file, beside the texts or alone), "tokens", "epochs", "lr", "chat" (over the preset's), "check", "eps"}`, or `{"stop": true}` */
  def act(sw: Switching, body: Json): Either[String, Json] = synchronized {
    def str(k: String) = body.field(k).collect { case Json.Str(x) if x.nonEmpty => x }
    def num(k: String) = body.field(k).collect { case Json.Num(n) => n }
    if body.field("stop").contains(Json.Bool(true)) then
      last.filter(_.status == "running").fold(Left("no job is running")) { j => j.stop = true; Right(j.json) }
    else if last.exists(_.status == "running") then Left(s"a job is running: ${last.get.name}")
    else
      for
        name <- str("name").filter(nameOk.matches).toRight("name: letters, digits, . _ - (the adapter's name)")
        preset <- presets.get(str("preset").getOrElse("memorize")).toRight("preset: memorize or manner")
        asked <- pairs(str("pairs"))
        docs <- if asked.nonEmpty && !told.exists(body.field(_).isDefined) then Right(Vector.empty) else documents(body)
        _ <- Either.cond(docs.map(_._2.length.toLong).sum <= maxBytes, (),
          s"${docs.map(_._2.length).sum / 1024} KB of text: at most ${maxBytes / 1024} KB a job (OKAY_MLX_PLE_MAX_KB)")
        b <- sw.loadedNow
        tokens = num("tokens").map(_.toInt).getOrElse(preset._4)
        _ <- Either.cond(tokens >= 8 && tokens <= 512, (), "tokens: 8..512 a window")
        epochs = num("epochs").map(_.toInt).getOrElse(preset._3)
        lr = num("lr").map(_.toFloat).getOrElse(preset._2)
        chat = body.field("chat").collect { case Json.Bool(x) => x }.getOrElse(preset._1)
        decay = num("decay").map(_.toFloat).getOrElse(0f)
        answerOnly = body.field("answer_only").collect { case Json.Bool(x) => x }.getOrElse(chat)
        rows <- b.pleRows(lr, decay, answerOnly)
        probe <- pairs(str("probe"))
        // each document windowed alone: a window never runs from one file into the next
        windows = docs.flatMap { (_, text) =>
          val plain = b.encode(text).grouped(tokens).filter(_.length >= 8).toVector
          // chat: each window the model's answer to "continue" after the window before it, as it will be asked
          if !chat then plain.map(_ -> 1) else plain.sliding(2).collect { case Seq(a, w) =>
            b.chatIds(PleTrain.ask + b.decode(a), b.decode(w)) }.toVector
        } ++ asked.map(b.chatIds(_, _)).filter(_._1.length <= 512)
        _ <- Either.cond(windows.length >= 2, (), "too little: two windows of 8 tokens, or two pairs of at most 512, at least")
        _ <- Either.cond(windows.forall(_._1.length <= 512), (), "a window and its prompt over 512 tokens: fewer tokens")
      yield
        val heldIdx = windows.indices.filter(_ % 10 == 9).take(8).toSet match
          case s if s.isEmpty => Set(windows.length - 1)
          case s => s
        val held = heldIdx.toVector.sorted.map(windows)
        val train = windows.indices.filterNot(heldIdx).map(windows).toVector
        val job = Job(name, b.name, train.length, held.length, epochs, lr)
        last = Some(job)
        val source = str("folder").orElse(str("file")).orElse(str("pairs")).getOrElse(s"${docs.length} text(s)")
        // THE PROBE (`probe`, pairs never trained: questions in other words than the text's): what decides the stop
        val probed = probe.map(b.chatIds(_, _)).filter(_._1.length <= 512)
        Thread(() => run(job, b, rows, train, held, body.field("check").contains(Json.Bool(true)), source,
          num("eps").map(_.toFloat).getOrElse(1f), probed, num("patience").map(_.toInt).getOrElse(2),
          num("harm").map(_.toDouble).getOrElse(0.0)),
          s"ple-$name").start()
        job.json
  }

  private val told = Vector("folder", "files", "file", "text", "texts")

  /** `pairs`: a file of lines `{"prompt", "answer"}` — how a book's questions are read, how its language is written */
  private[mlx] def pairs(file: Option[String]): Either[String, Vector[(String, String)]] =
    file.fold(Right(Vector.empty))(f =>
      try Right(Files.readString(Path.of(f)).linesIterator.filter(_.trim.nonEmpty).map(Json.fromText)
        .map(j => j("prompt").string -> j("answer").string).toVector)
      catch case e: Exception => Left(s"pairs: $f: $e"))

  /** the texts to learn, each with where it came from */
  private def documents(body: Json): Either[String, Vector[(String, String)]] =
    def str(k: String) = body.field(k).collect { case Json.Str(x) if x.nonEmpty => x }
    def strs(k: String) = body.field(k).collect { case Json.Arr(xs) => xs.collect { case Json.Str(x) => x } }
    def read(p: Path): Either[String, (String, String)] =
      if !Files.isRegularFile(p) then Left(s"no such file: $p")
      else try Right(p.toString -> Files.readString(p)) catch case e: Exception => Left(s"$p: not text (${e.getMessage})")
    def all(ps: Vector[Path]) = ps.foldLeft[Either[String, Vector[(String, String)]]](Right(Vector.empty))((acc, p) =>
      acc.flatMap(v => read(p).map(v :+ _)))
    str("folder").map(f => Path.of(f)).map { d =>
      if !Files.isDirectory(d) then Left(s"no such folder: $d")
      else texts(d) match
        case ps if ps.isEmpty => Left(s"$d holds no text files (${textual.toVector.sorted.mkString(" ")})")
        case ps => all(ps)
    }.orElse(strs("files").map(fs => all(fs.map(Path.of(_)))))
      .orElse(str("file").map(f => all(Vector(Path.of(f)))))
      .orElse(str("text").map(t => Right(Vector("text" -> t))))
      .orElse(strs("texts").map(ts => Right(ts.map("text" -> _))))
      .getOrElse(Left("folder, files, file, text, texts or pairs: what to learn"))

  /** the adapter of PLE rows taken away: its folder, with its recipe; a book's program (`BookPort`) stays, no training
   * made it. Only what `PleTrain` made, never while it trains */
  def forget(name: String): Either[String, String] = synchronized {
    if !nameOk.matches(name) then Left("name: letters, digits, . _ -")
    else if last.exists(j => j.status == "running" && j.name == name) then Left(s"$name is training: stop it first")
    else if !Adapters.ple(name) then Left(s"$name is not PLE rows made here")
    else
      clear(Adapters.dir.resolve(name))
      Right(s"$name forgotten")
  }
  /** an adapter's folder emptied and gone; a book's program in it is kept */
  private[mlx] def clear(d: Path): Unit =
    val s = Files.walk(d)
    val all = try s.toArray.toVector.map(_.asInstanceOf[Path]) finally s.close()
    val book = all.filter(_ == d.resolve("book.pl"))
    all.filterNot(f => book.exists(_.startsWith(f))).sortBy(-_.getNameCount).foreach(Files.delete)

  /** the adapters of PLE rows there, with their recipes */
  def made: Json =
    val ds = if !Files.isDirectory(Adapters.dir) then Vector.empty else
      val s = Files.list(Adapters.dir)
      try s.toArray.toVector.map(_.asInstanceOf[Path]).map(_.getFileName.toString).filter(Adapters.ple(_)).sorted
      finally s.close()
    Json.Arr(ds.map(d => Json.obj("name" -> Json.Str(d), "recipe" ->
      (try Json.fromText(Files.readString(Adapters.dir.resolve(d).resolve("recipe.json"))) catch case _: Exception => Json.Null))))

  private def await(job: Job): Unit =
    val t = System.nanoTime()
    while !job.stop && (Memory.pressure >= 2 || Memory.room < room) do Thread.sleep(2000)
    job.waitedSeconds += (System.nanoTime() - t) / 1_000_000_000L

  /** THE TRAINING: each epoch measured on the held-out windows and the probe, the rows of the best epoch kept — by the
   * probe when there is one (held-out windows of the same text fell while hand-written questions got worse: the books
   * session, 2026-12-30), else by the held-out windows; `patience` epochs without a better one and it stops.
   * With a probe, an epoch whose held-out loss is more than `harm` over the loss before training is never kept: the
   * probe better and the text never seen no worse (A, 2026-12-30: probe 3.65 → 2.51 while held-out 3.44 → 4.44,
   * the model's own lines broken) */
  private def run(job: Job, b: MlxBackend, rows: _root_.mlx.llm.PleRows, train: Vector[(Array[Int], Int)],
      held: Vector[(Array[Int], Int)], check: Boolean, source: String, eps: Float,
      probe: Vector[(Array[Int], Int)], patience: Int, harm: Double): Unit =
    def mean(ws: Vector[(Array[Int], Int)]): Double =
      if ws.isEmpty then Double.NaN
      else ws.map { w => await(job); b.training(rows.loss(w._1, w._2)).toDouble }.sum / ws.length
    def judged(h: Double, p: Double): Double = if probe.nonEmpty then p else h
    try
      System.err.println(s"[Info] ple: ${job.name} on ${b.name}: ${train.length} windows, ${held.length} held out, " +
        s"${probe.length} probes")
      job.heldBefore = mean(held)
      job.probeBefore = mean(probe)
      job.curve.add((0, Double.NaN, job.heldBefore, job.probeBefore))
      if check then
        await(job)
        job.check = Some(b.training(rows.check(train.head._1, train.head._2, eps)))
      var bestScore = judged(job.heldBefore, job.probeBefore)
      var bestRows = rows.snapshot()
      var (bestHeld, bestProbe) = (job.heldBefore, job.probeBefore)
      var since = 0
      val rnd = scala.util.Random(1)
      var e = 0
      while e < job.epochs && !job.stop && since < patience do
        e += 1
        var sum = 0.0
        var n = 0
        for w <- rnd.shuffle(train) if !job.stop do
          await(job)
          sum += b.training(rows.step(w._1, w._2))
          n += 1
          job.steps += 1
          job.rows = rows.rows
          job.trainLoss = sum / n
        val (h, p) = (mean(held), mean(probe))
        job.curve.add((e, sum / math.max(n, 1), h, p))
        System.err.println(f"[Info] ple: ${job.name} epoch $e: trained ${sum / math.max(n, 1)}%.3f, held $h%.3f, probe $p%.3f")
        val harmless = probe.isEmpty || held.isEmpty || h <= job.heldBefore + harm
        if harmless && judged(h, p) < bestScore then
          bestScore = judged(h, p); bestRows = rows.snapshot(); bestHeld = h; bestProbe = p; job.best = e; since = 0
        else since += 1
      job.stoppedEarly = since >= patience && e < job.epochs
      rows.restore(bestRows)
      job.heldAfter = bestHeld
      job.probeAfter = bestProbe
      job.rows = rows.rows
      val file = Adapters.path(job.name, b.name)
      if job.best == 0 && !job.stop then
        // no epoch better than none: nothing to keep, no adapter (an empty folder was left, and forget refused it)
        job.status = "done"
        job.message = s"no epoch was better than the model as it is (no harm allowed over ${harm}): nothing kept"
        return
      Files.createDirectories(file.getParent)
      b.training(rows.save(file.toString, Map("from" -> b.name, "source" -> source)))
      Files.writeString(file.getParent.resolve("recipe.json"), Json.obj("kind" -> Json.Str("ple"),
        "from" -> Json.Str(b.name), "source" -> Json.Str(source), "lr" -> Json.num(job.lr.toDouble),
        "epochs" -> Json.num(job.best.toDouble), "steps" -> Json.num(job.steps.toDouble),
        "held_loss_before" -> num(job.heldBefore), "held_loss_after" -> num(job.heldAfter),
        "probe_loss_before" -> num(job.probeBefore), "probe_loss_after" -> num(job.probeAfter)).render)
      job.status = if job.stop then "stopped" else "done"
      job.message = s"${job.rows} rows changed, epoch ${job.best} kept; ask ${b.name}+${job.name}" +
        f" (held-out ${job.heldBefore}%.3f -> ${job.heldAfter}%.3f" +
        (if probe.nonEmpty then f", probe ${job.probeBefore}%.3f -> ${job.probeAfter}%.3f)" else ")")
    catch case e: Throwable =>
      job.status = "failed"
      job.message = Option(e.getMessage).getOrElse(e.toString)
    finally
      job.finished = System.currentTimeMillis()
      System.err.println(s"[Info] ple: ${job.name} ${job.status}: ${job.message}")
