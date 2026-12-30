package okay.mlx

import _root_.mlx.llm.{Beside, Qwen4, Sensitivity}
import okay.effects.json.Json

import java.nio.file.{Files, Path}

/** THE LOADED QWEN4 AGAINST SQUEEZED ONES OF ITS OWN (`POST /admin/against`, `GET /admin/against`) where two do not
 * fit: a squeezed one's experts stay in their files, mapped, and take the model's place for one short task of the MLX
 * thread (mlx-scala's `Qwen4.on`), so no request ever meets them. Every question is answered by the model itself
 * first, then by each squeezed one in its turn: ONE set of experts at a time, for two by turns are read from the disk
 * again and again (0.1 tokens a second, 2026-12-30). All answer greedily, without thinking, by the same plain loop
 * (`Beside`: no drafts); a squeezed one is then held against the model's own answers (`Sensitivity`: the KL, the same
 * picks). Between tasks it waits as `Bits` does: requests first. */
object Against:
  private val slice = 8
  private val window = 512

  /** what one set of experts did; `kl` and `agree` are sums over the places */
  final case class Result(name: String, layers: Vector[Int] = Vector.empty, done: Int = 0, checked: Int = 0,
      right: Int = 0, identical: Int = 0, kl: Double = 0, agree: Double = 0, places: Int = 0, tokens: Int = 0,
      seconds: Double = 0):
    private def per(a: Double, b: Double) = if b > 0 then Json.num(a / b) else Json.Null
    private def int(n: Int) = Json.num(n.toDouble)
    def json: Json = Json.obj("name" -> Json.Str(name), "layers" -> int(layers.length), "done" -> int(done),
      "checked" -> int(checked), "right" -> int(right), "identical" -> int(identical), "kl" -> per(kl, places),
      "agree" -> per(agree, places), "places" -> int(places), "per_second" -> per(tokens, seconds))

  final class Job(val out: Path, val of: Int):
    @volatile var status = "running"
    @volatile var results = Vector.empty[Result]
    @volatile var self = Double.NaN                           // the model against itself at the end: 0 but for rounding
    @volatile var message = ""
    @volatile var stop = false
    def json: Json = Json.obj("status" -> Json.Str(status), "of" -> Json.num(of.toDouble),
      "results" -> Json.Arr(results.map(_.json)), "self_kl" -> (if self.isNaN then Json.Null else Json.num(self)),
      "out" -> Json.Str(out.toString), "message" -> Json.Str(message))

  @volatile private var last: Option[Job] = None
  def state: Json = Json.obj("job" -> last.fold(Json.Null)(_.json))

  /** `{"dirs": [<a squeezed model, or its experts alone>], "questions": <[{"q", "expect": [any is right]}]>,
   * "out": <file>, "limit": 200 (tokens an answer)}`, `out` written after each question;
   * `{"counts": <file>, "calibrate": <pairs>}`: how often each expert is asked over the pairs (`{"prompt", "answer"}`
   * lines), a list a layer; or `{"stop": true}` */
  def act(sw: Switching, body: Json): Either[String, Json] = synchronized {
    def text(k: String) = body.field(k).collect { case Json.Str(v) => v }.toRight(s"$k is wanted")
    def start(job: Job, sw: Switching, b: MlxBackend)(f: => Unit): Json =
      last = Some(job)
      Thread(() => {
        try { f; job.status = "done" }
        catch case e: Throwable =>
          job.status = if job.stop then "stopped" else "failed"
          job.message = Option(e.getMessage).getOrElse(e.toString)
        System.err.println(s"[Info] against: ${job.status} ${job.message}")
      }, "against").start()
      job.json
    if body.field("stop").contains(Json.Bool(true)) then
      last.filter(_.status == "running").fold(Left("no job is running")) { j => j.stop = true; Right(j.json) }
    else if last.exists(_.status == "running") then Left("a job is running")
    else if body.field("counts").nonEmpty then
      for
        out <- text("counts").map(Path.of(_))
        pairs <- text("calibrate").flatMap(f => PleTrain.pairs(Some(f)))
        b <- sw.loadedNow
        model <- b.qwen4
      yield
        val job = Job(out, pairs.length)
        start(job, sw, b)(count(job, sw, b, model, pairs.map(b.chatIds(_, _))))
    else
      for
        dirs <- body.field("dirs").collect { case Json.Arr(xs) if xs.nonEmpty => xs.toVector.collect {
          case Json.Str(d) => Path.of(d) } }.toRight("dirs is wanted")
        file <- text("questions")
        out <- text("out").map(Path.of(_))
        _ <- dirs.find(d => !Files.exists(d.resolve("config.json"))).map(d => s"$d is no model").toLeft(())
        asked <- try Right(questions(Files.readString(Path.of(file)))) catch case e: Exception => Left(s"$file: $e")
        b <- sw.loadedNow
        model <- b.qwen4
      yield
        val limit = body.field("limit").collect { case Json.Num(n) => n.toInt }.getOrElse(200)
        val job = Job(out, asked.length)
        start(job, sw, b)(run(job, sw, b, model, dirs, asked, math.max(1, math.min(1000, limit))))
  }

  private[mlx] def questions(text: String): Vector[(String, Vector[String])] =
    Json.fromText(text).list.toVector.map(q => (q("q").string,
      q.field("expect").fold(Vector.empty[String])(_.list.map(_.string).toVector)))

  /** any of the words is in the answer — and when it has an "Answer:" line, is that line's whole value (emphasis, a
   * thousands' comma and a full stop aside): a right number on the way to a wrong one is not right. With none to look
   * for, not judged */
  private[mlx] def right(answer: String, expect: Vector[String]): Option[Boolean] =
    def plain(t: String) =   // no lookaround in a regex: Scala Native has none
      val s = t.replaceAll("[*`$\\s]", "")
      def thousands(i: Int) = i > 0 && s(i) == ',' && s(i - 1).isDigit && s.slice(i + 1, i + 4).count(_.isDigit) == 3
      s.indices.filterNot(thousands).map(s(_)).mkString.stripSuffix(".")
    val last = answer.linesIterator.map(_.replaceAll("[*#`]", "").trim).filter(_.startsWith("Answer:"))
      .toVector.lastOption
    Option.when(expect.nonEmpty)(last match
      case Some(l) => expect.exists(e => plain(e) == plain(l.stripPrefix("Answer:")))
      case None => expect.exists(e => plain(answer).contains(plain(e))))

  private def tasks(job: Job, sw: Switching, b: MlxBackend): [A] => (() => A) => A = [A] => (f: () => A) =>
    Bits.quiet(sw, b, job.stop)
    if job.stop then throw InterruptedException("stopped")
    b.training(f())

  private def count(job: Job, sw: Switching, b: MlxBackend, model: Qwen4, pairs: Vector[(Array[Int], Int)]): Unit =
    val task = tasks(job, sw, b)
    val counts = Array.fill(model.config.layers)(new Array[Long](model.config.experts))
    for (ids, from) <- pairs if from >= 1 && ids.length > from do
      task(() => model.countPicks(ids.take(math.max(window, from + 1)), from, counts))
    Files.writeString(job.out, Json.Arr(counts.toVector.map(c =>
      Json.Arr(c.toVector.map(n => Json.num(n.toDouble))))).render)

  private def run(job: Job, sw: Switching, b: MlxBackend, model: Qwen4, dirs: Vector[Path],
      asked: Vector[(String, Vector[String])], limit: Int): Unit =
    val task = tasks(job, sw, b)
    val measure = Sensitivity.of(model)
    val rows = Array.fill(asked.length)(Vector.empty[(String, Json)])
    def set(r: Result): Unit = job.results = job.results.init :+ r
    /** all the questions by one set of experts: `on` puts it in place for a task; `after` sees each answer */
    def answers(name: String, layers: Vector[Int], on: [A] => (() => A) => A)(
        after: (Int, Array[Int], Array[Int], Result) => Result): Unit =
      job.results :+= Result(name, layers)
      for ((q, expect), i) <- asked.zipWithIndex do
        val (ids, _) = b.chatIds(q, "")
        val a = task(() => Beside(model, ids, limit, b.stops.contains))
        try
          while !a.done do task(() => on(() => a.steps(slice)))
          val said = b.decode(a.tokens)
          val ok = right(said, expect)
          val r = job.results.last
          val now = r.copy(done = r.done + 1, checked = r.checked + ok.size, right = r.right + ok.count(identity),
            // the first question reads the experts in from the disk: not timed
            tokens = r.tokens + (if i > 0 then a.timed else 0),
            seconds = r.seconds + (if i > 0 then a.nanos / 1e9 else 0))
          rows(i) :+= name -> Json.obj("answer" -> Json.Str(said), "right" -> ok.fold(Json.Null)(Json.Bool(_)),
            "cut" -> Json.Bool(a.tokens.length >= limit), "tokens" -> Json.num(a.tokens.length.toDouble))
          set(after(i, ids, a.tokens, now))
          Files.writeString(job.out, Json.Arr(asked.zip(rows).map { case ((q, _), r) =>
            Json.Obj(("q" -> Json.Str(q)) +: r) }).render)
        finally b.training(a.close())
    val own = Array.fill(asked.length)(Array.empty[Int])
    val refs = Array.fill(asked.length)(Option.empty[Sensitivity.Reference])
    answers("own", Vector.empty, [A] => (f: () => A) => f()) { (i, ids, tokens, r) =>
      own(i) = tokens
      val all = (ids ++ tokens).take(window)
      if all.length > ids.length + 1 then refs(i) = Some(task(() => measure.reference(all, ids.length)))
      r
    }
    refs.flatten.lastOption.foreach(ref => job.self = task(() => measure.cost(ref, 0, 0)).kl)
    for dir <- dirs do
      val o = task(() => model.expertsOf(dir))
      try
        val on = [A] => (f: () => A) => model.on(o)(f())
        answers(dir.getFileName.toString, o.at, on) { (i, _, tokens, r) =>
          val same = r.copy(identical = r.identical + (if tokens.sameElements(own(i)) then 1 else 0))
          refs(i).fold(same) { ref =>
            val c = task(() => on(() => measure.cost(ref, 0, 0)))
            same.copy(kl = r.kl + c.kl * c.places, agree = r.agree + c.agree * c.places, places = r.places + c.places)
          }
        }
      finally b.training(o.close())
