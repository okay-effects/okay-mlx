package okay.mlx

import _root_.mlx.llm.{Beside, Qwen4, Sensitivity}
import okay.effects.json.Json

import java.nio.file.{Files, Path}

/** THE LOADED QWEN4 AGAINST A SQUEEZED ONE OF ITS OWN (`POST /admin/against`, `GET /admin/against`) where two do not
 * fit: the squeezed one's layers stay in its files, mapped, and take their place for one short task of the MLX thread
 * (mlx-scala's `Qwen4.on`), so no request ever meets them. Each question is answered by both, greedily and without
 * thinking, by the same plain loop (`Beside`: no drafts), a few tokens a task, by turns — the speeds are alike to
 * compare; then the squeezed one is held against the other's answer (`Sensitivity`: the KL, the same picks).
 * Between tasks it waits as `Bits` does: requests first. */
object Against:
  private val slice = 8
  final class Job(val dir: Path, val out: Path, val of: Int):
    @volatile var status = "running"
    @volatile var done = 0
    @volatile var layers = Vector.empty[Int]
    @volatile var (own, squeezed, checked) = (0, 0, 0)        // answers right, of those with an `expect`
    @volatile var (identical, places) = (0, 0)
    @volatile var (kl, agree) = (0.0, 0.0)                    // sums over the places
    @volatile var (ownSeconds, ownTokens, seconds, tokens) = (0.0, 0, 0.0, 0)
    @volatile var self = Double.NaN                           // the model against itself at the end: 0 but for rounding
    @volatile var message = ""
    @volatile var stop = false
    private def per(a: Double, b: Double) = if b > 0 then Json.num(a / b) else Json.Null
    private def int(n: Int) = Json.num(n.toDouble)
    def json: Json = Json.obj("dir" -> Json.Str(dir.toString), "status" -> Json.Str(status), "done" -> int(done),
      "of" -> int(of), "layers" -> Json.Arr(layers.map(int)), "checked" -> int(checked), "own_right" -> int(own),
      "squeezed_right" -> int(squeezed), "identical" -> int(identical), "places" -> int(places),
      "kl" -> per(kl, places), "agree" -> per(agree, places), "own_per_second" -> per(ownTokens, ownSeconds),
      "squeezed_per_second" -> per(tokens, seconds), "self_kl" -> (if self.isNaN then Json.Null else Json.num(self)),
      "out" -> Json.Str(out.toString), "message" -> Json.Str(message))

  @volatile private var last: Option[Job] = None
  def state: Json = Json.obj("job" -> last.fold(Json.Null)(_.json))

  /** `{"dir": <the squeezed model>, "questions": <[{"q", "expect": [any of these is right]}]>, "out": <file>}`, or
   * `{"stop": true}` */
  def act(sw: Switching, body: Json): Either[String, Json] = synchronized {
    def text(k: String) = body.field(k).collect { case Json.Str(v) => v }.toRight(s"$k is wanted")
    if body.field("stop").contains(Json.Bool(true)) then
      last.filter(_.status == "running").fold(Left("no job is running")) { j => j.stop = true; Right(j.json) }
    else if last.exists(_.status == "running") then Left("a job is running")
    else
      for
        dir <- text("dir").map(Path.of(_))
        file <- text("questions")
        out <- text("out").map(Path.of(_))
        _ <- Either.cond(Files.exists(dir.resolve("config.json")), (), s"$dir is no model")
        asked <- try Right(questions(Files.readString(Path.of(file)))) catch case e: Exception => Left(s"$file: $e")
        b <- sw.loadedNow
        model <- b.qwen4
      yield
        val job = Job(dir, out, asked.length)
        last = Some(job)
        Thread(() => run(job, sw, b, model, asked), "against").start()
        job.json
  }

  private[mlx] def questions(text: String): Vector[(String, Vector[String])] =
    Json.fromText(text).list.toVector.map(q => (q("q").string,
      q.field("expect").fold(Vector.empty[String])(_.list.map(_.string).toVector)))

  /** any of the words is in the answer; with none to look for, not judged */
  private[mlx] def right(answer: String, expect: Vector[String]): Option[Boolean] =
    Option.when(expect.nonEmpty)(expect.exists(answer.contains))

  private def run(job: Job, sw: Switching, b: MlxBackend, model: Qwen4, asked: Vector[(String, Vector[String])]): Unit =
    def task[A](f: => A): A =
      Bits.quiet(sw, b, job.stop)
      if job.stop then throw InterruptedException("stopped")
      b.training(f)
    val measure = Sensitivity.of(model)
    var others: Qwen4.Others | Null = null
    try
      others = task(model.expertsOf(job.dir))
      val o = others.nn
      job.layers = o.at
      val rows = asked.zipWithIndex.map { case ((q, expect), i) =>
        val (ids, _) = b.chatIds(q, "")
        def answer() = task(Beside(model, ids, 200, b.stops.contains))
        val own = answer()
        val other = answer()
        try
          while !own.done || !other.done do
            if !own.done then task(own.steps(slice))
            if !other.done then task(model.on(o)(other.steps(slice)))
          // the first question reads the squeezed layers in from the disk: not timed
          if i > 0 then
            job.ownSeconds += own.nanos / 1e9; job.ownTokens += own.timed
            job.seconds += other.nanos / 1e9; job.tokens += other.timed
          if ids.length + own.tokens.length <= 512 && own.tokens.length >= 2 then
            val ref = task(measure.reference(ids ++ own.tokens, ids.length))
            val c = task(model.on(o)(measure.cost(ref, 0, 0)))
            job.kl += c.kl * c.places; job.agree += c.agree * c.places; job.places += c.places
            if i == asked.length - 1 then job.self = task(measure.cost(ref, 0, 0)).kl
          val (x, y) = (b.decode(own.tokens), b.decode(other.tokens))
          if own.tokens.sameElements(other.tokens) then job.identical += 1
          val (r, s) = (right(x, expect), right(y, expect))
          if r.nonEmpty then job.checked += 1
          if r.contains(true) then job.own += 1
          if s.contains(true) then job.squeezed += 1
          job.done += 1
          Json.obj("q" -> Json.Str(q), "own" -> Json.Str(x), "squeezed" -> Json.Str(y),
            "own_right" -> r.fold(Json.Null)(Json.Bool(_)), "squeezed_right" -> s.fold(Json.Null)(Json.Bool(_)))
        finally b.training { own.close(); other.close() }
      }
      Files.writeString(job.out, Json.Arr(rows).render)
      job.status = "done"
    catch case e: Throwable =>
      job.status = if job.stop then "stopped" else "failed"
      job.message = Option(e.getMessage).getOrElse(e.toString)
    finally
      if others != null then try b.training(others.nn.close()) catch case _: Throwable => ()
      System.err.println(s"[Info] against: ${job.dir} ${job.status}: ${job.done} of ${job.of} ${job.message}")
