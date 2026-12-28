package okay.mlx

/** the impacted tests of changed files, exactly, via symdex */
class CodeTestsSuite extends munit.FunSuite:
  // sbt sets user.dir to the subproject (app/.jvm); the checkout is two levels up
  private val root = sys.props("user.dir") match
    case d if d.endsWith("/app/.jvm") => d.stripSuffix("/app/.jvm")
    case d => d

  test("Switching.scala names the suites that cover it"):
    CodeTests.solve(Vector("app/src/main/scala/okay/mlx/Switching.scala"), root) match
      case Right(tests) =>
        assert(tests.contains("okay.mlx.ControlSuite"), s"expected okay.mlx.ControlSuite among $tests")
        assert(tests.contains("okay.mlx.SwitchingSuite"), s"expected okay.mlx.SwitchingSuite among $tests")
        assert(tests.contains("okay.mlx.CountSuite"), s"expected okay.mlx.CountSuite among $tests")
      case Left(why) => fail(s"symdex: $why")

  test("a file nothing tests has no tests"):
    // Monitor's two symbols (the object and `page`) are covered by no test
    CodeTests.solve(Vector("app/src/main/scala/okay/mlx/Monitor.scala"), root) match
      case Right(tests) => assertEquals(tests, Vector.empty)
      case Left(why) => fail(s"symdex: $why")

  test("no files, no crash"):
    assertEquals(CodeTests.solve(Vector.empty, root), Right(Vector.empty))