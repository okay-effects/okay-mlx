package okay.mlx

import okay.effects.json.Json
import okay.prolog.code.Code
import okay.scala3.*
import weft.abilities.Tool

import java.nio.file.{Files, Path, StandardOpenOption}

/** AN EDIT CHECKED, AS A STEP OF A PROOF IS (okay-weft specs/steps.md): the model proposes, something exact judges. It
 * compiles; the tests that reach what changed are chosen by the index and not by a guess; they are run. What could not
 * be found out is said to be so, and never passes for a yes. */
object CodeCheck:
  /** the tests to run for some files, and the files that say nothing of tests: `unreached`, no test comes to them;
   * `unknown`, not in the index (no Scala or Java, deleted, or of a module that is not compiled). `aside`: tests that
   * reach them and are not to be run here, by a person's word */
  final case class Chosen(tests: Vector[String], unreached: Vector[String], unknown: Vector[String],
      aside: Vector[String] = Vector.empty):
    def without(skip: Vector[String]): Chosen =
      val (out, in) = tests.partition(skip.contains)
      copy(tests = in, aside = out)

  enum Verdict:
    case NotCompiled(why: Vector[String])
    case Failed(why: Vector[String], ran: Vector[String])
    /** `silent`: classes that were chosen and showed no test of their own (helpers of tests) */
    case Passed(ran: Vector[String], silent: Vector[String], chosen: Chosen)
    /** it compiles, and no test looks at it */
    case Untested(chosen: Chosen)
    case Unchanged
    case Unknown(why: String)

    def text: String = this match
      case NotCompiled(why) => s"DOES NOT COMPILE:\n${why.mkString("\n")}"
      case Failed(why, ran) => s"TESTS FAILED (run: ${ran.mkString(", ")}):\n${why.mkString("\n")}"
      case Passed(ran, silent, c) => (Vector(s"PASSED: it compiles, and the tests that reach the change pass: " +
          ran.mkString(", ")) ++ Option.when(silent.nonEmpty)(s"No tests of their own: ${silent.mkString(", ")}") ++
          rest(c) :+ "What no test looks at was not checked.").mkString("\n")
      case Untested(c) if c.aside.nonEmpty => (Vector("COMPILES, NOT TESTED: none of the tests that reach the change " +
          "is to be run here. Say that it is not tested.") ++ rest(c)).mkString("\n")
      case Untested(c) => (Vector("COMPILES, NOT TESTED: no test reaches the change. Write one, or say that it is " +
          "not tested.") ++ rest(c)).mkString("\n")
      case Unchanged => "NOTHING TO CHECK: no file differs from the last commit, and what is committed " +
        "was not looked at. Check before you commit."
      case Unknown(why) => s"NOT CHECKED: $why\nThis is no yes: say that the change was not checked."

  private[mlx] def rest(c: Chosen): Vector[String] =
    Option.when(c.unreached.nonEmpty)(s"NOT TESTED, no test reaches them: ${c.unreached.mkString(", ")}").toVector ++
      Option.when(c.unknown.nonEmpty)(s"NOT LOOKED AT, not in the index: ${c.unknown.mkString(", ")}") ++
      Option.when(c.aside.nonEmpty)("NOT RUN, though they reach the change: a person has put them aside (they load a " +
        s"model, or want what is not here): ${c.aside.mkString(", ")}")

  private def all[A, B](as: Vector[A])(f: A => Either[String, B]): Either[String, Vector[B]] =
    as.foldLeft[Either[String, Vector[B]]](Right(Vector.empty))((done, a) => done.flatMap(bs => f(a).map(bs :+ _)))

  /** a parameter (`m().(p)`) or a type parameter (`m().[T]`) is reached as its method is */
  private def parameter(name: String) = name.endsWith(")") || name.endsWith("]")
  /** the index gives a package to one of its files, and a package is reached by nearly every test */
  private def isPackage(name: String) = name.endsWith("/")
  /** `okay/mlx/OriginSuite#ok().` is of okay.mlx.OriginSuite */
  private def owner(name: String) = name.takeWhile(_ != '#').stripSuffix(".").replace('/', '.')
  private val ofTests = "(^|/)(test|it)/".r

  /** the tests that reach the definitions of these files. The names are the index's own, asked back as they are: made
   * into dotted ones, those of objects were lost, and with them the tests of 17 files of 36 (2026-12-28) */
  def choose(files: Vector[String], host: CodeHost): Either[String, Chosen] =
    all(files.distinct) { f =>
      for
        defined <- host.query(s"defined_in(S, ${Json.Str(f).render})").map(_.flatMap(_.get("S"))
          .filterNot(n => parameter(n) || isPackage(n)))
        reach <- all(defined)(d => host.query(s"tests_for(${Json.Str(d).render}, T)").map(_.flatMap(_.get("T"))))
      yield
        // a suite that changed is reached by no other
        val own = if ofTests.findFirstIn(f).isEmpty then Vector.empty else defined.filter(_.matches("[^#]*#"))
        (f, defined.isEmpty, (reach.flatten ++ own).map(owner).distinct)
    }.map(found => Chosen(found.flatMap(_._3).distinct.sorted,
      found.collect { case (f, false, Vector()) => f }, found.collect { case (f, true, _) => f }))

  /** how a checkout is compiled and tested: a person's words (`Checks`). In `test` the word {tests} is the classes;
   * `skip`, the classes that are never run by a check: one that loads a model has no room beside the gateway's */
  final case class Commands(compile: Vector[String], test: Vector[String], seconds: Int = 600,
      skip: Vector[String] = Vector.empty)

  def check(commands: Commands, host: CodeHost): Verdict =
    val verdict = for
      files <- host.changed
      result <- if files.isEmpty then Right(Verdict.Unchanged) else
        host.run(commands.compile, commands.seconds).flatMap {
          case (0, _) => choose(files, host).flatMap(c => tested(commands, host, c.without(commands.skip)))
          // an old copy of a checkout may lack what the commands name: that is no fault of the edit
          case (_, out) if out.contains("Not a valid project ID") =>
            Left(s"this checkout's build does not know ${commands.compile.last}: bring its main branch in")
          case (_, out) => Right(Verdict.NotCompiled(telling(out)))
        }
    yield result
    verdict.fold(Verdict.Unknown(_), identity)

  private def tested(commands: Commands, host: CodeHost, chosen: Chosen): Either[String, Verdict] =
    // a source the index should hold and does not: that no test comes to it was not found out
    val lost = chosen.unknown.filter(f => f.endsWith(".scala") && host.exists(f))
    if chosen.tests.isEmpty && lost.nonEmpty then
      Left(s"it compiles, but the index has nothing of ${lost.mkString(", ")}: which tests reach it is not known")
    else if chosen.tests.isEmpty then Right(Verdict.Untested(chosen))
    else host.run(commands.test.map(_.replace("{tests}", chosen.tests.mkString(" "))), commands.seconds).flatMap {
      (code, out) =>
        // asked for a class that is none, sbt says success: what ran is what is seen to have run
        val lines = plain(out)
        val (ran, silent) = chosen.tests.partition(t => lines.exists(l => l.contains(t) && !l.contains("testOnly")))
        if code != 0 then
          refused(lines, chosen.tests) match
            case Vector() => Right(Verdict.Failed(telling(out), if ran.isEmpty then chosen.tests else ran))
            case without =>
              val passed = ran.diff(without)
              Left(s"no memory on this machine for the tests of ${without.mkString(", ")}: they load a model, and " +
                "did not run." + (if passed.isEmpty then "" else s" Passed: ${passed.mkString(", ")}"))
        else if ran.isEmpty then
          Left(s"the tests were asked for and none is seen to have run: ${lines.takeRight(3).mkString(" ")}")
        else Right(Verdict.Passed(ran, silent, chosen))
    }

  /** the suites with a test that was refused for want of memory (mlx-scala's `BigModel`), if that is all that failed:
   * it says nothing of the edit. None, if anything else did */
  private def refused(lines: Vector[String], suites: Vector[String]): Vector[String] =
    val failed = lines.filter(_.startsWith("==> X "))
    def of(line: String) = suites.filter(s => line.startsWith(s"==> X $s."))
    if failed.forall(l => l.contains("java.lang.IllegalStateException: no room for") && of(l).nonEmpty)
    then suites.intersect(failed.flatMap(of)) else Vector.empty

  private def plain(out: String): Vector[String] =
    out.replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "").linesIterator.map(_.stripTrailing).filter(_.nonEmpty).toVector

  private val noise = raw"-explain|elapsed time|^\[error\][\s|]*$$".r
  private val telltale = raw"^\[error\]|^==> X|\berror:|\bFAILED\b".r
  /** the lines that say what is wrong, else the last ones; a model's context is not for a whole log */
  private def telling(out: String): Vector[String] =
    val lines = plain(out)
    val wrong = lines.filter(l => telltale.findFirstIn(l).isDefined && noise.findFirstIn(l).isEmpty)
    val (shown, more) = (if wrong.nonEmpty then wrong else lines.takeRight(30)).splitAt(40)
    shown.map(_.take(300)) ++ Option.when(more.nonEmpty)(s"... and ${more.length} more lines")

