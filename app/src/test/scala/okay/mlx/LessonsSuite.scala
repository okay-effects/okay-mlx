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

  override def afterAll(): Unit =
    java.nio.file.Files.deleteIfExists(testFile)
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
        LessonStatus.Active, Vector.empty, None),
      Lesson("L2", "global", "Rule 2", Vector("sig2"), Json.obj("session" -> Json.Str("def")), "2026-12-09", 2, 2, 1.0,
        LessonStatus.Active, Vector.empty, None)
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