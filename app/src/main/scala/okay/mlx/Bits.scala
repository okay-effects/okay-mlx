package okay.mlx

import _root_.mlx.llm.Sensitivity
import okay.effects.json.Json

import java.nio.file.{Files, Path, StandardOpenOption}

/** WHAT EACH LAYER'S EXPERTS LOSE AT FEWER BITS (`POST /admin/bits`, `GET /admin/bits`), measured on the loaded Qwen4:
 * no second copy of the model, which this machine has no room for. The windows are questions and the model's own
 * answers to them; a layer's number is the mean KL over their answers (mlx-scala's `Sensitivity`).
 *
 * REQUESTS NEVER MEET A SQUEEZED LAYER: a layer is squeezed, one window run and the layer given back in ONE task of the
 * MLX thread, which runs its tasks one at a time. And requests go first: between tasks the job waits until none runs,
 * the machine has room (`OKAY_MLX_BITS_ROOM_GB`, 3) and the model is off hot experts. At the end the model is held
 * against its own first distributions once more (`restored_kl`: 0 but for rounding).
 *
 * A line a layer in `~/.okay-mlx/bits/<model>-<bits>-<the windows' hash>.tsv`: asked again, a job goes on
 * from there. */
object Bits:
  final class Job(val name: String, val bits: Int, val file: Path, val layers: Vector[Int], val windows: Int,
      val planes: Boolean = false):
    val started = System.currentTimeMillis()
    @volatile var status = "running"
    @volatile var done = 0
    @volatile var waitedSeconds = 0L
    @volatile var longestMillis = 0L      // the longest one task held the MLX thread: what a request may wait
    @volatile var restored = Double.NaN
    @volatile var message = ""
    @volatile var stop = false
    @volatile var finished = 0L
    def json: Json = Json.obj("model" -> Json.Str(name), "bits" -> Json.num(bits.toDouble),
      "planes" -> Json.Bool(planes),
      "status" -> Json.Str(status), "layers_done" -> Json.num(done.toDouble), "of" -> Json.num(layers.length.toDouble),
      "windows" -> Json.num(windows.toDouble), "waited_seconds" -> Json.num(waitedSeconds.toDouble),
      "longest_task_ms" -> Json.num(longestMillis.toDouble),
      "restored_kl" -> (if restored.isNaN then Json.Null else Json.num(restored)),
      "file" -> Json.Str(file.toString), "message" -> Json.Str(message),
      "seconds" -> Json.num(((if finished > 0 then finished else System.currentTimeMillis()) - started) / 1000.0))

  @volatile private var last: Option[Job] = None
  def state: Json = Json.obj("job" -> last.fold(Json.Null)(_.json))
  def folder: Path = Path.of(sys.props("user.home"), ".okay-mlx", "bits")
  private def room: Long = (sys.env.get("OKAY_MLX_BITS_ROOM_GB").flatMap(_.toDoubleOption).getOrElse(3.0) * 1e9).toLong

  /** `{"pairs": <a file of {"prompt", "answer"} lines>, "bits": 2, "layers": [..] (all), "planes": false}`, or
   * `{"stop": true}`. `planes`: the high bits of the codes there are, not the weights quantized again */
  def act(sw: Switching, body: Json): Either[String, Json] = synchronized {
    if body.field("stop").contains(Json.Bool(true)) then
      last.filter(_.status == "running").fold(Left("no job is running")) { j => j.stop = true; Right(j.json) }
    else if last.exists(_.status == "running") then Left("a job is running")
    else
      for
        file <- body.field("pairs").collect { case Json.Str(f) => f }.toRight("pairs: a file of {prompt, answer} lines")
        asked <- PleTrain.pairs(Some(file))
        bits = body.field("bits").collect { case Json.Num(n) => n.toInt }.getOrElse(2)
        _ <- Either.cond(Set(2, 3, 4)(bits), (), "bits: 2, 3 or 4")
        planes = body.field("planes").contains(Json.Bool(true))
        _ <- Either.cond(!planes || bits == 2, (), "planes: 2 bits of 4")
        b <- sw.loadedNow
        s <- b.sensitivity
        windows = asked.map(b.chatIds(_, _)).filter((ids, from) => ids.length <= 512 && ids.length - from >= 8)
        _ <- Either.cond(windows.nonEmpty, (), "no pair of 8 answer tokens or more within 512 tokens")
        wanted = body.field("layers").collect { case Json.Arr(xs) =>
            xs.toVector.collect { case Json.Num(n) => n.toInt } }
          .getOrElse((0 until s._2).toVector)
        _ <- Either.cond(wanted.nonEmpty && wanted.forall(l => l >= 0 && l < s._2), (), s"layers: 0..${s._2 - 1}")
      yield
        val hash = windows.foldLeft(17)((h, w) => h * 31 + java.util.Arrays.hashCode(w._1) * 7 + w._2)
        val out = folder.resolve(Bits.file(b.name, bits, planes, hash))
        val job = Job(b.name, bits, out, wanted, windows.length, planes)
        last = Some(job)
        Thread(() => run(job, sw, b, s._1, windows), "bits").start()
        job.json
  }

  /** a measurement's own file: the two ways of the same width never go on in each other's */
  private[mlx] def file(model: String, bits: Int, planes: Boolean, windows: Int): String =
    f"${model.replace('/', '-')}-$bits${if planes then "-planes" else ""}-$windows%08x.tsv"

  /** waited until no request runs, the model is off hot experts and the machine has room, or `stop` */
  private[mlx] def quiet(sw: Switching, b: MlxBackend, stop: => Boolean): Unit =
    while !stop && (sw.runningCount > 0 || b.slots > 0 || Memory.pressure >= 2 || Memory.room < room) do
      Thread.sleep(1000)

  private def await(job: Job, sw: Switching, b: MlxBackend): Unit =
    val t = System.nanoTime()
    quiet(sw, b, job.stop)
    job.waitedSeconds += (System.nanoTime() - t) / 1_000_000_000L

  private def run(job: Job, sw: Switching, b: MlxBackend, s: Sensitivity, windows: Vector[(Array[Int], Int)]): Unit =
    /** one task of the MLX thread, when nobody else wants it */
    def task[A](f: => A): Option[A] =
      await(job, sw, b)
      if job.stop then None
      else
        val t = System.nanoTime()
        Some(try b.training { val t0 = System.nanoTime(); try f finally
          job.longestMillis = math.max(job.longestMillis, (System.nanoTime() - t0) / 1_000_000) }
        catch case e: Throwable => throw IllegalStateException(s"after ${(System.nanoTime() - t) / 1000000} ms: $e"))
    try
      Files.createDirectories(job.file.getParent)
      val have = if !Files.exists(job.file) then Set.empty[Int]
        else Files.readString(job.file).linesIterator.filterNot(_.startsWith("#")).map(_.split('\t')(0).toInt).toSet
      if have.isEmpty then Files.writeString(job.file, "# layer\tkl\tagree\tlogp\tkl's standard error over windows\n")
      job.done = job.layers.count(have)
      val refs = windows.flatMap((ids, from) => task(s.reference(ids, from)))
      for layer <- job.layers if !have(layer) && !job.stop do
        val costs = refs.flatMap(r => task(s.cost(r, layer, job.bits, job.planes)))
        if costs.length == windows.length then
          Files.writeString(job.file, line(layer, costs), StandardOpenOption.APPEND)
          job.done += 1
      if refs.nonEmpty then task(s.cost(refs.head, job.layers.head, 0)).foreach(c => job.restored = c.kl)
      job.status = if job.stop then "stopped" else "done"
    catch case e: Throwable =>
      job.status = "failed"
      job.message = Option(e.getMessage).getOrElse(e.toString)
    finally
      job.finished = System.currentTimeMillis()
      System.err.println(s"[Info] bits: ${job.name} at ${job.bits} ${job.status}: ${job.done} of " +
        s"${job.layers.length} layers, the longest task ${job.longestMillis} ms ${job.message}")

  /** a layer's line: the windows' numbers weighed by their places, and how far the KL differs between windows */
  private[mlx] def line(layer: Int, costs: Vector[Sensitivity.Cost]): String =
    val n = costs.map(_.places).sum.toDouble
    def mean(f: Sensitivity.Cost => Double) = costs.map(c => f(c) * c.places).sum / n
    val m = costs.map(_.kl).sum / costs.length
    val err = if costs.length < 2 then 0.0
      else math.sqrt(costs.map(c => (c.kl - m) * (c.kl - m)).sum / (costs.length - 1) / costs.length)
    f"$layer%d\t${mean(_.kl)}%.6f\t${mean(_.agree)}%.4f\t${mean(_.logp)}%.4f\t$err%.6f\n"
