package okay.mlx

import _root_.mlx.llm.{Beside, Qwen4, Sensitivity}
import okay.effects.json.Json

import java.nio.file.{Files, Path}

/** QWEN4 AGAINST SQUEEZED ONES OF ITS OWN (`POST /admin/against`, `GET /admin/against`) where two do not fit: the
 * model answers the questions (`"name": "own"`), its answers and distributions are kept here; then a squeezed one is
 * LOADED IN ITS PLACE (`/admin/load`) and asked the same. One set of experts in memory: another beside it, mapped and
 * swapped in for a task (`Qwen4.on`), was read whole from the disk for every token (0.16 a second, 2026-12-30). All
 * answer greedily, without thinking, by the same plain loop (`Beside`: no drafts); a squeezed one is then held against
 * the model's own answers (`Sensitivity`: the KL, the same picks). Between tasks it waits as `Bits` does: requests
 * first. */
object Against:
  private val slice = 8
  private val window = 512

  /** what one set of experts did; `kl` and `agree` are sums over the places */
  final case class Result(name: String, done: Int = 0, checked: Int = 0,
      right: Int = 0, identical: Int = 0, kl: Double = 0, agree: Double = 0, places: Int = 0, tokens: Int = 0,
      seconds: Double = 0):
    private def per(a: Double, b: Double) = if b > 0 then Json.num(a / b) else Json.Null
    private def int(n: Int) = Json.num(n.toDouble)
    def json: Json = Json.obj("name" -> Json.Str(name), "done" -> int(done), "checked" -> int(checked),
      "right" -> int(right), "identical" -> int(identical), "kl" -> per(kl, places),
      "agree" -> per(agree, places), "places" -> int(places), "per_second" -> per(tokens, seconds))

  final class Job(val name: String, val out: Path, val of: Int):
    @volatile var status = "running"
    @volatile var result = Result(name)
    @volatile var self = Double.NaN                           // the model against itself at the end: 0 but for rounding
    @volatile var waited = 0.0                                // seconds, for requests and for room
    @volatile var message = ""
    @volatile var stop = false
    def json: Json = Json.obj("status" -> Json.Str(status), "of" -> Json.num(of.toDouble),
      "result" -> result.json, "self_kl" -> (if self.isNaN then Json.Null else Json.num(self)),
      "waited_seconds" -> Json.num(waited), "out" -> Json.Str(out.toString), "message" -> Json.Str(message))

  /** the model's own answers to these questions, and its distributions along them */
  private final class Own(val asked: Vector[(String, Vector[String])]):
    val answers = Array.fill(asked.length)(Array.empty[Int])
    val refs = Array.fill(asked.length)(Option.empty[Sensitivity.Reference])

  @volatile private var last: Option[Job] = None
  @volatile private var kept: Option[Own] = None
  def state: Json = Json.obj("job" -> last.fold(Json.Null)(_.json))

  /** `{"name": "own" or any other, "questions": <[{"q", "expect": [any is right]}]>, "out": <file>, "limit": 200
   * (tokens an answer)}`: the loaded model asked; "own" is kept, another name is held against it, the same questions.
   * `out` is written after each question.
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
        val job = Job("counts", out, pairs.length)
        start(job, sw, b)(count(job, sw, b, model, pairs.map(b.chatIds(_, _))))
    else
      for
        name <- text("name")
        file <- text("questions")
        out <- text("out").map(Path.of(_))
        asked <- try Right(questions(Files.readString(Path.of(file)))) catch case e: Exception => Left(s"$file: $e")
        own <- if name == "own" then Right(Own(asked))
          else kept.filter(_.asked == asked).toRight("the model's own answers to these questions come first")
        b <- sw.loadedNow
        model <- b.qwen4
      yield
        val limit = body.field("limit").collect { case Json.Num(n) => n.toInt }.getOrElse(200)
        val job = Job(name, out, asked.length)
        if name == "own" then kept = None
        start(job, sw, b)(run(job, sw, b, model, own, math.max(1, math.min(1000, limit))))
  }

  private[mlx] def questions(text: String): Vector[(String, Vector[String])] =
    Json.fromText(text).list.toVector.map(q => (q("q").string,
      q.field("expect").fold(Vector.empty[String])(_.list.map(_.string).toVector)))

  /** any of the words is in the answer — and when it has an "Answer:" line, is that line's whole value (emphasis, a
   * thousands' comma and a full stop aside): a right number on the way to a wrong one is not right. With none to look
   * for, not judged */
  private[mlx] def right(answer: String, expect: Vector[String]): Option[Boolean] =
    def plain(t: String) =   // no lookaround in a regex: Scala Native has none
      val s = t.replaceAll("[*`$\\s]", "").replace('\u2212', '-')
      def thousands(i: Int) = i > 0 && s(i) == ',' && s(i - 1).isDigit && s.slice(i + 1, i + 4).count(_.isDigit) == 3
      s.indices.filterNot(thousands).map(s(_)).mkString.stripSuffix(".")
    val last = answer.linesIterator.map(_.replaceAll("[*#`]", "").trim).filter(_.startsWith("Answer:"))
      .toVector.lastOption
    Option.when(expect.nonEmpty)(last match
      case Some(l) => expect.exists(e => plain(e) == plain(l.stripPrefix("Answer:")))
      case None => expect.exists(e => plain(answer).contains(plain(e))))

  private def tasks(job: Job, sw: Switching, b: MlxBackend): [A] => (() => A) => A = [A] => (f: () => A) =>
    val t = System.nanoTime()
    Bits.quiet(sw, b, job.stop)
    job.waited += (System.nanoTime() - t) / 1e9
    sw.working()
    if job.stop then throw InterruptedException("stopped")
    b.training(f())

  private def count(job: Job, sw: Switching, b: MlxBackend, model: Qwen4, pairs: Vector[(Array[Int], Int)]): Unit =
    val task = tasks(job, sw, b)
    val counts = Array.fill(model.config.layers)(new Array[Long](model.config.experts))
    for (ids, from) <- pairs if from >= 1 && ids.length > from do
      task(() => model.countPicks(ids.take(math.max(window, from + 1)), from, counts))
    Files.writeString(job.out, Json.Arr(counts.toVector.map(c =>
      Json.Arr(c.toVector.map(n => Json.num(n.toDouble))))).render)

  private def run(job: Job, sw: Switching, b: MlxBackend, model: Qwen4, own: Own, limit: Int): Unit =
    val task = tasks(job, sw, b)
    val measure = Sensitivity.of(model)
    var rows = Vector.empty[Json]
    for ((q, expect), i) <- own.asked.zipWithIndex do
      val (ids, _) = b.chatIds(q, "")
      val a = task(() => Beside(model, ids, limit, b.stops.contains))
      try
        while !a.done do task(() => a.steps(slice))
        val said = b.decode(a.tokens)
        val ok = right(said, expect)
        val r = job.result
        val now = r.copy(done = r.done + 1, checked = r.checked + ok.size, right = r.right + ok.count(identity),
          // the first question reads the experts in from the disk: not timed
          tokens = r.tokens + (if i > 0 then a.timed else 0),
          seconds = r.seconds + (if i > 0 then a.nanos / 1e9 else 0))
        job.result =
          if job.name == "own" then
            own.answers(i) = a.tokens
            val all = (ids ++ a.tokens).take(window)
            if all.length > ids.length + 1 then
              own.refs(i) = Some(task(() => measure.reference(all, ids.length)))
            now
          else
            val same = now.copy(identical = r.identical + (if a.tokens.sameElements(own.answers(i)) then 1 else 0))
            own.refs(i).fold(same) { ref =>
              val c = task(() => measure.cost(ref, 0, 0))
              same.copy(kl = r.kl + c.kl * c.places, agree = r.agree + c.agree * c.places,
                places = r.places + c.places) }
        rows :+= Json.obj("q" -> Json.Str(q), "answer" -> Json.Str(said), "right" -> ok.fold(Json.Null)(Json.Bool(_)),
          "cut" -> Json.Bool(a.tokens.length >= limit), "tokens" -> Json.num(a.tokens.length.toDouble))
        Files.writeString(job.out, Json.Arr(rows).render)
      finally b.training(a.close())
    if job.name == "own" then
      own.refs.flatten.lastOption.foreach(ref => job.self = task(() => measure.cost(ref, 0, 0)).kl)
      kept = Some(own)
