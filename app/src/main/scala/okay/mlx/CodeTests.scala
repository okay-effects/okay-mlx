package okay.mlx

import okay.effects.json.Json
import weft.abilities.Tool

/** EXACT TEST SELECTION FROM CHANGED FILES: the impacted tests, via symdex.
 *
 * Given a list of changed source files, find the tests that cover them — not by guessing, but by asking symdex what
 * tests depend on the definitions in those files. Exact, when symdex is installed and the index is fresh.
 *
 * The tool takes `{files: ["path1", "path2"], root?: "/path/to/checkout"}` and returns a list of test classes.
 *
 * How: one `symdex serve` process (an MCP server over stdin/stdout, one JVM), asked in two rounds — `defined_in` per
 * file (every SCIP name the file defines), then a `tests_for` query per definition that name resolves to. The requests
 * go to its stdin, stdin closed; the responses come back and are matched by their JSON-RPC id. One process for the
 * whole answer — a query on its own would start a JVM (0.8 s each).
 *
 * The SCIP name of a definition is the index's own, not parsed from the source: `defined_in` hands it over, and
 * `tests_for(@dotted, T)` takes it back as a qualified name (package `/`-joined, class boundary `#`). Parameters
 * (`…#m().(param)`) and type parameters (`…#m().[R]`) are skipped — a query on either is an error.
 */
