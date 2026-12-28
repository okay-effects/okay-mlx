package okay.mlx

import java.nio.file.{Files, Path}
import okay.effects.json.Json

/** LESSONS THE GATEWAY LEARNED (the agent's own mistakes and what worked): `~/.config/okay-mlx/lessons.json` (or
 * OKAY_MLX_LESSONS), the shape of `models.json` — a list of lessons, each with its signals, source, counts of how often
 * it was used and confirmed, and a lifecycle status (specs/lesson-revision.md):
 * {{{
 * {"lessons": [
 *   {"id": "L1", "scope": "project", "rule": "Use hooks, not class components",
 *    "signals": ["user_correction", "repeated_edit:src/ui/Button.tsx"],
 *    "source": {"session": "abc123", "turns": [3, 7, 11]},
 *    "added": "2026-12-08", "hits": 12, "helpful": 9, "confidence": 0.85,
 *    "status": "Active", "events": [], "replacedBy": null}
 * ]}
 * }}}
 * A lesson's `status` says whether it is applied: only `Active` lessons are served as "apply these" (the decode port,
 * the prompt, the skill's context); `Superseded` and `Retired` are kept for history but never applied. `events` is the
 * history of WHY a lesson moved (refined, replaced, retired). Old files (no `status`/`events`) read as `Active` with
 * empty events. Read and written by the agent through `/admin/lessons` (Admin.scala) or the MCP tool `lessons`
 * (Events.scala). The gateway only stores and serves; the logic of learning is the agent's (a `/learn` skill). */