/** WHAT MAY BE BUILT, AND HOW: ~/.okay-mlx/checks.json, `{"<root>": {"compile": [..], "test": [.., "{tests}"],
 * "skip": [classes]}}`. A build
 * runs whatever the folder says, so the folders and the commands are a person's, in this file: no request and no
 * model names either. An allowed folder's git worktrees are allowed with it, by the folder's own list of them: what a
 * folder says of itself counts for nothing */
final class Checks(file: Path, host: Path => CodeHost = LocalCode(_), log: Option[Path] = None,
    copies: String => Vector[String] = LocalCode.worktrees):
  import CodeCheck.*

  def all: Either[String, Map[String, Commands]] =
    if !Files.exists(file) then Right(Map.empty)
    else
      def words(j: Json, key: String) = j.field(key).toVector.flatMap(_.list).collect { case Json.Str(s) => s }
      scala.util.Try(Json.fromText(Files.readString(file))).toEither.left.map(e => s"$file: ${e.getMessage}").flatMap {
        case Json.Obj(roots) =>
          val read = roots.toVector.map { (root, j) =>
            val c = Commands(words(j, "compile"), words(j, "test"),
              j.field("seconds").collect { case Json.Num(n) => n.toInt }.getOrElse(600), words(j, "skip"))
            Either.cond(c.compile.nonEmpty && c.test.exists(_.contains("{tests}")), root.stripSuffix("/") -> c,
              s"$file: $root wants \"compile\" and \"test\", lists of words, and {tests} in the second")
          }
          read.collectFirst { case Left(why) => why }.toLeft(read.collect { case Right(x) => x }.toMap)
        case _ => Left(s"$file: an object of folders is wanted")
      }

  /** the folder of those allowed that an agent says it works in ("Working directory: /x", `<cwd>/x</cwd>`): a path
   * that is only spoken of is no such word */
  def spoken(text: String): Option[String] =
    val folders = text.linesIterator.flatMap(works.findFirstMatchIn(_)).map(_.after.toString.trim).toVector
    val listed = if folders.isEmpty then Vector.empty else all.getOrElse(Map.empty).keys.toVector
    (listed ++ listed.flatMap(copies)).distinct.sortBy(-_.length).find(root => folders.exists(f =>
      f.startsWith(root) && !f.drop(root.length).headOption.exists(c => c.isLetterOrDigit || "-_.".contains(c))))

  private val works = "(?i)(?:working directory|workspace|current directory)[^/\\n]{0,20}:|<cwd>".r

  private def with_[A](root: String)(f: CodeHost => A): A =
    val h = host(Path.of(root))
    try f(h) finally h.close()

  /** the commands for a folder, when it or the folder it is a worktree of is allowed */
  def allowed(root: String): Either[String, Option[Commands]] = all.map { listed =>
    val at = root.stripSuffix("/")
    listed.get(at).orElse(listed.collectFirst { case (r, c) if copies(r).contains(at) => c })
  }

  /** what the files are now, in a word: the same word, the same verdict */
  def state(root: String): Option[String] = with_(root)(_.state.toOption)

  def verdict(root: String): Verdict = allowed(root).flatMap(_.toRight(
    s"nobody has allowed $root to be built here: a person adds it to $file, with its commands")) match
    case Left(why) => Verdict.Unknown(why)
    // two builds of one folder at once would be in each other's way
    case Right(commands) => Checks.lock(root).synchronized(with_(root) { h =>
      val v = check(commands, h)
      log.foreach(record(_, root.stripSuffix("/"), h.changed.getOrElse(Vector.empty), v))
      v })

  /** a line a verdict, for lessons: a failure and the PASSED after it in the same folder are a fault and its mending.
   * The compiler's words quote the code: the file is this machine's own. One not written changes no verdict */
  private def record(to: Path, root: String, files: Vector[String], v: Verdict): Unit =
    val (name, why) = v match
      case Verdict.NotCompiled(why) => ("not_compiled", why)
      case Verdict.Failed(why, _) => ("failed", why)
      case Verdict.Passed(_, _, _) => ("passed", Vector.empty)
      case Verdict.Untested(_) => ("untested", Vector.empty)
      case Verdict.Unchanged => ("unchanged", Vector.empty)
      case Verdict.Unknown(why) => ("unknown", Vector(why))
    def strings(xs: Vector[String]) = Json.Arr(xs.map(Json.Str(_)))
    val line = Json.obj("at" -> Json.Str(java.time.Instant.now.toString), "root" -> Json.Str(root),
      "verdict" -> Json.Str(name), "files" -> strings(files.take(20)), "why" -> strings(why.take(12)))
    try Files.writeString(to, line.render + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    catch case e: java.io.IOException => System.err.println(s"[Warn] $to: ${e.getMessage}")

  /** which tests: nothing is built or run, so any folder may be asked about */
  def tests(root: String, files: Vector[String]): String =
    if !Files.isDirectory(Path.of(root)) then s"NOT FOUND OUT: no folder $root"
    else with_(root) { h =>
      val found = for
        asked <- if files.nonEmpty then Right(files) else h.changed
        stale <- h.edited
        _ <- stale.filter(asked.contains) match
          case Vector() => Right(())
          case old => Left(s"${old.mkString(", ")} changed since the last compile: compile, then ask again")
        skip <- allowed(root).map(_.fold(Vector.empty)(_.skip))
        chosen <- choose(asked, h).map(_.without(skip))
      yield (Vector(if chosen.tests.isEmpty then "No test to run for these files." else
        chosen.tests.mkString("Tests to run:\n", "\n", "")) ++ rest(chosen)).mkString("\n")
      found.fold("NOT FOUND OUT: " + _, identity)
    }

  /** A GOAL OF PROLOG ABOUT A CHECKOUT (okay-prolog specs/concept.md §11): the compiler's index and git answer it, and
   * nothing is built or run, so any folder may be asked about. `rules` are the asker's own. No model is asked here: a
   * goal `about` stays not known */
  def ask(root: String, goal: String, rules: String): String =
    if !Files.isDirectory(Path.of(root)) then s"NOT FOUND OUT: no folder $root"
    else
      val read = for
        g <- okay.prolog.Parse.term(goal.trim.stripSuffix(".")).map(named)
        more <- okay.prolog.Rules.parse(rules)
      yield
        val checkout = okay.prolog.code.Checkout(Path.of(root).toAbsolutePath)
        try okay.prolog.code.Question.told(g, run(checkout.on[Code, Pure, okay.prolog.Answers](
          Code.ask[Code](Code.prelude ++ more, g)(PartialFunction.empty))))
        finally checkout.close()
      read.fold("NOT FOUND OUT: " + _, identity)

  /** `calls(_, "Orders.total")` is answered by yes and one place; a model that writes it wants the names (Qwen4 wrote
   * it in 13 of its 16 goals, 2027-01-02). Of one goal alone: under a `not` a name would ask another thing */
  private def named(goal: okay.prolog.Term): okay.prolog.Term =
    import okay.prolog.Term
    goal match
      case Term.Struct(p, args) if !Set(",", ";", "->", "not").contains(p) =>
        Term.Struct(p, args.zipWithIndex.map {
          case (Term.Var(n, at), i) if n.startsWith("_") => Term.Var(s"X${i + 1}", at)
          case (other, _) => other
        })
      case other => other

  private def text(args: Json, key: String) = args.field(key).collect { case Json.Str(s) if s.nonEmpty => s }
  private def shape(required: Vector[String], fields: (String, Json)*) = Json.obj("type" -> Json.Str("object"),
    "properties" -> Json.obj(fields*), "required" -> Json.Arr(required.map(Json.Str(_))))
  private def said(kind: String, about: String) =
    Json.obj("type" -> Json.Str(kind), "description" -> Json.Str(about))
  private val folder = "root" -> said("string", "the checkout's absolute path")

  private val codeTests = Tool("code_tests",
    "Which tests reach the changed files, exactly, from the compiler's index (symdex): what to run after an edit. " +
      "Compile first. It says so when it cannot tell.",
    shape(Vector("root"), folder, "files" -> Json.obj("type" -> Json.Str("array"),
      "items" -> Json.obj("type" -> Json.Str("string")),
      "description" -> Json.Str("paths from the root; none: all that differs from the last commit"))),
    args => text(args, "root").fold("NOT FOUND OUT: root is wanted, an absolute path")(tests(_,
      args.field("files").toVector.flatMap(_.list).collect { case Json.Str(s) => s })))

  private val purpose = "Check your edits to the code: compiles it, finds the tests that reach what changed since " +
    "the last commit, runs them. Call it after editing and before you say that the work is done; mend what it " +
    "names and call it again."

  private val codeAsk = Tool("code_ask",
    "Ask about Scala or Java code in Prolog: the facts are the compiler's index and git, each answer with its file, " +
      "and what was not looked at is told from what is not there. " +
      "Who uses X itself: calls(Who, \"X\"). Which tests reach X, through any calls: tests_for(\"X\", Test). What " +
      "may break with X: affects(\"X\", What). What implements X: implementers(\"X\", What), all but the unnamed " +
      "`new X:`, which a text search finds. " +
      "Predicates: calls(A,B), calls_at(A,B,File,Line), affects(S,What), tests_for(S,Test), implementers(S,What), " +
      "defined_in(S,File), kind(S,K), " +
      "test(S), overrides(A,B), extends(A,B), changed(File), touched(S), untested(S), rerun(Test), " +
      "unused(S,File), unread(Field,File). " +
      "A name goes for a symbol: \"Orders.total\".",
    shape(Vector("root", "goal"), folder,
      "goal" -> said("string", "calls(Who, \"Orders.total\") or: touched(S), not tests_for(S, _)"),
      "rules" -> said("string", "clauses of your own, if the goal needs any")),
    args => (for root <- text(args, "root"); goal <- text(args, "goal") yield
      ask(root, goal, text(args, "rules").getOrElse(""))).getOrElse("NOT FOUND OUT: root and goal are wanted"))

  /** for an MCP client, that says its folder */
  def tools: Vector[Tool] = Vector(codeTests, codeAsk, Tool("code_check", purpose, shape(Vector("root"), folder),
    args => text(args, "root").fold(Verdict.Unknown("root is wanted, an absolute path"))(verdict).text))

  /** for a model at work in a folder that may be built: there is nothing to say */
  def tool(root: String): Tool = Tool("code_check", purpose, shape(Vector.empty), _ => verdict(root).text)

object Checks:
  def ofUser: Checks =
    val home = Path.of(sys.props("user.home"), ".okay-mlx")
    Checks(home.resolve("checks.json"), log = Some(home.resolve("checks.jsonl")))
  private val locks = java.util.concurrent.ConcurrentHashMap[String, Object]()
  private def lock(root: String): Object = locks.computeIfAbsent(root.stripSuffix("/"), _ => Object())