object CodeTests:
  /** the tool the model sees */
  val tool: Tool = Tool(
    "code_tests",
    "Find the tests that cover changed source files, exactly, via symdex. Give the files that changed; get back the " +
      "test classes that must run. Use this after editing code, before running tests, to know what to run.",
    Json.obj(
      "type" -> Json.Str("object"),
      "properties" -> Json.obj(
        "files" -> Json.obj(
          "type" -> Json.Str("array"),
          "description" -> Json.Str("the changed source files, as paths relative to the checkout root"),
          "items" -> Json.obj("type" -> Json.Str("string"))),
        "root" -> Json.obj(
          "type" -> Json.Str("string"),
          "description" -> Json.Str("the checkout root; defaults to the current directory"))),
      "required" -> Json.arr(Json.Str("files"))),
    args =>
      val files = args.field("files").toList.flatMap {
        case Json.Arr(items) => items.collect { case Json.Str(s) => s }
        case _ => Vector.empty[String]
      }.toVector
      val root = args.field("root").collect { case Json.Str(s) => s }.getOrElse(sys.props("user.dir"))
      solve(files, root) match
        case Right(tests) if tests.isEmpty => "No tests found for these files."
        case Right(tests) => tests.mkString("Tests to run:\n", "\n", "")
        case Left(why) => s"NOT FOUND: $why"
  )

  /** the symdex binary: ~/.symdex/current/symdex/bin/symdex */
  private def symdexBin: Option[String] =
    val home = sys.props("user.home")
    val local = s"$home/.symdex/current/symdex/bin/symdex"
    if java.nio.file.Files.isExecutable(java.nio.file.Path.of(local)) then Some(local)
    else None

  /** a SCIP name that is a queryable symbol, as symdex wants it: a parameter (`…#m().(param)`) or a type parameter
   * (`…#m().[R]`) is not one — a query on either is an error — and a constructor is asked for as its class. */
  private def queryable(scip: String): Boolean =
    !scip.matches(""".*\.\(([^)]*)\)$""") && !scip.matches(""".*\.\[([^\]]*)\]$""")

  /** a SCIP name as the dotted qualified name `tests_for(@…, T)` takes: the package and enclosing types `/`-joined and
   * `#`-split, `.` between each; a method's `().` and a field's trailing `.` dropped; a nested class's `#` becomes
   * `.`. `okay/mlx/Switching#cancelClient().` → `okay.mlx.Switching.cancelClient`; `okay/mlx/Ceiling.Holder#key.` →
   * `okay.mlx.Ceiling.Holder.key`; `okay/mlx/Ceiling.Refused#` → `okay.mlx.Ceiling.Refused`. */
  private def dotted(scip: String): String =
    val noSig = scip.replaceAll("""\(\)\.$""", "").replaceAll("""\.$""", "") // drop `().` and a trailing `.`
    val (scope, member) = noSig.indexOf('#') match
      case -1 => ("", "")
      case h => (noSig.take(h), noSig.drop(h + 1))
    val scopeDots = scope.replace('/', '.').replace('#', '.')
    val memberDots = member.replace('#', '.')
    if memberDots.isEmpty then scopeDots
    else if scopeDots.isEmpty then memberDots
    else s"$scopeDots.$memberDots"

  /** the test classes a `tests_for` answer names: the `T` of each answer, the class before its `#`, as a dotted name
   * (`okay/mlx/ControlSuite` → `okay.mlx.ControlSuite`) */
  private def testsIn(json: Json): Vector[String] =
    json.field("answers").toList.flatMap(_.list).flatMap {
      case Json.Obj(fields) => fields.collect { case ("T", Json.Str(t)) => t.split('#').head.replace('/', '.') }
      case _ => Vector.empty[String]
    }.toVector.distinct

  /** the SCIP names one file defines (`defined_in`, every one, no truncation). */
  private def definedIn(json: Json): Vector[String] =
    json.field("answers").toList.flatMap(_.list).flatMap {
      case Json.Obj(fields) => fields.collect { case ("S", Json.Str(s)) => s }
      case _ => Vector.empty[String]
    }.toVector

  /** the tests that cover the given files: every definition of every file, the tests that depend on it */
  def solve(files: Vector[String], root: String): Either[String, Vector[String]] =
    symdexBin match
      case None => Left("symdex is not installed: ~/.symdex/current/symdex/bin/symdex is missing")
      case Some(bin) =>
        // round one: every definition of every file, in one process
        val defined = ask(bin, root, files.map(f =>
          Some(("query", Json.obj(
            "goal" -> Json.Str(s"""defined_in(S, "$f")"""),
            "limit" -> Json.num(1000),
            "format" -> Json.Str("json"))))))
          .flatMap(text => parse(text).map(definedIn).toList).flatten.distinct
        // round two: one query per definition, the tests that depend on it
        val names = defined.filter(queryable).map(dotted)
        val answers = ask(bin, root, names.map(n =>
          Some(("query", Json.obj(
            "goal" -> Json.Str(s"tests_for(@$n, T)"),
            "limit" -> Json.num(1000),
            "format" -> Json.Str("json"))))))
          .flatMap(text => parse(text).map(testsIn).toList).flatten
        Right(answers.distinct.sorted)

  /** an answer's text as a JSON value, or `None` when it is not one (an error, an empty answer) */
  private def parse(text: String): Option[Json] =
    try Some(Json.fromText(text)) catch case _: Exception => None

  /** ask symdex serve the calls, in one process: the handshake, then each `(tool, arguments)`. Returns the answer
   * texts, in the order asked (an answer whose id was not asked for is dropped). */
  private def ask(bin: String, root: String, calls: Vector[Option[(String, Json)]]): Vector[String] =
    val wants = scala.collection.mutable.Map.empty[Int, Int] // id -> the call's position
    val requests = Vector.newBuilder[String]
    var next = 1
    def send(method: String, params: Json): Int =
      val id = next
      next += 1
      requests += Json.obj("jsonrpc" -> Json.Str("2.0"), "id" -> Json.num(id), "method" -> Json.Str(method),
        "params" -> params).render
      id
    send("initialize", Json.obj("protocolVersion" -> Json.Str("2024-11-05"), "capabilities" -> Json.obj(),
      "clientInfo" -> Json.obj("name" -> Json.Str("okay-mlx"), "version" -> Json.Str("1"))))
    requests += Json.obj("jsonrpc" -> Json.Str("2.0"), "method" -> Json.Str("notifications/initialized")).render
    var pos = 0
    calls.foreach {
      case Some((tool, arguments)) =>
        wants(send("tools/call", Json.obj("name" -> Json.Str(tool), "arguments" -> arguments))) = pos
        pos += 1
      case None => ()
    }
    val got = scala.collection.mutable.Map.empty[Int, String]
    try
      val proc = new ProcessBuilder(bin, "serve", "--root", root, "--lean").start()
      val writer = new Thread(() =>
        try
          val out = new java.io.PrintStream(proc.getOutputStream, true, "UTF-8")
          requests.result().foreach(r => { out.println(r); out.flush() })
        catch case _: Exception => ()
        finally try proc.getOutputStream.close() catch case _: Exception => ())
      writer.setDaemon(true)
      writer.start()
      val reader = new Thread(() =>
        try
          scala.io.Source.fromInputStream(proc.getInputStream, "UTF-8").getLines().foreach { line =>
            try
              val j = Json.fromText(line)
              for
                id <- j.field("id").map(_.int)
                text = j.field("result").toList.flatMap(_.field("content")).toList.flatMap(_.list)
                  .flatMap(_.field("text")).collect { case Json.Str(t) => t }.mkString("\n")
              do got(id) = text
            catch case _: Exception => ()
          }
        catch case _: Exception => ())
      reader.setDaemon(true)
      reader.start()
      writer.join(60000)
      reader.join(120000)
      if proc.isAlive then proc.destroy()
      proc.waitFor()
    catch case _: Exception => ()
    got.toVector.sortBy { case (id, _) => wants.getOrElse(id, Int.MaxValue) }.collect {
      case (id, text) if wants.contains(id) => text
    }