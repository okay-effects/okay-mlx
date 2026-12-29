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
    def json: Json = Json.obj("name" -> Json.Str(name), "model" -> Json.Str(s"$repo+$name"),
      "status" -> Json.Str(status), "windows" -> Json.num(windows.toDouble), "held_out" -> Json.num(held.toDouble),
      "epochs" -> Json.num(epochs.toDouble), "lr" -> Json.num(lr.toDouble),
      "steps" -> Json.num(steps.toDouble), "of" -> Json.num((windows * epochs).toDouble),
      "train_loss" -> num(trainLoss), "held_loss_before" -> num(heldBefore), "held_loss_after" -> num(heldAfter),
      "rows" -> Json.num(rows.toDouble), "waited_seconds" -> Json.num(waitedSeconds.toDouble),
      "check" -> check.fold(Json.Null)((g, m) => Json.obj("slope_by_gradient" -> Json.num(g),
        "slope_measured" -> Json.num(m))),
      "message" -> Json.Str(message),
      "seconds" -> Json.num(((if finished > 0 then finished else System.currentTimeMillis()) - started) / 1000.0))

  /** what a chat window asks: the window before it follows */
  val ask = "Continue the text of the book, word for word:\n\n"
  private def num(x: Double): Json = if x.isNaN then Json.Null else Json.num(x)
  private val nameOk = "[A-Za-z0-9][A-Za-z0-9._-]*".r
  @volatile private var last: Option[Job] = None

  def json: Json = last.fold(Json.obj("job" -> Json.Null))(j => Json.obj("job" -> j.json))

  private def room: Long = (sys.env.get("OKAY_MLX_PLE_ROOM_GB").flatMap(_.toDoubleOption).getOrElse(1.5) * 1e9).toLong

  /** `{"name", "file" | "text" | "texts", "tokens" (128), "epochs" (1), "lr" (0.05), "check" (false), "eps" (1),
   * "chat" (false)}`, or
   * `{"stop": true}` */
  def act(sw: Switching, body: Json): Either[String, Json] = synchronized {
    def str(k: String) = body.field(k).collect { case Json.Str(x) if x.nonEmpty => x }
    def int(k: String, d: Int) = body.field(k).collect { case Json.Num(n) => n.toInt }.getOrElse(d)
    if body.field("stop").contains(Json.Bool(true)) then
      last.filter(_.status == "running").fold(Left("no job is running")) { j => j.stop = true; Right(j.json) }
    else if last.exists(_.status == "running") then Left(s"a job is running: ${last.get.name}")
    else
      for
        name <- str("name").filter(nameOk.matches).toRight("name: letters, digits, . _ - (the adapter's name)")
        text <- str("file").map(f => Right(Files.readString(Path.of(f)))).orElse(str("text").map(Right(_)))
          .orElse(body.field("texts").collect { case Json.Arr(xs) => Right(xs.collect { case Json.Str(x) => x }
            .mkString("\n\n")) }).getOrElse(Left("file (a path), text or texts: what to train"))
        b <- sw.loadedNow
        tokens = int("tokens", 128)
        _ <- Either.cond(tokens >= 8 && tokens <= 512, (), "tokens: 8..512 a window")
        epochs = int("epochs", 1)
        lr = body.field("lr").collect { case Json.Num(n) => n.toFloat }.getOrElse(0.05f)
        rows <- b.pleRows(lr)
        ids = b.encode(text)
        plain = ids.grouped(tokens).filter(_.length >= 8).toVector
        chat = body.field("chat").contains(Json.Bool(true))
        // chat: each window the model's answer to "continue" after the window before it, as it will be asked
        windows = if !chat then plain.map(_ -> 1) else plain.sliding(2).collect { case Seq(a, w) =>
          b.chatIds(PleTrain.ask + b.decode(a), b.decode(w)) }.toVector
        _ <- Either.cond(windows.length >= 2, (), s"the text is ${ids.length} tokens: two windows of 8 at least")
        _ <- Either.cond(windows.forall(_._1.length <= 512), (), "a window and its prompt over 512 tokens: fewer tokens")
      yield
        val heldIdx = windows.indices.filter(_ % 10 == 9).take(8).toSet match
          case s if s.isEmpty => Set(windows.length - 1)
          case s => s
        val held = heldIdx.toVector.sorted.map(windows)
        val train = windows.indices.filterNot(heldIdx).map(windows).toVector
        val job = Job(name, b.name, train.length, held.length, epochs, lr)
        last = Some(job)
        Thread(() => run(job, b, rows, train, held, body.field("check").contains(Json.Bool(true)),
          str("file").getOrElse("text"),
          body.field("eps").collect { case Json.Num(x) => x.toFloat }.getOrElse(1f)), s"ple-$name").start()
        job.json
  }

  private def await(job: Job): Unit =
    val t = System.nanoTime()
    while !job.stop && (Memory.pressure >= 2 || Memory.room < room) do Thread.sleep(2000)
    job.waitedSeconds += (System.nanoTime() - t) / 1_000_000_000L

  private def run(job: Job, b: MlxBackend, rows: _root_.mlx.llm.PleRows, train: Vector[(Array[Int], Int)],
      held: Vector[(Array[Int], Int)], check: Boolean, source: String, eps: Float): Unit =
    def heldLoss(): Double =
      held.map { w => await(job); b.training(rows.loss(w._1, w._2)).toDouble }.sum / held.length
    try
      System.err.println(s"[Info] ple: ${job.name} on ${b.name}: ${train.length} windows, ${held.length} held out")
      job.heldBefore = heldLoss()
      if check then
        await(job)
        job.check = Some(b.training(rows.check(train.head._1, train.head._2, eps)))
      val rnd = scala.util.Random(1)
      for e <- 0 until job.epochs if !job.stop do
        var sum = 0.0
        var n = 0
        for w <- rnd.shuffle(train) if !job.stop do
          await(job)
          sum += b.training(rows.step(w._1, w._2))
          n += 1
          job.steps += 1
          job.rows = rows.rows
          job.trainLoss = sum / n
      job.heldAfter = heldLoss()
      val file = Adapters.path(job.name, b.name)
      Files.createDirectories(file.getParent)
      b.training(rows.save(file.toString, Map("from" -> b.name, "source" -> source)))
      Files.writeString(file.getParent.resolve("recipe.json"), Json.obj("kind" -> Json.Str("ple"),
        "from" -> Json.Str(b.name), "source" -> Json.Str(source), "lr" -> Json.num(job.lr.toDouble),
        "epochs" -> Json.num(job.epochs.toDouble), "steps" -> Json.num(job.steps.toDouble),
        "held_loss_before" -> num(job.heldBefore), "held_loss_after" -> num(job.heldAfter)).render)
      job.status = if job.stop then "stopped" else "done"
      job.message = s"${job.rows} rows changed; ask ${b.name}+${job.name}" +
        f" (held-out loss ${job.heldBefore}%.3f -> ${job.heldAfter}%.3f)"
    catch case e: Throwable =>
      job.status = "failed"
      job.message = Option(e.getMessage).getOrElse(e.toString)
    finally
      job.finished = System.currentTimeMillis()
      System.err.println(s"[Info] ple: ${job.name} ${job.status}: ${job.message}")
