package okay.mlx

import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import okay.effects.json.Json

/** WHAT THE MLX THREAD'S TIME GOES TO, kept: every `period` in which it worked, one line of how long it wrote
 * (steps), read prompts (bulk), stood while a session decoding was away writing its token out (away), and had nothing
 * to do; with the tokens read and written, the sessions decoding and the prompts waiting. From it one sees whether a
 * slow hour was reading, clients or memory - the log has each request's time, not whose turn it was. It changes no
 * answer. The lines are in ~/.okay-mlx/timeline.tsv (two files of `maxBytes` at most), a summary by the number of
 * sessions decoding at GET /admin/timeline?minutes=60. OKAY_MLX_TIMELINE=0: not kept */
final class Timeline(file: Path | Null, period: Long = 10_000_000_000L, maxBytes: Long = 8_000_000L):
  import Timeline.Line
  val tokensIn = java.util.concurrent.atomic.AtomicLong()
  val tokensOut = java.util.concurrent.atomic.AtomicLong()
  /** the nanoseconds of prompts read since the start (written on the MLX thread, read by others) */
  @volatile var promptNanos = 0L
  private var from = System.nanoTime()
  private var step = 0L; private var bulk = 0L; private var away = 0L; private var weighted = 0L
  private var steps = 0; private var bulks = 0; private var queued = 0
  private val ring = scala.collection.mutable.ArrayDeque.empty[Line]

  /** time stood with a session decoding away. On the MLX thread, as `took` */
  def stood(nanos: Long): Unit = away += nanos

  /** a task done: the sessions decoding and the prompts waiting as it began */
  def took(isBulk: Boolean, nanos: Long, decoders: Int, waiting: Int, now: Long = System.nanoTime()): Unit =
    if isBulk then { bulk += nanos; promptNanos += nanos; bulks += 1 } else { step += nanos; steps += 1 }
    weighted += nanos * decoders
    queued = math.max(queued, waiting)
    // a period of status reads alone tells nothing: not kept
    if now - from >= period && tokensIn.get == 0 && tokensOut.get == 0 && step + bulk < (now - from) / 50 then
      from = now; step = 0; bulk = 0; away = 0; weighted = 0; steps = 0; bulks = 0; queued = 0
    else if now - from >= period then
      val busy = math.max(1L, step + bulk)
      keep(Line(System.currentTimeMillis() / 1000, (now - from) / 1000000, step / 1000000, bulk / 1000000,
        away / 1000000, steps, bulks, tokensIn.getAndSet(0), tokensOut.getAndSet(0), weighted.toDouble / busy, queued,
        _root_.mlx.Mlx.memoryRoom / 1e9, _root_.mlx.Mlx.memoryPressure))
      from = now; step = 0; bulk = 0; away = 0; weighted = 0; steps = 0; bulks = 0; queued = 0

  private def keep(l: Line): Unit =
    ring.synchronized { ring += l; while ring.size > 8640 do ring.removeHead() }   // a day of work
    if file != null then
      try
        val f = file.nn
        Files.createDirectories(f.getParent)
        if Files.exists(f) && Files.size(f) > maxBytes then
          Files.move(f, f.resolveSibling(f.getFileName.toString + ".old"), StandardCopyOption.REPLACE_EXISTING)
        if !Files.exists(f) then Files.writeString(f, Line.head + "\n")
        Files.writeString(f, l.text + "\n", StandardOpenOption.APPEND)
      catch case e: Exception => System.err.println(s"[Warn] timeline: ${e.getMessage}")

  def since(seconds: Long): Vector[Line] = ring.synchronized(ring.filter(_.at >= seconds).toVector)
  def json(minutes: Int): Json = Timeline.summary(since(System.currentTimeMillis() / 1000 - minutes * 60L), minutes)

object Timeline:
  final case class Line(at: Long, wall: Long, step: Long, bulk: Long, away: Long, steps: Int, bulks: Int,
      in: Long, out: Long, decoders: Double, queued: Int, room: Double, pressure: Int):
    def text: String = Vector(at, wall, step, bulk, away, steps, bulks, in, out, Timeline.round(decoders), queued,
      Timeline.round(room), pressure).mkString("\t")
  object Line:
    val head: String = "at\twall_ms\tstep_ms\tbulk_ms\taway_ms\tsteps\tbulks\ttokens_in\ttokens_out\tdecoders\t" +
      "queued\troom_gb\tpressure"

  private def round(d: Double): Double = math.round(d * 100) / 100.0

  def at: Path | Null =
    if sys.env.get("OKAY_MLX_TIMELINE").contains("0") then null
    else Path.of(sys.props("user.home"), ".okay-mlx", "timeline.tsv")

  /** the lines by the sessions decoding (rounded): the shares of the time and the speeds */
  def summary(lines: Vector[Line], minutes: Int): Json =
    def of(ls: Vector[Line]): Json =
      val wall = math.max(1L, ls.map(_.wall).sum).toDouble
      val (step, bulk, away) = (ls.map(_.step).sum, ls.map(_.bulk).sum, ls.map(_.away).sum)
      def pct(ms: Double) = Json.num(round(100 * ms / wall))
      Json.obj("seconds" -> Json.num(round(wall / 1000)), "writing_pct" -> pct(step.toDouble),
        "reading_pct" -> pct(bulk.toDouble), "away_pct" -> pct(away.toDouble),
        "idle_pct" -> pct(math.max(0.0, wall - step - bulk - away)),
        "tokens_in" -> Json.num(ls.map(_.in).sum.toDouble), "tokens_out" -> Json.num(ls.map(_.out).sum.toDouble),
        "written_a_second" -> Json.num(round(ls.map(_.out).sum * 1000.0 / wall)),
        "written_a_second_of_writing" -> Json.num(round(ls.map(_.out).sum * 1000.0 / math.max(1L, step))),
        "read_a_second_of_reading" -> Json.num(round(ls.map(_.in).sum * 1000.0 / math.max(1L, bulk))),
        "least_room_gb" -> Json.num(if ls.isEmpty then 0.0 else round(ls.map(_.room).min)))
    val by = lines.groupBy(l => math.round(l.decoders).toInt).toVector.sortBy(_._1)
    Json.obj("minutes" -> Json.num(minutes), "all" -> of(lines),
      "by_decoding" -> Json.obj(by.map((n, ls) => n.toString -> of(ls))*))
