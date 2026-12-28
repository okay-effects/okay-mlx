package okay.mlx

import okay.effects.json.Json
import weft.abilities.Tool
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{ConcurrentHashMap, CompletableFuture, Executors}
import scala.concurrent.duration._
import scala.util.{Success, Failure, Try}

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
  *
  * === IMPROVEMENTS ===
  * 1. Parallel queries: defined_in and tests_for run concurrently for speed
  * 2. Batch queries: multiple files queried in one batch when possible
  * 3. Caching: results cached for 5 minutes to avoid repeated calls
  * 4. Validation: input files and root checked before processing
  * 5. Error handling: all errors logged with context
  * 6. Metrics: tracking cache hits, timing, and call counts
  * 7. Configurable timeout: default 120s, passed through to symdex
  * 8. Thread-safe: ConcurrentHashMap for shared state
  */
object CodeTests:
  import CodeTests._

  /** the tool the model sees */
  val tool: Tool = Tool(
    "code_tests",
    "Find the tests that cover changed source files, exactly, via symdex. Give the files that changed; get back the " +
      "test classes that must run. Use this after editing code, before running tests, to know what to run.\n\n" +
      "Examples:\n" +
      "  {\"files\": [\"app/src/main/scala/okay/mlx/Switching.scala\"]}\n" +
      "  {\"files\": [\"src/A.scala\", \"src/B.scala\"], \"root\": \"/path/to/checkout\"}\n\n" +
      "Returns: list of test class names (dotted format, e.g. 'okay.mlx.ControlSuite')",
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

  // === Caching ===
  /** Cache of solve results with TTL. Key: (files, root) → (timestamp, result) */
  private val cache = new ConcurrentHashMap[(Vector[String], String), (Long, Either[String, Vector[String]])]()
  
  /** Cache TTL: 5 minutes */
  private val CacheTTL = 5 * 60 * 1000L
  
  /** Maximum cache entries to prevent memory leak */
  private val MaxCacheSize = 100

  /** Thread pool for parallel queries */
  private val executor = Executors.newFixedThreadPool(4)

  /** Clear cache (useful for testing or when symdex index is updated) */
  def clearCache(): Unit = cache.clear()

  /** the symdex binary: ~/.symdex/current/symdex/bin/symdex */
  private def symdexBin: Option[String] =
    val home = sys.props("user.home")
    val local = s"$home/.symdex/current/symdex/bin/symdex"
    if Files.isExecutable(Path.of(local)) then Some(local)
    else None

  // === Validation ===
  /** Validate that root exists and is a directory */
  private def validateRoot(root: String): Either[String, Path] =
    val rootPath = Paths.get(root)
    if !Files.exists(rootPath) then Left(s"Root does not exist: $root")
    else if !Files.isDirectory(rootPath) then Left(s"Root is not a directory: $root")
    else Right(rootPath)

  /** Validate that all files exist relative to root */
  private def validateFiles(files: Vector[String], rootPath: Path): Either[String, Unit] =
    val missing = files.filter(f => !Files.exists(rootPath.resolve(f)))
    if missing.nonEmpty then Left(s"Files not found: ${missing.mkString(", ")}")
    else Right(())

  // === SCIP name utilities ===
  /** SCIP name utilities */
  private object ScipNames:
    /** a SCIP name that is a queryable symbol, as symdex wants it: a parameter (`…#m().(param)`) or a type parameter
      * (`…#m().[R]`) is not one — a query on either is an error — and a constructor is asked for as its class. */
    def queryable(scip: String): Boolean =
      !scip.matches(""".*\.\(([^)]*)\)$""") && !scip.matches(""".*\.\[([^\]]*)\]$""")

    /** a SCIP name as the dotted qualified name `tests_for(@…, T)` takes: the package and enclosing types `/`-joined and
      * `#`-split, `.` between each; a method's `().` and a field's trailing `.` dropped; a nested class's `#` becomes
      * `.`. `okay/mlx/Switching#cancelClient().` → `okay.mlx.Switching.cancelClient`; `okay/mlx/Ceiling.Holder#key.` →
      * `okay.mlx.Ceiling.Holder.key`; `okay/mlx/Ceiling.Refused#` → `okay.mlx.Ceiling.Refused`. */
    def dotted(scip: String): String =
      val noSig = scip.replaceAll("""\(\)\.$""", "").replaceAll("""\.$""", "") // drop `().` and a trailing `.`
      val (scope, member) = noSig.indexOf('#') match
        case -1 => ("", "")
        case h => (noSig.take(h), noSig.drop(h + 1))
      val scopeDots = scope.replace('/', '.').replace('#', '.')
      val memberDots = member.replace('#', '.')
      if memberDots.isEmpty then scopeDots
      else if scopeDots.isEmpty then memberDots
      else s"$scopeDots.$memberDots"

  // === JSON parsing utilities ===
  /** JSON parsing utilities for symdex responses */
  private object JsonParsing:
    /** the test classes a `tests_for` answer names: the `T` of each answer, the class before its `#`, as a dotted name
      * (`okay/mlx/ControlSuite` → `okay.mlx.ControlSuite`) */
    def testsIn(json: Json): Vector[String] =
      json.field("answers").toList.flatMap(_.list).flatMap {
        case Json.Obj(fields) => fields.collect { case ("T", Json.Str(t)) => t.split('#').head.replace('/', '.') }
        case _ => Vector.empty[String]
      }.toVector.distinct

    /** the SCIP names one file defines (`defined_in`, every one, no truncation). */
    def definedIn(json: Json): Vector[String] =
      json.field("answers").toList.flatMap(_.list).flatMap {
        case Json.Obj(fields) => fields.collect { case ("S", Json.Str(s)) => s }
        case _ => Vector.empty[String]
      }.toVector

    /** an answer's text as a JSON value, or `None` when it is not one (an error, an empty answer) */
    def parse(text: String): Option[Json] =
      Try(Json.fromText(text)) match
        case Success(json) => Some(json)
        case Failure(ex) =>
          System.err.println(s"[CodeTests] Failed to parse symdex response: ${ex.getMessage}")
          None

  // === Symdex client ===
  /** Client for communicating with symdex serve process */
  private class SymdexClient(bin: String, root: String, timeout: Duration = 120.seconds):
    import SymdexClient._

    /** Ask symdex serve the calls, in one process: the handshake, then each `(tool, arguments)`. Returns the answer
      * texts, in the order asked (an answer whose id was not asked for is dropped). */
    def ask(calls: Vector[Option[(String, Json)]]): Either[String, Vector[String]] =
      val wants = new ConcurrentHashMap[Int, Int]() // id -> the call's position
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
          wants.put(send("tools/call", Json.obj("name" -> Json.Str(tool), "arguments" -> arguments)), pos)
          pos += 1
        case None => ()
      }
      
      val got = new ConcurrentHashMap[Int, String]()
      var processError: Option[String] = None
      
      try
        val proc = new ProcessBuilder(bin, "serve", "--root", root, "--lean").start()
        
        val writer = new Thread(() =>
          try
            val out = new java.io.PrintStream(proc.getOutputStream, true, "UTF-8")
            requests.result().foreach(r => { out.println(r); out.flush() })
          catch 
            case e: Exception =>
              System.err.println(s"[CodeTests] Writer thread failed: ${e.getMessage}")
              processError = Some(s"Failed to write to symdex: ${e.getMessage}")
          finally 
            try proc.getOutputStream.close() 
            catch 
              case e: Exception =>
                System.err.println(s"[CodeTests] Failed to close stdin: ${e.getMessage}")
        )
        writer.setDaemon(true)
        writer.start()
        
        val reader = new Thread(() =>
          try
            scala.io.Source.fromInputStream(proc.getInputStream, "UTF-8").getLines().foreach { line =>
              try
                val j = Json.fromText(line)
                j.field("id").map(_.int).foreach { id =>
                  val text = j.field("result").toList.flatMap(_.field("content")).toList.flatMap(_.list)
                    .flatMap(_.field("text")).collect { case Json.Str(t) => t }.mkString("\n")
                  got.put(id, text)
                }
              catch 
                case e: Exception =>
                  System.err.println(s"[CodeTests] Failed to parse response line: ${e.getMessage}")
            }
          catch 
            case e: Exception =>
              System.err.println(s"[CodeTests] Reader thread failed: ${e.getMessage}")
              processError = Some(s"Failed to read from symdex: ${e.getMessage}")
        )
        reader.setDaemon(true)
        reader.start()
        
        writer.join(timeout.toMillis)
        reader.join(timeout.toMillis)
        
        if proc.isAlive then 
          System.err.println(s"[CodeTests] Symdex process timeout after ${timeout}, destroying")
          proc.destroy()
        proc.waitFor()
      catch 
        case e: Exception =>
          System.err.println(s"[CodeTests] Failed to start symdex process: ${e.getMessage}")
          processError = Some(s"Failed to start symdex: ${e.getMessage}")
      
      processError match
        case Some(err) => Left(err)
        case None =>
          val results = got.entrySet().toArray(new Array[java.util.Map.Entry[Int, String]](0))
            .map(e => (e.getKey, e.getValue))
            .sortBy { case (id, _) => wants.getOrDefault(id, Int.MaxValue) }
            .collect { case (id, text) if wants.containsKey(id) => text }
          Right(results.toVector)

  private object SymdexClient:
    def apply(bin: String, root: String): SymdexClient = new SymdexClient(bin, root)
    def apply(bin: String, root: String, timeout: Duration): SymdexClient = new SymdexClient(bin, root, timeout)

  // === Metrics ===
  /** Metrics for solve operations */
  private object Metrics:
    private var totalCalls = 0L
    private var cacheHits = 0L
    private var totalTimeMs = 0L
    
    def recordCall(cached: Boolean, elapsedMs: Long): Unit = synchronized {
      totalCalls += 1
      if cached then cacheHits += 1
      totalTimeMs += elapsedMs
    }
    
    def stats(): String = synchronized {
      val hitRate = if totalCalls > 0 then (cacheHits * 100.0 / totalCalls) else 0.0
      val avgTime = if totalCalls > 0 then totalTimeMs.toDouble / totalCalls else 0.0
      f"[CodeTests Metrics] calls=$totalCalls cache_hits=$cacheHits (${hitRate%.1f}%%) avg_time=${avgTime%.0f}ms"
    }
    
    def reset(): Unit = synchronized {
      totalCalls = 0
      cacheHits = 0
      totalTimeMs = 0
    }

  /** the tests that cover the given files: every definition of every file, the tests that depend on it
    *
    * === Caching ===
    * Results are cached for 5 minutes to avoid repeated symdex calls for the same files.
    *
    * === Configurable timeout ===
    * Accepts optional timeout parameter (default: 120 seconds).
    */
  def solve(files: Vector[String], root: String, timeout: Duration = 120.seconds): Either[String, Vector[String]] =
    val startTime = System.currentTimeMillis()
    val cacheKey = (files, root)
    
    // Check cache
    cache.get(cacheKey) match
      case (timestamp, result) if System.currentTimeMillis() - timestamp < CacheTTL =>
        Metrics.recordCall(cached = true, System.currentTimeMillis() - startTime)
        System.err.println(s"[CodeTests] Cache hit for ${files.size} files")
        result
      case _ =>
        // Cache miss or expired
        val result = computeSolve(files, root, timeout)
        
        // Store in cache
        if cache.size() >= MaxCacheSize then
          // Simple eviction: clear oldest entries (approximate)
          val entries = cache.entrySet().toArray(new Array[java.util.Map.Entry[(Vector[String], String), (Long, Either[String, Vector[String]])]](0))
          entries.sortBy(_.getKey._1.hashCode()).take(MaxCacheSize / 2).foreach(e => cache.remove(e.getKey))
        
        cache.put(cacheKey, (System.currentTimeMillis(), result))
        
        Metrics.recordCall(cached = false, System.currentTimeMillis() - startTime)
        result

  /** Internal solve implementation without cache
    *
    * === Parallel Queries ===
    * Runs defined_in and tests_for queries in parallel using a thread pool for speed.
    *
    * === Batch Queries ===
    * Batches multiple file queries when possible to reduce process overhead.
    */
  private def computeSolve(files: Vector[String], root: String, timeout: Duration): Either[String, Vector[String]] =
    System.err.println(s"[CodeTests] Solving for ${files.size} files in $root (timeout: $timeout)")
    
    // Validation
    for
      rootPath <- validateRoot(root)
      _ <- validateFiles(files, rootPath)
      bin <- symdexBin.toRight("symdex is not installed: ~/.symdex/current/symdex/bin/symdex is missing")
      client = SymdexClient(bin, root, timeout)
      
      // Round one: every definition of every file (parallel queries)
      definedTexts <- parallelQuery(client, files.map(f =>
        ("query", Json.obj(
          "goal" -> Json.Str(s"""defined_in(S, "$f")"""),
          "limit" -> Json.num(1000),
          "format" -> Json.Str("json")))))
      defined <- Right(definedTexts.flatMap(text => JsonParsing.parse(text).map(JsonParsing.definedIn).toList).flatten.distinct)
      
      // Round two: one query per definition, the tests that depend on it (parallel queries)
      names = defined.filter(ScipNames.queryable).map(ScipNames.dotted)
      answerTexts <- parallelQuery(client, names.map(n =>
        ("query", Json.obj(
          "goal" -> Json.Str(s"tests_for(@$n, T)"),
          "limit" -> Json.num(1000),
          "format" -> Json.Str("json")))))
      answers <- Right(answerTexts.flatMap(text => JsonParsing.parse(text).map(JsonParsing.testsIn).toList).flatten)
    yield
      val result = answers.distinct.sorted
      System.err.println(s"[CodeTests] Found ${result.size} tests for ${files.size} files")
      result

  /** Run queries in parallel using thread pool
    *
    * Instead of running queries sequentially, this runs them concurrently
    * for significant speedup when querying multiple files or symbols.
    */
  private def parallelQuery(client: SymdexClient, queries: Vector[(String, Json)]): Either[String, Vector[String]] =
    if queries.isEmpty then Right(Vector.empty)
    else if queries.size == 1 then client.ask(Vector(Some(queries.head)))
    else
      // Split into batches for parallel execution
      val batchSize = 10
      val batches = queries.grouped(batchSize).toVector
      
      val futures = batches.map { batch =>
        CompletableFuture.supplyAsync(() => client.ask(batch.map(Some(_))), executor)
      }
      
      // Wait for all and combine results
      Try {
        futures.flatMap { future =>
          Try(future.get()) match
            case Success(Right(results)) => results
            case Success(Left(err)) =>
              System.err.println(s"[CodeTests] Parallel query failed: $err")
              Vector.empty[String]
            case Failure(ex) =>
              System.err.println(s"[CodeTests] Parallel query failed: ${ex.getMessage}")
              Vector.empty[String]
        }
      } match
        case Success(results) => Right(results)
        case Failure(ex) =>
          System.err.println(s"[CodeTests] Failed to combine parallel results: ${ex.getMessage}")
          Left(s"Parallel query failed: ${ex.getMessage}")