package okay.mlx

import okay.effects.json.Json

/** THE LESSONS STORE: add, remove, confirm; read and written through the admin routes or the MCP tool; the file is
 * the source of truth, no model involved */
class LessonsSuite extends munit.FunSuite:
  import Lessons.*

  val testFile = java.nio.file.Files.createTempFile("lessons-test", ".json")
  val testFileStr = testFile.toString

  override def beforeEach(context: BeforeEach): Unit =
    sys.props("OKAY_MLX_LESSONS") = testFileStr
    java.nio.file.Files.deleteIfExists(testFile)
    java.nio.file.Files.deleteIfExists(sheetFile)

  override def afterAll(): Unit =
    java.nio.file.Files.deleteIfExists(testFile)
    java.nio.file.Files.deleteIfExists(sheetFile)
    sys.props.remove("OKAY_MLX_LESSONS")

  test("add: a lesson with its signals, source, counts at one"):
    val source = Json.obj("session" -> Json.Str("abc123"), "turns" -> Json.Arr(Vector(Json.num(3), Json.num(7))))
    val lesson = add("Use hooks, not class components", "project", Vector("user_correction"), source)
    assertEquals(lesson.id, "L1")
    assertEquals(lesson.scope, "project")
    assertEquals(lesson.rule, "Use hooks, not class components")
    assertEquals(lesson.signals, Vector("user_correction"))
    assertEquals(lesson.hits, 1)  // starts at 1, not 0
    assertEquals(lesson.helpful, 0)
    assertEquals(lesson.confidence, 0.5)

  test("read: the lessons written come back"):
    val source = Json.obj("session" -> Json.Str("def456"))
    add("Rule 1", "project", Vector("sig1"), source)
    add("Rule 2", "global", Vector("sig2"), source)
    val lessons = read()
    assertEquals(lessons.length, 2)
    assertEquals(lessons.head.rule, "Rule 1")
    assertEquals(lessons(1).rule, "Rule 2")

  test("remove: a lesson gone"):
    val source = Json.obj("session" -> Json.Str("ghi789"))
    add("To be removed", "project", Vector("sig"), source)
    val removed = remove("L1")
    assert(removed)
    assertEquals(read().length, 0)

  test("remove: a lesson not found"):
    val removed = remove("L999")
    assert(!removed)

  test("ids are not reused after a removal"):
    add("A", "project", Vector("s1"), Json.obj())
    add("B", "project", Vector("s2"), Json.obj())
    remove("L1")
    val c = add("C", "project", Vector("s3"), Json.obj())
    assertEquals(c.id, "L3")
    assertEquals(read().map(_.id), Vector("L2", "L3"))

  test("parallel adds: none lost, no id twice (dedupe: same rule text updates existing)"):
    val source = Json.obj("session" -> Json.Str("parallel"))
    val threads = Vector.tabulate(8)(i =>
      Thread(() => (1 to 3).foreach(_ => add(s"rule $i", "project", Vector(s"sig$i"), source))))
    threads.foreach(_.start())
    threads.foreach(_.join())
    val lessons = read()
    // dedupe: 8 threads, each adds the same rule 3 times → 8 lessons (one per thread), not 24
    assertEquals(lessons.length, 8)
    assertEquals(lessons.map(_.id).distinct.length, 8)
    // each lesson's hits should be 3 (added 3 times)
    assert(lessons.forall(_.hits == 3))

  test("confirm: hits and helpful count up, confidence follows"):
    val source = Json.obj("session" -> Json.Str("jkl012"))
    add("Test rule", "project", Vector("tool_error"), source)
    val confirmed = confirm("L1", helpful = true)
    assert(confirmed.nonEmpty)
    assertEquals(confirmed.get.hits, 2)  // 1 from add, 1 from confirm
    assertEquals(confirmed.get.helpful, 1)
    assertEquals(confirmed.get.confidence, 0.5)  // 1/2

  test("confirm: not helpful — confidence drops"):
    val source = Json.obj("session" -> Json.Str("mno345"))
    add("Another rule", "project", Vector("repeated_edit"), source)
    val confirmed = confirm("L1", helpful = false)
    assert(confirmed.nonEmpty)
    assertEquals(confirmed.get.hits, 2)  // 1 from add, 1 from confirm
    assertEquals(confirmed.get.helpful, 0)
    assertEquals(confirmed.get.confidence, 0.1)  // clamped to minimum

  test("stale: lessons with confidence under the bar are listed for review"):
    val source = Json.obj("session" -> Json.Str("stale"))
    add("Good rule", "project", Vector("user_correction"), source)
    add("Bad rule", "project", Vector("tool_error"), source)
    // make "Bad rule" stale: confirm it unhelpful twice
    confirm("L2", helpful = false)
    confirm("L2", helpful = false)
    val stale = Lessons.stale()
    assertEquals(stale.map(_.id), Vector("L2"))
    assert(stale.head.confidence < 0.3)

  test("closed loop: add → apply (confirm helpful) → confidence rises"):
    val source = Json.obj("session" -> Json.Str("loop"))
    val lesson = add("Use type annotations", "project", Vector("tool_error"), source)
    assertEquals(lesson.confidence, 0.5)  // starts at 0.5
    // apply it: confirm helpful twice
    confirm(lesson.id, helpful = true)
    val confirmed = confirm(lesson.id, helpful = true)
    assert(confirmed.nonEmpty)
    assertEquals(confirmed.get.hits, 3)  // 1 from add, 2 from confirm
    assertEquals(confirmed.get.helpful, 2)
    assertEquals(confirmed.get.confidence, 2.0 / 3.0)  // 0.666...

  test("json: the lessons render as the file's shape"):
    val lessons = Vector(
      Lesson("L1", "project", "Rule 1", Vector("sig1"), Json.obj("session" -> Json.Str("abc")), "2026-12-08", 5, 3, 0.6,
        LessonStatus.Active, Vector.empty, None, Vector.empty),
      Lesson("L2", "global", "Rule 2", Vector("sig2"), Json.obj("session" -> Json.Str("def")), "2026-12-09", 2, 2, 1.0,
        LessonStatus.Active, Vector.empty, None, Vector.empty)
    )
    val rendered = json(lessons)
    val parsed = Json.fromText(rendered.render)
    assertEquals(parsed.field("lessons").map(_.list.length), Some(2))

  test("lifecycle: a new lesson is Active"):
    val source = Json.obj("session" -> Json.Str("lc"))
    val lesson = add("Test lifecycle", "project", Vector("sig"), source)
    assertEquals(lesson.status, LessonStatus.Active)
    assertEquals(lesson.events, Vector.empty)
    assertEquals(lesson.replacedBy, None)

  test("lifecycle: confirm records an event"):
    val source = Json.obj("session" -> Json.Str("lc2"))
    add("Test event", "project", Vector("sig"), source)
    val confirmed = confirm("L1", helpful = true)
    assert(confirmed.nonEmpty)
    assertEquals(confirmed.get.events.length, 1)
    assertEquals(confirmed.get.events.head.kind, "Helpful")
    val confirmed2 = confirm("L1", helpful = false)
    assert(confirmed2.nonEmpty)
    assertEquals(confirmed2.get.events.length, 2)
    assertEquals(confirmed2.get.events.last.kind, "Harmful")

  test("lifecycle: old file (no status/events) reads as Active with empty events"):
    // write a file in the OLD shape (no status, events, replacedBy)
    val oldJson = """{"lessons": [
      |  {"id": "L1", "scope": "project", "rule": "Old rule", "signals": ["sig"],
      |   "source": {"session": "abc"}, "added": "2026-12-08", "hits": 5, "helpful": 3, "confidence": 0.6}
      |]}""".stripMargin
    java.nio.file.Files.writeString(testFile, oldJson)
    val lessons = read()
    assertEquals(lessons.length, 1)
    assertEquals(lessons.head.status, LessonStatus.Active)
    assertEquals(lessons.head.events, Vector.empty)
    assertEquals(lessons.head.replacedBy, None)

  test("lifecycle: stale includes NeedsReview lessons"):
    val source = Json.obj("session" -> Json.Str("stale2"))
    add("Good rule", "project", Vector("sig"), source)
    add("Review rule", "project", Vector("sig"), source)
    // mark L2 as NeedsReview by writing it directly (the verb comes in R2)
    val lessons = read()
    val updated = lessons.map(l => if l.id == "L2" then l.copy(status = LessonStatus.NeedsReview) else l)
    write(updated)
    val stale = Lessons.stale()
    assert(stale.exists(_.id == "L2"))

  test("refine: the same id, new rule, confidence kept, a Refined event"):
    val source = Json.obj("session" -> Json.Str("refine"))
    add("Old wording", "project", Vector("sig"), source)
    confirm("L1", helpful = true)  // confidence 0.5 → some history
    val refined = refine("L1", "New wording", "tightened")
    assert(refined.nonEmpty)
    assertEquals(refined.get.id, "L1")  // same id
    assertEquals(refined.get.rule, "New wording")
    assertEquals(refined.get.confidence, 0.5)  // not reset (it was 0.5 from 1/2)
    assert(refined.get.events.exists(_.kind == "Refined"))
    assert(refined.get.events.last.note.contains("Old wording"))

  test("refine: brings a NeedsReview lesson back to Active"):
    val source = Json.obj("session" -> Json.Str("refine2"))
    add("Rule", "project", Vector("sig"), source)
    // mark as NeedsReview
    val lessons = read()
    write(lessons.map(l => if l.id == "L1" then l.copy(status = LessonStatus.NeedsReview) else l))
    val refined = refine("L1", "Better rule", "fixed")
    assert(refined.nonEmpty)
    assertEquals(refined.get.status, LessonStatus.Active)

  test("replace: a new lesson supersedes the old, old kept as Superseded"):
    val source = Json.obj("session" -> Json.Str("replace"))
    add("Old rule", "project", Vector("sig"), source)
    val result = replace("L1", "New rule", "global", "better scope")
    assert(result.nonEmpty)
    val (superseded, newLesson) = result.get
    assertEquals(superseded.id, "L1")
    assertEquals(superseded.status, LessonStatus.Superseded)
    assertEquals(superseded.replacedBy, Some("L2"))
    assert(superseded.events.exists(_.kind == "Replaced"))
    assertEquals(newLesson.id, "L2")
    assertEquals(newLesson.status, LessonStatus.Active)
    assertEquals(newLesson.rule, "New rule")
    // the old one is still in the file (history)
    assertEquals(read().length, 2)
    assertEquals(read().find(_.id == "L1").map(_.status), Some(LessonStatus.Superseded))

  test("retire: the lesson becomes Retired, kept for history"):
    val source = Json.obj("session" -> Json.Str("retire"))
    add("To retire", "project", Vector("sig"), source)
    val retired = retire("L1", "no longer needed")
    assert(retired.nonEmpty)
    assertEquals(retired.get.status, LessonStatus.Retired)
    assert(retired.get.events.exists(_.kind == "Retired"))
    // still in the file
    assertEquals(read().length, 1)

  test("merge: several lessons become one, all superseded"):
    val source = Json.obj("session" -> Json.Str("merge"))
    add("Rule A", "project", Vector("sig1"), source)
    add("Rule B", "project", Vector("sig2"), source)
    val result = merge(Vector("L1", "L2"), "Merged rule", "global", "combined")
    assert(result.nonEmpty)
    val (newLesson, superseded) = result.get
    assertEquals(newLesson.id, "L3")
    assertEquals(newLesson.status, LessonStatus.Active)
    assertEquals(newLesson.rule, "Merged rule")
    assertEquals(superseded.length, 2)
    assert(superseded.forall(_.status == LessonStatus.Superseded))
    assert(superseded.forall(_.replacedBy == Some("L3")))
    // 3 lessons in the file: L1, L2 (superseded), L3 (new)
    assertEquals(read().length, 3)

  test("review: lists NeedsReview, stale, and harmful>helpful lessons"):
    val source = Json.obj("session" -> Json.Str("review"))
    add("Good", "project", Vector("sig"), source)
    add("Stale", "project", Vector("sig"), source)
    add("Harmful", "project", Vector("sig"), source)
    // L2: make stale
    confirm("L2", helpful = false)
    confirm("L2", helpful = false)
    // L3: make harmful > helpful with enough samples
    confirm("L3", helpful = false)
    confirm("L3", helpful = false)
    confirm("L3", helpful = false)
    // mark L1 as NeedsReview
    val lessons = read()
    write(lessons.map(l => if l.id == "L1" then l.copy(status = LessonStatus.NeedsReview) else l))
    val review = Lessons.review()
    val ids = review.map(_.id).toSet
    assert(ids.contains("L1"), "NeedsReview lesson should be in review")
    assert(ids.contains("L2"), "stale lesson should be in review")
    assert(ids.contains("L3"), "harmful>helpful lesson should be in review")

  test("applicable: only Active lessons"):
    val source = Json.obj("session" -> Json.Str("applicable"))
    add("Active rule", "project", Vector("sig"), source)
    add("To retire", "project", Vector("sig"), source)
    retire("L2", "done")
    val applicable = Lessons.applicable
    assertEquals(applicable.map(_.id), Vector("L1"))
    assert(!applicable.exists(_.id == "L2"))

  test("constraints: a lesson with decode constraints stores and reads them"):
    val source = Json.obj("session" -> Json.Str("constraints"))
    val constraints = Vector(Json.obj(
      "kind" -> Json.Str("forbidden_text"),
      "text" -> Json.Str("class")
    ))
    val lesson = add("Use hooks, not class components", "project", Vector("user_correction"), source, constraints)
    assertEquals(lesson.constraints, constraints)
    val reread = read().find(_.id == lesson.id)
    assert(reread.nonEmpty)
    assertEquals(reread.get.constraints, constraints)

  test("constraints: backward compatible — a lesson without constraints reads as empty"):
    val oldJson = """{"lessons": [
      |  {"id": "L1", "scope": "project", "rule": "Old rule", "signals": ["sig"],
      |   "source": {"session": "abc"}, "added": "2026-12-08", "hits": 5, "helpful": 3, "confidence": 0.6}
      |]}""".stripMargin
    java.nio.file.Files.writeString(testFile, oldJson)
    val lessons = read()
    assertEquals(lessons.head.constraints, Vector.empty)

  test("constraints: dedupe — an add without constraints does not erase the old ones"):
    val source = Json.obj("session" -> Json.Str("dedupe"))
    val constraints = Vector(Json.obj("kind" -> Json.Str("forbidden_text"), "text" -> Json.Str("class")))
    add("Same rule", "project", Vector("sig1"), source, constraints)
    // add again without constraints: the old ones stay
    val again = add("Same rule", "project", Vector("sig2"), source)
    assertEquals(again.constraints, constraints)

  test("decodeConstraints: parses the Active lessons' constraints with a vocab"):
    val source = Json.obj("session" -> Json.Str("decode"))
    add("Use hooks", "project", Vector("sig"), source,
      Vector(Json.obj("kind" -> Json.Str("forbidden_text"), "text" -> Json.Str("class"))))
    add("Another", "project", Vector("sig"), source,
      Vector(Json.obj("kind" -> Json.Str("forbidden_tokens"), "tokens" -> Json.Arr(Vector(Json.num(7))))))
    retire("L2", "not needed")  // its constraint must not appear
    val vocab = new Vocab:
      def size: Int = 10
      def encode(text: String): Array[Int] = if text == "class" then Array(5) else Array.empty
    val cs = Lessons.decodeConstraints(vocab)
    assertEquals(cs.length, 1)  // only L1's
    cs.head match
      case ForbiddenSequence("L1", ids) => assertEquals(ids, Vector(5))
      case other => fail(s"expected ForbiddenSequence, got $other")

  // ── D5: the approval flow (propose → approve / reject), specs/decode-port-lessons.md ──

  test("propose: a lesson awaiting approval — Proposed, hits 0, never applied"):
    val source = Json.obj("session" -> Json.Str("propose"))
    val constraints = Vector(Json.obj("kind" -> Json.Str("forbidden_text"), "text" -> Json.Str("banana")))
    val lesson = propose("Never write banana", "global", Vector("user_correction"), source, constraints)
    assertEquals(lesson.id, "L1")
    assertEquals(lesson.status, LessonStatus.Proposed)
    assertEquals(lesson.hits, 0)
    assertEquals(lesson.constraints, constraints)
    // never applied: not in applicable, its constraint not in decodeConstraints
    assert(!Lessons.applicable.exists(_.id == "L1"))
    val vocab = new Vocab:
      def size: Int = 10
      def encode(text: String): Array[Int] = if text == "banana" then Array(3) else Array.empty
    assertEquals(Lessons.decodeConstraints(vocab).length, 0)

  test("propose: dedupe — the same rule updates the proposal, one lesson"):
    val source = Json.obj("session" -> Json.Str("propose2"))
    propose("Rule X", "project", Vector("sig1"), source)
    val again = propose("Rule X", "project", Vector("sig2"), source)
    assertEquals(read().length, 1)
    assertEquals(again.id, "L1")
    assertEquals(again.status, LessonStatus.Proposed)
    assertEquals(again.signals, Vector("sig1", "sig2"))  // merged
    assertEquals(again.hits, 0)  // still nothing applied

  test("propose: an existing Active lesson is untouched (a proposal does not downgrade it)"):
    val source = Json.obj("session" -> Json.Str("propose3"))
    add("Rule A", "project", Vector("sig1"), source)
    val again = propose("Rule A", "project", Vector("sig2"), source)
    assertEquals(again.status, LessonStatus.Active)
    assertEquals(again.signals, Vector("sig1"))  // unchanged
    assertEquals(again.hits, 1)

  test("approve: a proposal becomes Active, an Approved event, its constraint goes live"):
    val source = Json.obj("session" -> Json.Str("approve"))
    val constraints = Vector(Json.obj("kind" -> Json.Str("forbidden_text"), "text" -> Json.Str("banana")))
    propose("Never write banana", "global", Vector("user_correction"), source, constraints)
    val approved = approve("L1")
    assert(approved.nonEmpty)
    assertEquals(approved.get.status, LessonStatus.Active)
    assert(approved.get.events.exists(_.kind == "Approved"))
    assertEquals(approved.get.hits, 0)  // still: nothing applied yet
    // now it applies
    assert(Lessons.applicable.exists(_.id == "L1"))
    val vocab = new Vocab:
      def size: Int = 10
      def encode(text: String): Array[Int] = if text == "banana" then Array(3) else Array.empty
    val cs = Lessons.decodeConstraints(vocab)
    assertEquals(cs.length, 1)
    cs.head match
      case ForbiddenSequence("L1", ids) => assertEquals(ids, Vector(3))
      case other => fail(s"expected ForbiddenSequence, got $other")

  test("approve: approving twice is a no-op (one event)"):
    val source = Json.obj("session" -> Json.Str("approve2"))
    propose("Rule X", "project", Vector("sig"), source)
    approve("L1")
    val twice = approve("L1")
    assert(twice.nonEmpty)
    assertEquals(twice.get.status, LessonStatus.Active)
    assertEquals(twice.get.events.count(_.kind == "Approved"), 1)

  test("approve: a lesson not found is None"):
    assertEquals(approve("L999"), None)

  test("reject: a proposal becomes Retired, a Rejected event with the reason"):
    val source = Json.obj("session" -> Json.Str("reject"))
    propose("Rule X", "project", Vector("sig"), source)
    val rejected = reject("L1", "too broad")
    assert(rejected.nonEmpty)
    assertEquals(rejected.get.status, LessonStatus.Retired)
    assert(rejected.get.events.exists(e => e.kind == "Rejected" && e.note.contains("too broad")))
    // still in the file (history), never applied
    assertEquals(read().length, 1)
    assert(!Lessons.applicable.exists(_.id == "L1"))

  test("reject: a lesson not Proposed is untouched (retire is for those)"):
    val source = Json.obj("session" -> Json.Str("reject2"))
    add("Rule A", "project", Vector("sig"), source)
    val rejected = reject("L1", "no")
    assert(rejected.nonEmpty)
    assertEquals(rejected.get.status, LessonStatus.Active)
    assert(!rejected.get.events.exists(_.kind == "Rejected"))

  test("told to agents: every lesson for any project, unasked, from the day it came until it is withdrawn"):
    def sheetText = java.nio.file.Files.readString(sheetFile)
    def typed(word: String, args: String*) =
      var said = Vector.empty[String]
      assert(LessonsCommand.run(args.toList, said :+= _, () => Option(word))); said.mkString("\n")
    val rule = "Read a file again before a second edit of it"
    def call(rule: String) = proposing.call(Json.obj("rule" -> Json.Str(rule), "why" -> Json.Str("the edit failed")))
    assert(call(rule).contains("L1 is told")); assert(call("short").startsWith("NOT KEPT"))
    assertEquals(read().head.status, LessonStatus.Proposed)
    assert(sheetText.endsWith(s"\n- $rule\n"), sheetText)
    add("Only of this project", "project", Vector.empty, Json.Null)
    assert(!sheetText.contains("Only of"))
    def since = read().head.events.filter(_.kind == "Told").map(_.note)
    assertEquals(since, Vector(rule))
    refine("L1", "Read it again, whole", "shorter")
    assert(sheetText.endsWith("\n- Read it again, whole\n"), sheetText)
    assertEquals(since, Vector(rule, "Read it again, whole"))
    assert(typed("", "lessons").contains("L2 (not told"))
    assert(typed(null, "lessons", "approve", "L2").contains("no terminal"))
    assert(typed("yes", "lessons", "approve", "L2").contains("left as it is")); assert(!sheetText.contains("Only of"))
    typed("L2", "lessons", "approve", "L2"); assert(sheetText.contains("Only of"))
    retire("L1", "wrong"); retire("L2", "wrong")
    assertEquals(sheetText, "")
    assert(call("Read it again, whole").contains("already (Retired)")); assertEquals(sheetText, "")

  test("tell: the sheet made of a store another version wrote; one that cannot be read is left alone"):
    propose("Look before you leap", "global", Vector.empty, Json.Null)
    java.nio.file.Files.writeString(sheetFile, "")
    tell()
    assert(java.nio.file.Files.readString(sheetFile).contains("- Look before you leap"))
    java.nio.file.Files.writeString(testFile, "{\"lessons\":[")
    tell()
    assertEquals(java.nio.file.Files.readString(testFile), "{\"lessons\":[")

  test("a proposal keeps its reason, and twenty are kept at most"):
    (1 to 20).foreach(i => proposing.call(Json.obj("rule" -> Json.Str(s"Rule number $i, long enough"),
      "why" -> Json.Str("because"))))
    assertEquals(read().head.source("why").string, "because")
    assert(proposing.call(Json.obj("rule" -> Json.Str("One rule more than that"))).contains("twenty"))
