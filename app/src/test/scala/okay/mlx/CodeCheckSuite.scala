package okay.mlx

import CodeCheck.*
import okay.effects.json.Json

import java.nio.file.{Files, Path}

class CodeCheckSuite extends munit.FunSuite:
  private val commands = Commands(Vector("compile"), Vector("test", "only {tests}"))
  private val A = "src/main/A.scala"

  /** a checkout of words: `index` answers the goals, `runs` the commands */
  private class Fake(files: Vector[String], index: Map[String, Vector[String]], runs: Map[String, (Int, String)])
      extends CodeHost:
    var ran = Vector.empty[String]
    def changed = Right(files)
    def edited = Right(Vector.empty)
    def exists(file: String) = !file.contains("gone")
    var now = "one"
    def state = Right(now)
    def query(goal: String) =
      val name = if goal.startsWith("defined") then "S" else "T"
      index.get(goal).map(_.map(v => Map(name -> v))).toRight(s"no answer to $goal")
    def run(command: Vector[String], seconds: Int) =
      ran :+= command.mkString(" ")
      runs.get(command.head).toRight(s"${command.head} is gone")
  private val index = Map(s"""defined_in(S, "$A")""" -> Vector("p/A.", "p/A.f().", "p/A.f().(x)", "p/"),
    """tests_for("p/A.", T)""" -> Vector("p/ASuite#", "p/ASuite#ok()."),
    """tests_for("p/A.f().", T)""" -> Vector("p/BSuite#"),
    """defined_in(S, "README.md")""" -> Vector())
  private val passed = (0, "p.ASuite:\n  + it does\np.BSuite:\n  + so too")

  test("compiled, the tests that reach the change run, and what was not looked at is said"):
    val h = Fake(Vector(A, "README.md"), index, Map("compile" -> (0, ""), "test" -> passed))
    val v = check(commands, h)
    assertEquals(v, Verdict.Passed(Vector("p.ASuite", "p.BSuite"), Vector(), Chosen(Vector("p.ASuite", "p.BSuite"),
      Vector(), Vector("README.md"))))
    assert(v.text.contains("NOT LOOKED AT, not in the index: README.md"))
    assertEquals(h.ran, Vector("compile", "test only p.ASuite p.BSuite"))

  test("what does not compile is not tested; its errors are told"):
    val h = Fake(Vector(A), index,
      Map("compile" -> (1, "[info] so\n\u001b[31m[error]\u001b[0m A.scala:3: no such name\n[error] \n")))
    assertEquals(check(commands, h), Verdict.NotCompiled(Vector("[error] A.scala:3: no such name")))
    assertEquals(h.ran, Vector("compile"))

  test("a test that fails is a failure"):
    val h = Fake(Vector(A), index,
      Map("compile" -> (0, ""), "test" -> (1, "p.ASuite:\n==> X p.ASuite.it does  1 is not 2")))
    assertEquals(check(commands, h), Verdict.Failed(Vector("==> X p.ASuite.it does  1 is not 2"), Vector("p.ASuite")))

  test("what could not be found out never passes"):
    def unknown(h: Fake) = check(commands, h) match
      case Verdict.Unknown(why) => why
      case other => fail(other.toString)
    val fine = Map("compile" -> (0, ""), "test" -> passed)
    // the index says it does not know a name, and other tests are known
    assert(unknown(Fake(Vector(A), index - """tests_for("p/A.f().", T)""", fine)).startsWith("no answer to"))
    assertEquals(unknown(Fake(Vector(A), index, Map("compile" -> (0, "")))), "test is gone")
    // sbt's yes to classes that are none
    assert(unknown(Fake(Vector(A), index, 
      fine + ("test" -> (0, "Passed: Total 0\nNo tests to run")))).contains("none is seen"))
    assert(Verdict.Unknown("x").text.contains("This is no yes"))

  test("no test reaches it: compiled, and said not to be tested; nothing changed: nothing to check"):
    val none = Map(s"""defined_in(S, "$A")""" -> Vector("p/A."), """tests_for("p/A.", T)""" -> Vector())
    val h = Fake(Vector(A), none, Map("compile" -> (0, "")))
    assertEquals(check(commands, h), Verdict.Untested(Chosen(Vector(), Vector(A), Vector())))
    assertEquals(check(commands, Fake(Vector(), none, Map())), Verdict.Unchanged)

  test("a test put aside is not run, and is said not to be"):
    val h = Fake(Vector(A), index, Map("compile" -> (0, ""), "test" -> passed))
    val some = check(commands.copy(skip = Vector("p.BSuite", "p.Other")), h)
    assert(some.text.startsWith("PASSED") && some.text.contains("NOT RUN") && some.text.contains("p.BSuite"), some.text)
    assertEquals(h.ran.last, "test only p.ASuite")
    val none = check(commands.copy(skip = Vector("p.ASuite", "p.BSuite")), h)
    assert(none.text.startsWith("COMPILES, NOT TESTED") && none.text.contains("p.ASuite, p.BSuite"), none.text)
    assertEquals(h.ran.last, "compile")

  test("a source the index has nothing of: not known, and not \"no test\"; a deleted one is no such source"):
    def of(file: String) = check(commands, Fake(Vector(file), Map(s"""defined_in(S, "$file")""" -> Vector()),
      Map("compile" -> (0, "")))).text
    assert(of("src/main/B.scala").startsWith("NOT CHECKED"), of("src/main/B.scala"))
    assert(of("src/main/gone.scala").startsWith("COMPILES, NOT TESTED"), of("src/main/gone.scala"))
    assert(of("README.md").startsWith("COMPILES, NOT TESTED"), of("README.md"))

  test("a suite that changed is run itself"):
    val s = "src/test/ASuite.scala"
    val own = Map(s"""defined_in(S, "$s")""" -> Vector("p/ASuite#", "p/ASuite#ok()."),
      """tests_for("p/ASuite#", T)""" -> Vector(),
      """tests_for("p/ASuite#ok().", T)""" -> Vector())
    assertEquals(choose(Vector(s), Fake(Vector(), own, Map())), Right(Chosen(Vector("p.ASuite"), Vector(), Vector())))

  private def file(text: String): Path = Files.writeString(Files.createTempFile("checks", ".json"), text)
  private val allowed = """{"/w/app": {"compile": ["compile"], "test": ["test", "{tests}"]},
    "/w": {"compile": ["c"], "test": ["{tests}"]}}"""

  test("only a folder a person wrote down is built, by the commands written there"):
    val h = Fake(Vector(A), index, Map("compile" -> (0, ""), "test" -> passed))
    val checks = Checks(file(allowed), _ => h)
    assert(checks.verdict("/w/app/").text.startsWith("PASSED"))
    assert(checks.verdict("/w/other").text.contains("nobody has allowed /w/other"))
    assertEquals(h.ran.length, 2)
    assert(Checks(file("""{"/w": {"compile": ["c"]}}"""), _ => h).verdict("/w").text.contains("{tests}"))
    assertEquals(Checks(Path.of("/no/such")).all, Right(Map.empty))
    assertEquals(Checks(file("""{"/w": {"compile": ["c"], "test": ["{tests}"], "skip": ["p.B"]}}"""))
      .all.map(_("/w").skip), Right(Vector("p.B")))

  test("each verdict on an allowed folder leaves a line; one that cannot be written changes nothing"):
    val log = Files.createTempDirectory("checks").resolve("checks.jsonl")
    def checks(compile: (Int, String), log: Path) =
      Checks(file(allowed), _ => Fake(Vector(A), index, Map("compile" -> compile, "test" -> passed)), Some(log))
    checks((1, "[error] A.scala:3: no such name"), log).verdict("/w/app")
    checks((0, ""), log).verdict("/w/app/")
    checks((0, ""), log).verdict("/w/other")
    val lines = Files.readString(log).linesIterator.map(okay.effects.json.Json.fromText).toVector
    assertEquals(lines.map(j => (j("root").string, j("verdict").string)),
      Vector(("/w/app", "not_compiled"), ("/w/app", "passed")))
    assert(lines.head.render.contains("no such name") && lines.head.render.contains(A), lines.head.render)
    assert(checks((0, ""), Path.of("/no/such/x")).verdict("/w/app").text.startsWith("PASSED"))

  test("the folder an agent says it works in, and no other path it speaks of"):
    val checks = Checks(file(allowed))
    assertEquals(checks.spoken("<env>\n  Working directory: /w/app\n</env>"), Some("/w/app"))
    assertEquals(checks.spoken("<cwd>/w/app/sub</cwd>"), Some("/w/app"))
    assertEquals(checks.spoken(" - Primary working directory: /w/app-two"), Some("/w"))
    assertEquals(checks.spoken("see /w/app/README.md\nWorking directory: /x"), None)

  test("a build that lacks what the commands name says nothing of the edit"):
    val h = Fake(Vector(A), index, Map("compile" -> (1, "[error] Not a valid project ID: jvm\n[error] jvm/Test")))
    assert(check(commands, h).text.startsWith("NOT CHECKED"), check(commands, h))

  test("a command out of time is interrupted as by Ctrl-C, and gives its work up itself"):
    val dir = Files.createTempDirectory("late")
    val late = LocalCode(dir).run(Vector("/bin/sh", "-c",
      "trap 'kill $!; echo > given-up; exit 1' INT; sleep 30 & wait"), 1)
    assert(late.left.exists(_.endsWith("did not end in 1 seconds")), late)
    assert(Files.exists(dir.resolve("given-up")))

  test("a worktree of an allowed folder is allowed, by that folder's list and not by its own word"):
    val dir = Files.createTempDirectory("copies").toRealPath()
    val (main, copy, liar) = (dir.resolve("main"), dir.resolve("copy"), dir.resolve("liar"))
    def sh(line: String) = LocalCode(dir).run(Vector("/bin/sh", "-c", line), 20) match
      case Right((0, out)) => out
      case other => fail(other.toString)
    sh("git init -q main && cd main && git -c user.name=t -c user.email=t@localhost commit -q --allow-empty -m a && " +
      "git worktree add -q ../copy && mkdir ../liar && cp ../copy/.git ../liar/.git")
    val checks = Checks(file(s"""{"$main": {"compile": ["true"], "test": ["true", "{tests}"]}}"""))
    assert(checks.allowed(main.toString).exists(_.nonEmpty) && checks.allowed(s"$copy/").exists(_.nonEmpty))
    assertEquals(checks.allowed(liar.toString), Right(None))
    assertEquals(checks.spoken(s"Working directory: $copy/src"), Some(copy.toString))
    assertEquals(checks.spoken(s"Working directory: $liar"), None)
    // the state is the files': a new one, its content, a commit
    val h = LocalCode(copy)
    val clean = h.state
    assert(clean.isRight, clean)
    Files.writeString(copy.resolve("a b"), "1")
    val one = h.state
    Files.writeString(copy.resolve("a b"), "2")
    assertEquals(Vector(clean, one, h.state).distinct.length, 3)
    Files.delete(copy.resolve("a b"))
    assertEquals(h.state, clean)

  test("the Stop hook: what is wrong goes back once for a state of the files; the rest is let go"):
    val seen = Files.createTempDirectory("seen")
    val h = Fake(Vector(A), index, Map("compile" -> (1, "[error] A.scala:3: no such name"), "test" -> passed))
    val checks = Checks(file(allowed), _ => h, copies = _ => Vector.empty)
    def stop(cwd: String) = CheckHook.answer(s"""{"cwd": "$cwd", "stop_hook_active": false}""", checks, seen)
    val back = stop("/w/app/src/main").get
    assertEquals(back("decision").string, "block")
    assert(back("reason").string.contains("no such name"), back.render)
    assertEquals(stop("/w/app"), None)
    assertEquals(h.ran.length, 1)
    h.now = "two"
    assert(stop("/w/app").nonEmpty)
    val fine = Fake(Vector(A), index, Map("compile" -> (0, ""), "test" -> passed))
    fine.now = "three"
    assertEquals(CheckHook.answer("""{"cwd": "/w/app"}""", Checks(file(allowed), _ => fine), seen), None)
    assertEquals(fine.ran.length, 2)
    assertEquals(stop("/elsewhere"), None)
    var said = Vector.empty[String]
    assert(CheckHook.run(List("code-check", "hook"), "no json", said :+= _, checks, seen) && said.isEmpty)
    assert(!CheckHook.run(List("serve"), "", said :+= _, checks, seen))

  test("a goal of Prolog about this checkout: what is there with its place, and a name that is not there no \"no\""):
    val root = sys.props("user.dir").stripSuffix("/app/.jvm").stripSuffix("/app/.native")
    assume(Files.isExecutable(Path.of(sys.props("user.home"), ".symdex/current/symdex/bin/symdex")),
      "symdex is not installed")
    val ask = Checks.ofUser.tools.find(_.name == "code_ask").get
    def said(goal: String, rules: String = "") = ask.call(Json.obj("root" -> Json.Str(root),
      "goal" -> Json.Str(goal), "rules" -> Json.Str(rules)))
    assert(said("calls(Who, \"LocalCode.worktrees\")").contains("CodeCheck.scala:"))
    assert(said("calls(_, \"LocalCode.worktrees\")").contains("Checks#copies"), "the name is wanted")
    assert(said("calls(Who, \"no.such.name\")").contains("not known"))
    assert(said("reached(\"LocalCode.worktrees\").", "reached(S) :- once(tests_for(S, _)).").contains("yes"))
    assert(said("calls(").startsWith("NOT FOUND OUT"))

  test("this checkout: objects' tests are found, and git and symdex are asked for real"):
    val root = Path.of(sys.props("user.dir").stripSuffix("/app/.jvm").stripSuffix("/app/.native"))
    assume(Files.isExecutable(Path.of(sys.props("user.home"), ".symdex/current/symdex/bin/symdex")),
      "symdex is not installed")
    val h = LocalCode(root)
    try
      assert(h.changed.isRight, h.changed)
      val found = choose(Vector("app/src/main/scala/okay/mlx/Origin.scala", "app/src/main/scala/okay/mlx/Settings.scala",
        "README.md"), h)
      val chosen = found.fold(fail(_), identity)
      assert(chosen.tests.contains("okay.mlx.OriginSuite") && chosen.tests.length > 9, chosen)
      assertEquals(chosen.unknown, Vector("README.md"))
      assert(h.query("tests_for(@no.such.name, T)").isLeft)
      assertEquals(h.run(Vector("/bin/sh", "-c", "echo hi; exit 3"), 10), Right((3, "hi\n")))
      assert(h.run(Vector("/bin/sleep", "5"), 1).isLeft)
    finally h.close()
