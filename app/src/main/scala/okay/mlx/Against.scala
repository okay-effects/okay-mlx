package okay.mlx

import _root_.mlx.llm.{Beside, Picks, Qwen4, Sensitivity}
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
  final class Job(val dir: Path, val out: Path, val of: Int, val limit: Int = 200):
    @volatile var status = "running"
    @volatile var done = 0
    @volatile var layers = Vector.empty[Int]
    @volatile var own, squeezed, checked = 0                  // answers right, of those with an `expect`
    @volatile var identical, places = 0
    @volatile var kl, agree = 0.0                             // sums over the places
    @volatile var ownSeconds, seconds = 0.0
    @volatile var ownTokens, tokens = 0
    @volatile var self = Double.NaN                           // the model against itself at the end: 0 but for rounding
    @volatile var message = ""
    @volatile var stop = false
    /** by how many of a layer's experts stay exact: the KL and the same picks (sums over the places), and the share of
     * the picks that fell on them */
    @volatile var kept = Vector.empty[Job.Kept]
    private def per(a: Double, b: Double) = if b > 0 then Json.num(a / b) else Json.Null
    private def int(n: Int) = Json.num(n.toDouble)
    def json: Json = Json.obj("dir" -> Json.Str(dir.toString), "status" -> Json.Str(status), "done" -> int(done),
      "of" -> int(of), "layers" -> Json.Arr(layers.map(int)), "checked" -> int(checked), "own_right" -> int(own),
      "squeezed_right" -> int(squeezed), "identical" -> int(identical), "places" -> int(places),
      "kl" -> per(kl, places), "agree" -> per(agree, places), "own_per_second" -> per(ownTokens, ownSeconds),
      "squeezed_per_second" -> per(tokens, seconds), "self_kl" -> (if self.isNaN then Json.Null else Json.num(self)),
      "kept" -> Json.Arr(kept.map(k => Json.obj("exact" -> int(k.exact), "kl" -> per(k.kl, places),
        "agree" -> per(k.agree, places), "share" -> Json.num(k.share)))),
      "out" -> Json.Str(out.toString), "message" -> Json.Str(message))

  object Job:
    final case class Kept(exact: Int, kl: Double = 0, agree: Double = 0, share: Double = 0)

  @volatile private var last: Option[Job] = None
  def state: Json = Json.obj("job" -> last.fold(Json.Null)(_.json))

  /** `{"dir": <the squeezed model>, "questions": <[{"q", "expect": [any of these is right]}]>, "out": <file>,
   * "limit": 200 (tokens an answer)}`, or `{"stop": true}`. `out` is written after each question.
   * `"exact": [64, 32], "calibrate": <pairs>`: that many of each layer's experts stay the model's own, the ones it
   * asked most over the pairs (`{"prompt", "answer"}` lines, not of these questions); the squeezed one answers with
   * the first number, the KL is taken with each */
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
        exact = body.field("exact").collect { case Json.Arr(xs) => xs.toVector.collect { case Json.Num(n) => n.toInt } }
          .getOrElse(Vector.empty)
        _ <- Either.cond(exact.forall(k => k > 0 && k < model.config.experts), (),
          "exact: some of the experts, not all")
        pairs <- if exact.isEmpty then Right(Vector.empty)
          else text("calibrate").flatMap(f => PleTrain.pairs(Some(f)))
      yield
        val limit = body.field("limit").collect { case Json.Num(n) => n.toInt }.getOrElse(200)
        val job = Job(dir, out, asked.length, math.max(1, math.min(1000, limit)))
        last = Some(job)
        Thread(() => run(job, sw, b, model, asked, exact, pairs.map(b.chatIds(_, _))), "against").start()
        job.json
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

  private def run(job: Job, sw: Switching, b: MlxBackend, model: Qwen4, asked: Vector[(String, Vector[String])],
      exact: Vector[Int], calibrate: Vector[(Array[Int], Int)]): Unit =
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
      val experts = model.config.experts
      def counts() = Array.fill(model.config.layers)(new Array[Long](experts))
      // whose experts stay: by the pairs; how much of the asking they take: by the answers here
      val (known, met) = (counts(), counts())
      for (ids, from) <- calibrate if ids.length <= 512 && ids.length > from do task(model.countPicks(ids, from, known))
      val stay = exact.map(k => k -> o.at.map(i => i -> Picks.most(known(i), k)).toMap)
      def keep(k: Int) = o.keep(stay.find(_._1 == k).map(_._2).getOrElse(Map.empty), experts)
      stay.headOption.foreach((k, _) => task(keep(k)))
      job.kept = exact.map(Job.Kept(_))
      var rows = Vector.empty[Json]
      for ((q, expect), i) <- asked.zipWithIndex do
        val (ids, _) = b.chatIds(q, "")
        def answer() = task(Beside(model, ids, job.limit, b.stops.contains))
        val own = answer()
        val other = answer()
        try
          while !own.done || !other.done do
            // by turns who goes first: the second finds the pages both use read in
            def a() = if !own.done then task(own.steps(slice))
            def z() = if !other.done then task(model.on(o)(other.steps(slice)))
            if i % 2 == 0 then { a(); z() } else { z(); a() }
          // the first question reads the squeezed layers in from the disk: not timed
          if i > 0 then
            job.ownSeconds += own.nanos / 1e9; job.ownTokens += own.timed
            job.seconds += other.nanos / 1e9; job.tokens += other.timed
          if ids.length + own.tokens.length <= 512 && own.tokens.length >= 2 then
            val ref = task(measure.reference(ids ++ own.tokens, ids.length))
            val c = task(model.on(o)(measure.cost(ref, 0, 0)))
            job.kl += c.kl * c.places; job.agree += c.agree * c.places; job.places += c.places
            if exact.nonEmpty then
              task(model.countPicks(ref.ids, ref.from, met))
              job.kept = job.kept.map { k =>
                val d = if k.exact == exact.head then c
                  else task { keep(k.exact); try model.on(o)(measure.cost(ref, 0, 0)) finally keep(exact.head) }
                val share = stay.find(_._1 == k.exact).get._2.map((l, es) => Picks.share(met(l), es)).sum /
                  o.at.length
                k.copy(kl = k.kl + d.kl * c.places, agree = k.agree + d.agree * c.places, share = share) }
            if i == asked.length - 1 then job.self = task(measure.cost(ref, 0, 0)).kl
          val (x, y) = (b.decode(own.tokens), b.decode(other.tokens))
          if own.tokens.sameElements(other.tokens) then job.identical += 1
          val (r, s) = (right(x, expect), right(y, expect))
          if r.nonEmpty then job.checked += 1
          if r.contains(true) then job.own += 1
          if s.contains(true) then job.squeezed += 1
          rows :+= Json.obj("q" -> Json.Str(q), "own" -> Json.Str(x), "squeezed" -> Json.Str(y),
            "own_right" -> r.fold(Json.Null)(Json.Bool(_)), "squeezed_right" -> s.fold(Json.Null)(Json.Bool(_)),
            "own_cut" -> Json.Bool(own.tokens.length >= job.limit),
            "squeezed_cut" -> Json.Bool(other.tokens.length >= job.limit),
            "own_ms" -> Json.num(own.nanos / 1e6), "own_tokens" -> Json.num(own.timed.toDouble),
            "squeezed_ms" -> Json.num(other.nanos / 1e6), "squeezed_tokens" -> Json.num(other.timed.toDouble))
          Files.writeString(job.out, Json.Arr(rows).render)
          job.done += 1
        finally b.training { own.close(); other.close() }
      job.status = "done"
    catch case e: Throwable =>
      job.status = if job.stop then "stopped" else "failed"
      job.message = Option(e.getMessage).getOrElse(e.toString)
    finally
      if others != null then try b.training(others.nn.close()) catch case _: Throwable => ()
      System.err.println(s"[Info] against: ${job.dir} ${job.status}: ${job.done} of ${job.of} ${job.message}")