object Lessons:
  /** a lesson's place in its life: only `Active` is applied; the rest are kept for history (specs/lesson-revision.md) */
  enum LessonStatus:
    case Proposed, Active, NeedsReview, Superseded, Retired

  object LessonStatus:
    def of(s: String): Option[LessonStatus] = s match
      case "Proposed" => Some(Proposed)
      case "Active" => Some(Active)
      case "NeedsReview" => Some(NeedsReview)
      case "Superseded" => Some(Superseded)
      case "Retired" => Some(Retired)
      case _ => None
    def name(s: LessonStatus): String = s.toString

  /** one change to a lesson's life: WHY it moved (refined, replaced, retired, confirmed) */
  final case class LessonEvent(kind: String, note: String, date: String)

  object LessonEvent:
    def of(j: Json): Option[LessonEvent] =
      for
        kind <- j.field("kind").map(_.string)
        note <- j.field("note").map(_.string)
        date <- j.field("date").map(_.string)
      yield LessonEvent(kind, note, date)
    def json(e: LessonEvent): Json = Json.obj(
      "kind" -> Json.Str(e.kind),
      "note" -> Json.Str(e.note),
      "date" -> Json.Str(e.date)
    )

  final case class Lesson(
    id: String,
    scope: String,
    rule: String,
    signals: Vector[String],
    source: Json,
    added: String,
    hits: Int,
    helpful: Int,
    confidence: Double,
    status: LessonStatus,
    events: Vector[LessonEvent],
    replacedBy: Option[String],
    constraints: Vector[Json]  // decode constraints (specs/decode-port-lessons.md)
  )

  object Lesson:
    def of(j: Json): Option[Lesson] =
      for
        id <- j.field("id").map(_.string)
        scope <- j.field("scope").map(_.string)
        rule <- j.field("rule").map(_.string)
        signals <- j.field("signals").map(_.list.map(_.string))
        source <- j.field("source").orElse(Some(Json.Null)) // none is no reason to lose the lesson
        added <- j.field("added").map(_.string)
        hits <- j.field("hits").map(_.int)
        helpful <- j.field("helpful").map(_.int)
        confidence <- j.field("confidence").map(_.double)
      yield
        // backward compatible: old files have no status/events/replacedBy/constraints → Active, empty, null, empty
        val status = j.field("status").map(_.string).flatMap(LessonStatus.of).getOrElse(LessonStatus.Active)
        val events = j.field("events").map(_.list.flatMap(LessonEvent.of)).getOrElse(Vector.empty)
        val replacedBy = j.field("replacedBy").map(_.string).filter(_.nonEmpty)
        val constraints = j.field("constraints").map(_.list.toVector).getOrElse(Vector.empty)
        Lesson(id, scope, rule, signals, source, added, hits, helpful, confidence, status, events, replacedBy, constraints)

    def json(l: Lesson): Json = Json.obj(
      "id" -> Json.Str(l.id),
      "scope" -> Json.Str(l.scope),
      "rule" -> Json.Str(l.rule),
      "signals" -> Json.Arr(l.signals.map(Json.Str(_))),
      "source" -> l.source,
      "added" -> Json.Str(l.added),
      "hits" -> Json.num(l.hits),
      "helpful" -> Json.num(l.helpful),
      "confidence" -> Json.num(l.confidence),
      "status" -> Json.Str(LessonStatus.name(l.status)),
      "events" -> Json.Arr(l.events.map(LessonEvent.json(_))),
      "replacedBy" -> l.replacedBy.fold(Json.Null: Json)(Json.Str(_)),
      "constraints" -> Json.Arr(l.constraints)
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

  def write(changed: Vector[Lesson]): Unit =
    val f = file
    // since when agents are told these words: what `learn.sc --measure` counts from
    val lessons = changed.map(l => if !told(l) || l.events.exists(e => (e.kind == Told || e.kind == Person)
      && e.note == l.rule) then l
      else l.copy(events = l.events :+ LessonEvent(Told, l.rule, Events.iso(System.currentTimeMillis()))))
    Files.createDirectories(f.getParent)
    val json = Json.obj("lessons" -> Json.Arr(lessons.map(Lesson.json(_))))
    // written beside, then moved over: a crash mid-write must not leave half a file (it is all the lessons)
    val tmp = Files.createTempFile(f.getParent, f.getFileName.toString, ".tmp")
    try
      Files.writeString(tmp, json.render)
      Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(tmp)
    val text = sheet(lessons)
    if !Files.exists(sheetFile) || Files.readString(sheetFile) != text then Files.writeString(sheetFile, text)

  // ── what an agent is told at the start of a session: opencode's `instructions` names this file ──

  /** the file of the lessons told, beside the store: `lessons.md` */
  def sheetFile: Path = file.resolveSibling(file.getFileName.toString.stripSuffix(".json") + ".md")

  /** a lesson told to every agent: for any project, applied or proposed — nobody is asked first (the owner's
   * decision, 2026-12-28), a person withdraws one (okay-remote's Learn, whose `Lessons` writes this file
   * and the sheet alike).
   * What a proposed one forbids the model to write (`constraints`) is not in force until it is approved */
  def told(l: Lesson): Boolean = l.scope == "global" &&
    (l.status == LessonStatus.Active || l.status == LessonStatus.Proposed)
  private val Person = "ApprovedByPerson"
  private val Told = "Told"

  /** the sheet as the store is now, at the gateway's start: the store may have been written by another version */
  def tell(): Unit = lock.synchronized {
    val lessons = read()
    if lessons.nonEmpty then write(lessons) // none may be a file that could not be read
  }

  /** the same lessons give the same text, in the order they came: it stands at the head of a prompt that is cached */
  def sheet(lessons: Vector[Lesson]): String = lessons.filter(told) match
    case Vector() => ""
    case ls => ls.map(l => s"- ${l.rule.replaceAll("\\s+", " ").trim}").mkString(
      "# Lessons from earlier sessions\n\nLearned on this machine from what went wrong. Advice: what the user or the " +
        "project says goes first.\n\n",
      "\n", "\n")

  /** a person's word on these words of a lesson; it is for every project then */
  def byPerson(id: String, rule: String): Unit = lock.synchronized {
    write(read().map(l => if l.id != id || l.rule != rule then l else l.copy(status = LessonStatus.Active,
      scope = "global", events = l.events :+ LessonEvent(Person, rule, Events.iso(System.currentTimeMillis())))))
  }

  /** a model's own proposal in the middle of its work */
  val proposing: weft.abilities.Tool = weft.abilities.Tool("propose_lesson", "When it became clear how a mistake is " +
    "avoided next time, or the user corrects how you work or asks you to remember a rule: propose it as a lesson for " +
    "later sessions.",
    Json.obj("type" -> Json.Str("object"), "required" -> Json.arr(Json.Str("rule"), Json.Str("why")),
      "properties" -> Json.obj(
        "rule" -> Json.obj("type" -> Json.Str("string"), "description" -> Json.Str(
          "one sentence, what to do and when, true beyond this task; no names, keys or data of the user")),
        "why" -> Json.obj("type" -> Json.Str("string"), "description" -> Json.Str("what went wrong here")))),
    args =>
      def text(k: String) = args.field(k).collect { case Json.Str(s) => s.replaceAll("\\s+", " ").trim }.getOrElse("")
      val rule = text("rule")
      if rule.length < 15 || rule.length > 300 then "NOT KEPT: a rule is one sentence, 15 to 300 characters"
      else if read().count(_.status == LessonStatus.Proposed) >= 20 then
        "NOT KEPT: twenty proposed lessons are told already"
      else
        val l = propose(rule, "global", Vector("model"), Json.obj("why" -> Json.Str(text("why").take(400)),
          "client" -> Json.Str(Option(Switching.client.get).getOrElse("?"))))
        if l.status == LessonStatus.Proposed then
          s"${l.id} is told to agents from their next session on; the user can withdraw it in okay-remote, Learn."
        else s"${l.id} is there already (${LessonStatus.name(l.status)}).")

  /** the store's lock: a read, a change and a write are one step (two calls at once lost one of them) */
  private val lock = new Object()

  /** the next id: one past the highest, not `size + 1` (with L1 removed of [L1, L2] the next was L2 again:
   * one id for two lessons, and `remove` dropped both) */
  private def nextId(lessons: Vector[Lesson]): String =
    val highest = lessons.flatMap(l => l.id.stripPrefix("L").toIntOption).maxOption.getOrElse(0)
    s"L${highest + 1}"

  def add(rule: String, scope: String, signals: Vector[String], source: Json,
      constraints: Vector[Json] = Vector.empty): Lesson = lock.synchronized {
    val lessons = read()
    // dedupe: if a lesson with the same rule text exists, update its signals and source instead of adding a duplicate
    lessons.find(_.rule == rule) match
      case Some(existing) =>
        val updated = existing.copy(
          signals = (existing.signals ++ signals).distinct,
          source = source,  // latest source wins
          hits = existing.hits + 1,  // it was "used" again
          // constraints: given ones win, absent keeps the old (an add without constraints does not erase them)
          constraints = if constraints.nonEmpty then constraints else existing.constraints
        )
        val updatedLessons = lessons.map(l => if l.id == existing.id then updated else l)
        write(updatedLessons)
        updated
      case None =>
        val id = nextId(lessons)
        val now = System.currentTimeMillis()
        val lesson = Lesson(id, scope, rule, signals, source, Events.iso(now), 1, 0, 0.5,
          LessonStatus.Active, Vector.empty, None, constraints)  // hits starts at 1
        write(lessons :+ lesson)
        lesson
  }

  // ── the approval flow (specs/decode-port-lessons.md D5): a proposal never applies until approved ──

  /** propose: a lesson awaiting the owner's approval — `Proposed`, hits 0, never applied (`applicable` is `Active`
    * only). Dedupe by rule text: an existing `Proposed` lesson with the same rule is updated (signals merged, given
    * constraints win); any other existing lesson is returned untouched — a proposal never downgrades one applied. */
  def propose(rule: String, scope: String, signals: Vector[String], source: Json,
      constraints: Vector[Json] = Vector.empty): Lesson = lock.synchronized {
    val lessons = read()
    lessons.find(_.rule == rule) match
      case Some(existing) if existing.status == LessonStatus.Proposed =>
        val updated = existing.copy(
          signals = (existing.signals ++ signals).distinct,
          source = source,  // latest source wins
          constraints = if constraints.nonEmpty then constraints else existing.constraints
        )
        val updatedLessons = lessons.map(l => if l.id == existing.id then updated else l)
        write(updatedLessons)
        updated
      case Some(existing) => existing  // already applied or withdrawn: a proposal does not touch it
      case None =>
        val id = nextId(lessons)
        val now = System.currentTimeMillis()
        val lesson = Lesson(id, scope, rule, signals, source, Events.iso(now), 0, 0, 0.5,
          LessonStatus.Proposed, Vector.empty, None, constraints)  // hits starts at 0: nothing applied yet
        write(lessons :+ lesson)
        lesson
  }

  /** approve: the owner accepted a proposal — `Proposed` becomes `Active` (its constraints go live on the next
    * request), an `Approved` event records it. A lesson that is not `Proposed` is returned untouched (no-op). */
  def approve(id: String): Option[Lesson] = lock.synchronized {
    val lessons = read()
    val now = Events.iso(System.currentTimeMillis())
    val updated = lessons.map { l =>
      if l.id == id && l.status == LessonStatus.Proposed then
        l.copy(status = LessonStatus.Active, events = l.events :+ LessonEvent("Approved", "owner approved", now))
      else l
    }
    write(updated)
    updated.find(_.id == id)
  }

  /** reject: the owner declined a proposal — `Proposed` becomes `Retired` (kept for history, never applied), a
    * `Rejected` event records the reason. A lesson that is not `Proposed` is returned untouched (no-op). */
  def reject(id: String, reason: String): Option[Lesson] = lock.synchronized {
    val lessons = read()
    val now = Events.iso(System.currentTimeMillis())
    val updated = lessons.map { l =>
      if l.id == id && l.status == LessonStatus.Proposed then
        l.copy(status = LessonStatus.Retired, events = l.events :+ LessonEvent("Rejected", reason, now))
      else l
    }
    write(updated)
    updated.find(_.id == id)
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
    val now = Events.iso(System.currentTimeMillis())
    val kind = if helpful then "Helpful" else "Harmful"
    val updated = lessons.map { l =>
      if l.id == id then
        val newHits = l.hits + 1
        val newHelpful = if helpful then l.helpful + 1 else l.helpful
        val newConfidence = (newHelpful.toDouble / newHits).max(0.1).min(1.0)
        val event = LessonEvent(kind, s"confirmed $helpful", now)
        l.copy(hits = newHits, helpful = newHelpful, confidence = newConfidence,
          events = l.events :+ event)
      else l
    }
    write(updated)
    updated.find(_.id == id)
  }

  /** the lessons to review: confidence under `min` (a lesson that keeps not helping) OR marked `NeedsReview` — the
   * owner decides to keep, fix or remove them; the store itself never drops a lesson on its own */
  def stale(min: Double = 0.3): Vector[Lesson] =
    read().filter(l => l.confidence < min || l.status == LessonStatus.NeedsReview)

  // ── revision verbs (specs/lesson-revision.md) ──

  /** refine: the same lesson, better wording. The id stays, confidence is NOT reset (same knowledge, worded better).
   * A `Refined` event records the old rule and the reason. */
  def refine(id: String, newRule: String, reason: String): Option[Lesson] = lock.synchronized {
    val lessons = read()
    val now = Events.iso(System.currentTimeMillis())
    val updated = lessons.map { l =>
      if l.id == id then
        val oldRule = l.rule
        val event = LessonEvent("Refined", s"was: $oldRule — $reason", now)
        l.copy(rule = newRule, events = l.events :+ event,
          status = if l.status == LessonStatus.NeedsReview then LessonStatus.Active else l.status)
      else l
    }
    write(updated)
    updated.find(_.id == id)
  }

  /** replace: a NEW lesson supersedes this one. The old lesson becomes `Superseded` (kept for history, not applied),
   * `replacedBy` points to the new id. A `Replaced` event on the old one records the reason and the new id. */
  def replace(id: String, newRule: String, newScope: String, reason: String): Option[(Lesson, Lesson)] = lock.synchronized {
    val lessons = read()
    val now = Events.iso(System.currentTimeMillis())
    lessons.find(_.id == id) match
      case None => None
      case Some(old) =>
        val newId = nextId(lessons)
        // the new lesson starts from the old one's constraints (the owner refines them via refine/add if needed)
        val newLesson = Lesson(newId, newScope, newRule, old.signals, old.source, now, 1, 0, 0.5,
          LessonStatus.Active, Vector.empty, None, old.constraints)
        val event = LessonEvent("Replaced", s"replaced by $newId — $reason", now)
        val superseded = old.copy(status = LessonStatus.Superseded, replacedBy = Some(newId),
          events = old.events :+ event)
        val updated = lessons.map(l => if l.id == id then superseded else l) :+ newLesson
        write(updated)
        Some((superseded, newLesson))
  }

  /** retire: withdraw a lesson (soft delete — kept for history, not applied). A `Retired` event records the reason. */
  def retire(id: String, reason: String): Option[Lesson] = lock.synchronized {
    val lessons = read()
    val now = Events.iso(System.currentTimeMillis())
    val updated = lessons.map { l =>
      if l.id == id then
        val event = LessonEvent("Retired", reason, now)
        l.copy(status = LessonStatus.Retired, events = l.events :+ event)
      else l
    }
    write(updated)
    updated.find(_.id == id)
  }

  /** merge: several lessons become one. A NEW lesson is created from `newRule`; each lesson in `fromIds` becomes
   * `Superseded`, `replacedBy` points to the new one. A `Replaced` event on each records the reason. */
  def merge(fromIds: Vector[String], newRule: String, newScope: String, reason: String): Option[(Lesson, Vector[Lesson])] = lock.synchronized {
    val lessons = read()
    val now = Events.iso(System.currentTimeMillis())
    val existing = fromIds.flatMap(id => lessons.find(_.id == id))
    if existing.isEmpty then None
    else
      val newId = nextId(lessons)
      // the merged lesson's constraints: the union of the inputs' (deduped by their JSON)
      val mergedConstraints = existing.flatMap(_.constraints).distinct
      val newLesson = Lesson(newId, newScope, newRule,
        existing.flatMap(_.signals).distinct, existing.head.source, now, 1, 0, 0.5,
        LessonStatus.Active, Vector.empty, None, mergedConstraints)
      val event = LessonEvent("Replaced", s"merged into $newId — $reason", now)
      val superseded = existing.map(l => l.copy(status = LessonStatus.Superseded, replacedBy = Some(newId),
        events = l.events :+ event))
      val updated = lessons.map(l =>
        if fromIds.contains(l.id) then superseded.find(_.id == l.id).get else l
      ) :+ newLesson
      write(updated)
      Some((newLesson, superseded))
  }

  /** the lessons needing attention: `NeedsReview`, or stale (confidence under `min`), or harmful > helpful with
   * enough samples (at least 3 confirmations). This is the review list the `/learn` skill and the routes show. */
  def review(min: Double = 0.3): Vector[Lesson] =
    read().filter { l =>
      l.status == LessonStatus.NeedsReview ||
      l.confidence < min ||
      (l.hits >= 3 && l.helpful < (l.hits - l.helpful))  // harmful > helpful with enough samples
    }

  /** the lessons that are applied: only `Active`. The decode port, the prompt, the skill's context use this. */
  def applicable: Vector[Lesson] = read().filter(_.status == LessonStatus.Active)

  /** the decode constraints of the applied lessons, parsed with a vocab (specs/decode-port-lessons.md):
   * only `Active` lessons' constraints, in lesson order. The lesson's id is injected into each constraint
   * (the stored JSON does not repeat it). */
  def decodeConstraints(vocab: Vocab): Vector[LessonConstraint] =
    applicable.flatMap { l =>
      l.constraints.flatMap(c => LessonConstraint.of(c, vocab, l.id))
    }

  def json(lessons: Vector[Lesson]): Json = Json.obj("lessons" -> Json.Arr(lessons.map(Lesson.json(_))))