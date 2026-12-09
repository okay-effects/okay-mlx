package okay.mlx

import java.nio.file.{Files, Path}
import okay.effects.json.Json

/** LESSONS THE GATEWAY LEARNED (the agent's own mistakes and what worked): `~/.config/okay-mlx/lessons.json` (or
 * OKAY_MLX_LESSONS), the shape of `models.json` — a list of lessons, each with its signals, source, counts of how often
 * it was used and confirmed:
 * {{{
 * {"lessons": [
 *   {"id": "L1", "scope": "project", "rule": "Use hooks, not class components",
 *    "signals": ["user_correction", "repeated_edit:src/ui/Button.tsx"],
 *    "source": {"session": "abc123", "turns": [3, 7, 11]},
 *    "added": "2026-12-08", "hits": 12, "helpful": 9, "confidence": 0.85}
 * ]}
 * }}}
 * Read and written by the agent through `/admin/lessons` (Admin.scala) or the MCP tool `lessons.list` (Events.scala).
 * The gateway only stores and serves; the logic of learning is the agent's (a `/learn` skill). */
object Lessons:
  final case class Lesson(
    id: String,
    scope: String,
    rule: String,
    signals: Vector[String],
    source: Json,
    added: String,
    hits: Int,
    helpful: Int,
    confidence: Double
  )

  object Lesson:
    def of(j: Json): Option[Lesson] =
      for
        id <- j.field("id").map(_.string)
        scope <- j.field("scope").map(_.string)
        rule <- j.field("rule").map(_.string)
        signals <- j.field("signals").map(_.list.map(_.string))
        source <- j.field("source")
        added <- j.field("added").map(_.string)
        hits <- j.field("hits").map(_.int)
        helpful <- j.field("helpful").map(_.int)
        confidence <- j.field("confidence").map(_.double)
      yield Lesson(id, scope, rule, signals, source, added, hits, helpful, confidence)

    def json(l: Lesson): Json = Json.obj(
      "id" -> Json.Str(l.id),
      "scope" -> Json.Str(l.scope),
      "rule" -> Json.Str(l.rule),
      "signals" -> Json.Arr(l.signals.map(Json.Str(_))),
      "source" -> l.source,
      "added" -> Json.Str(l.added),
      "hits" -> Json.num(l.hits),
      "helpful" -> Json.num(l.helpful),
      "confidence" -> Json.num(l.confidence)
    )

  def file: Path = sys.env.get("OKAY_MLX_LESSONS").map(Path.of(_))
    .orElse(sys.props.get("OKAY_MLX_LESSONS").map(Path.of(_)))
    .getOrElse(Path.of(sys.props("user.home"), ".config", "okay-mlx", "lessons.json"))

  def read(): Vector[Lesson] =
    val f = file
    if !Files.exists(f) then Vector.empty
    else
      try
        Json.fromText(Files.readString(f)).field("lessons").map(_.list.flatMap(Lesson.of)).getOrElse(Vector.empty)
      catch case e: Exception =>
        System.err.println(s"[Warn] $f: ${e.getMessage} — not used")
        Vector.empty

  def write(lessons: Vector[Lesson]): Unit =
    val f = file
    Files.createDirectories(f.getParent)
    val json = Json.obj("lessons" -> Json.Arr(lessons.map(Lesson.json(_))))
    // written beside, then moved over: a crash mid-write must not leave half a file (it is all the lessons)
    val tmp = Files.createTempFile(f.getParent, f.getFileName.toString, ".tmp")
    try
      Files.writeString(tmp, json.render)
      Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(tmp)

  /** the store's lock: a read, a change and a write are one step (two calls at once lost one of them) */
  private val lock = new Object()

  /** the next id: one past the highest, not `size + 1` (with L1 removed of [L1, L2] the next was L2 again:
   * one id for two lessons, and `remove` dropped both) */
  private def nextId(lessons: Vector[Lesson]): String =
    val highest = lessons.flatMap(l => l.id.stripPrefix("L").toIntOption).maxOption.getOrElse(0)
    s"L${highest + 1}"

  def add(rule: String, scope: String, signals: Vector[String], source: Json): Lesson = lock.synchronized {
    val lessons = read()
    // dedupe: if a lesson with the same rule text exists, update its signals and source instead of adding a duplicate
    lessons.find(_.rule == rule) match
      case Some(existing) =>
        val updated = existing.copy(
          signals = (existing.signals ++ signals).distinct,
          source = source,  // latest source wins
          hits = existing.hits + 1  // it was "used" again
        )
        val updatedLessons = lessons.map(l => if l.id == existing.id then updated else l)
        write(updatedLessons)
        updated
      case None =>
        val id = nextId(lessons)
        val now = System.currentTimeMillis()
        val lesson = Lesson(id, scope, rule, signals, source, Events.iso(now), 1, 0, 0.5)  // hits starts at 1
        write(lessons :+ lesson)
        lesson
  }

  def remove(id: String): Boolean = lock.synchronized {
    val lessons = read()
    val filtered = lessons.filterNot(_.id == id)
    if filtered.length == lessons.length then false
    else
      write(filtered)
      true
  }

  def confirm(id: String, helpful: Boolean): Option[Lesson] = lock.synchronized {
    val lessons = read()
    val updated = lessons.map { l =>
      if l.id == id then
        val newHits = l.hits + 1
        val newHelpful = if helpful then l.helpful + 1 else l.helpful
        val newConfidence = (newHelpful.toDouble / newHits).max(0.1).min(1.0)
        l.copy(hits = newHits, helpful = newHelpful, confidence = newConfidence)
      else l
    }
    write(updated)
    updated.find(_.id == id)
  }

  /** the lessons to review: confidence under `min` (a lesson that keeps not helping) — the owner decides to keep,
   * fix or remove them; the store itself never drops a lesson on its own */
  def stale(min: Double = 0.3): Vector[Lesson] = read().filter(_.confidence < min)

  def json(lessons: Vector[Lesson]): Json = Json.obj("lessons" -> Json.Arr(lessons.map(Lesson.json(_))))