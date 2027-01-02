package okay.mlx

import CodeCheck.*

/** a test refused for want of memory says nothing of the edit: neither a failure nor a yes */
class NoRoomSuite extends munit.FunSuite:
  private val A = "src/main/A.scala"
  private val commands = Commands(Vector("compile"), Vector("test", "only {tests}"))
  private val red = "\u001b[91m"
  private val off = "\u001b[0m"
  /** as sbt and munit write it, colours and all */
  private def refused(suite: String, test: String) =
    s"$red==> X $off$red$suite$off.$red$test$off \u001b[90m0.9s$off java.lang.IllegalStateException: no room for " +
      "/models/Qwen3-4B on this machine: it needs 6.3 GB (the weights and the work), 0.8 GB are free"
  private def failed(suite: String, test: String, why: String) = s"==> X $suite.$test  0.1s $why"
  private val sbt = "[error] Failed: Total 4, Failed 2, Errors 0, Passed 2\n[error] Failed tests:\n" +
    "[error] \tp.BSuite\n[error] (Test / testOnly) sbt.TestsFailedException: Tests unsuccessful"

  private def of(suites: Vector[String], code: Int, lines: String*): Verdict =
    check(commands, new CodeHost:
      def changed = Right(Vector(A))
      def edited = Right(Vector.empty)
      def exists(file: String) = true
      def state = Right("one")
      def query(goal: String) = Right(
        if goal.startsWith("defined") then Vector(Map("S" -> "p/A."))
        else suites.map(s => Map("T" -> (s.replace('.', '/') + "#"))))
      def run(command: Vector[String], seconds: Int) =
        Right(if command.head == "compile" then (0, "") else (code, lines.mkString("\n"))))

  private val two = Vector("p.ASuite", "p.BSuite")

  test("all that failed was refused for want of room: not known, and what passed is named"):
    assertEquals(of(two, 1, "p.ASuite:", "  + it does 0.1s", "p.BSuite:", refused("p.BSuite", "loads"), sbt),
      Verdict.Unknown("no memory on this machine for the tests of p.BSuite: they load a model, and did not run. " +
        "Passed: p.ASuite"))

  test("none but refused ones: nothing is said to have passed"):
    assertEquals(of(two, 1, "p.ASuite:", refused("p.ASuite", "loads"), "p.BSuite:", refused("p.BSuite", "loads"),
      refused("p.BSuite", "loads again"), sbt),
      Verdict.Unknown("no memory on this machine for the tests of p.ASuite, p.BSuite: they load a model, and did " +
        "not run."))

  test("a suite with a refused test did not pass, though others of its tests did"):
    assertEquals(of(Vector("p.BSuite"), 1, "p.BSuite:", "  + it adds 0.1s", refused("p.BSuite", "loads"), sbt),
      Verdict.Unknown("no memory on this machine for the tests of p.BSuite: they load a model, and did not run."))

  test("a suite whose name begins another's is not taken for it"):
    val names = Vector("p.B", "p.BSuite")
    assertEquals(of(names, 1, "p.B:", "  + it does 0.1s", "p.BSuite:", refused("p.BSuite", "loads"), sbt),
      Verdict.Unknown("no memory on this machine for the tests of p.BSuite: they load a model, and did not run. " +
        "Passed: p.B"))

  test("a dot in a test's name is no part of its suite's; the suites are told in the order they were chosen in"):
    assertEquals(of(two, 1, "p.BSuite:", refused("p.BSuite", "Orders.total loads"), "p.ASuite:",
      refused("p.ASuite", "v1.5 loads"), sbt),
      Verdict.Unknown("no memory on this machine for the tests of p.ASuite, p.BSuite: they load a model, and did " +
        "not run."))

  test("a real failure beside a refusal is a failure"):
    of(two, 1, "p.ASuite:", failed("p.ASuite", "adds", "1 is not 2"), "p.BSuite:", refused("p.BSuite", "loads"),
      sbt) match
      case Verdict.Failed(why, ran) =>
        assert(why.exists(_.contains("1 is not 2")), why.toString)
        assertEquals(ran, two)
      case other => fail(other.toString)

  test("an assertion that only quotes the words is a failure"):
    val v = of(Vector("p.ASuite"), 1, "p.ASuite:", failed("p.ASuite", "asks",
      "munit.ComparisonFailException: no room for x is not what was wanted"))
    assert(v.isInstanceOf[Verdict.Failed], v.toString)

  test("a run that fell with no test named is a failure"):
    val v = of(Vector("p.ASuite"), 1, "p.ASuite:", "[error] java.lang.OutOfMemoryError: Java heap space")
    assert(v.isInstanceOf[Verdict.Failed], v.toString)
