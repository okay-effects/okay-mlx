package okay.mlx

import okay.effects.json.Json

import java.nio.file.{Files, Path}

/** The learning run from a panel: only the runs of the list, one at a time, their words kept, once a night */
class LearningSuite extends munit.FunSuite:
  private def asked(fields: (String, Json)*) = Json.obj(fields*)
  private def run(kind: String) = asked("action" -> Json.Str(kind))
  private def until(what: => Boolean): Unit =
    val end = System.nanoTime() + 5_000_000_000L
    while !what && System.nanoTime() < end do Thread.sleep(10)
    assert(what)
  private def status(l: Learning, kind: String) = l.json("runs").list.find(_("kind").string == kind)
    .map(r => (r("status").string, r("output").string))
  private def temp(): Path = Files.createTempDirectory("learning")

  test("a run's words are kept, a failure's reason, and a gateway started anew has them"):
    val dir = temp()
    def made = Learning(dir, args => Some(Vector("/bin/sh", "-c",
      if args.contains("--compose") then "echo out; echo why >&2; exit 3" else s"echo ${args.mkString(" ")}")), () => 7)
    val l = made
    assertEquals(l.act(run("measure")), Right("measure started"))
    until(status(l, "measure").exists(_._1 == "done"))
    assertEquals(status(l, "measure").get._2, "--measure --gateway http://127.0.0.1:7")
    l.act(run("compose"))
    until(status(l, "compose").exists(_._1 == "failed"))
    assertEquals(status(l, "compose").get._2, "why")
    assertEquals(status(made, "compose"), Some("failed" -> "why"))
    assert(l.act(run("--retire")).isLeft && l.act(run("")).isLeft)

  test("one at a time; a person stops it; one that another process left is told as interrupted"):
    val dir = temp()
    val l = Learning(dir, _ => Some(Vector("/bin/sleep", "20")), () => 7)
    l.act(run("report"))
    assertEquals(l.act(run("measure")), Left("report runs already"))
    assertEquals(status(Learning(dir, _ => None, () => 7), "report").map(_._1), Some("interrupted"))
    assertEquals(l.act(run("stop")), Right("report stopped"))
    until(status(l, "report").exists(_._1 == "stopped"))
    assert(l.act(run("stop")).isLeft)

  test("by night: withdrawn, then written; once a day, from three on, when it is quiet, by the gateway asked"):
    val dir = temp()
    var now = ("Dec 29 2026", 2)
    var quiet = true
    def made(port: Int) =
      Learning(dir, args => Some(Vector("/bin/sh", "-c", s"echo ${args.mkString}; exit 1")), () => port, () => now)
    val l = made(7)
    def ran = l.json("runs").list.size
    l.tick(quiet); now = now._1 -> 4; l.tick(quiet)
    assertEquals(ran, 0, "nobody asked for it")
    l.act(asked("action" -> Json.Str("nightly"), "on" -> Json.Bool(true)))
    now = now._1 -> 2; l.tick(quiet); now = now._1 -> 4; quiet = false; l.tick(quiet)
    made(8).tick(true)
    assertEquals(ran, 0)
    quiet = true; l.tick(quiet)
    until(status(l, "compose").exists(_._1 == "failed")) // after `weed`, though that failed
    val first = l.json("runs").list.map(_("started").double)
    l.tick(quiet); assertEquals(l.json("running"), Json.Null)
    assertEquals(l.json("runs").list.map(_("started").double), first, "twice in a night")
    now = "Dec 30 2026" -> 4; l.tick(quiet)
    until(status(l, "compose").exists(_._1 == "failed") &&
      l.json("runs").list.forall(r => !first.contains(r("started").double)))

  test("the day and the hour of the machine's own clock"):
    assertEquals(Learning.local("Tue Dec 29 05:12:02 CET 2026"), ("Dec 29 2026", 5))

  test("a rule of the person's own, and a lesson told that was not: these very words"):
    val store = temp().resolve("lessons.json")
    sys.props("OKAY_MLX_LESSONS") = store.toString
    try
      val l = Learning(temp(), _ => None, () => 7)
      assert(l.act(asked("action" -> Json.Str("teach"), "rule" -> Json.Str("short"))).isLeft)
      assert(l.act(asked("action" -> Json.Str("teach"), "rule" -> Json.Str("Answer me in Russian,\n always"))).isRight)
      assertEquals(Files.readString(Lessons.sheetFile).linesIterator.toVector.last, "- Answer me in Russian, always")
      assert(Lessons.read().head.events.exists(_.kind == "ApprovedByPerson"))
      Lessons.add("Only of this project", "project", Vector.empty, Json.Null)
      def tell(rule: String) =
        l.act(asked("action" -> Json.Str("tell"), "id" -> Json.Str("L2"), "rule" -> Json.Str(rule)))
      assert(tell("Other words").isLeft && !Lessons.told(Lessons.read()(1)))
      assert(tell("Only of this project").isRight && Lessons.told(Lessons.read()(1)))
      assertEquals(l.act(run("measure")), Left("scripts/learn.sc is not found (OKAY_MLX_LEARN)"))
    finally sys.props.remove("OKAY_MLX_LESSONS")
