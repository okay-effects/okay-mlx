package okay.mlx

import okay.llm.{Ask, HttpBackend, Llm, Timing}

import java.net.{InetSocketAddress, Socket}
import java.nio.file.{Files, Path}

/** WEFT MODELS (okay-weft, the language for running models on effects): a model named `weft/<repo>` —
 * `weft/mlx-community/Qwen3-4B-4bit` — is run by Weft, not by mlx-scala's own `Model`. Weft runs on the JVM and this
 * gateway is a native binary, so the bridge is a process: the gateway starts `weft serve <repo> --port N` (its
 * OpenAI-compatible door), asks it through okay-llm's `HttpBackend`, and stops it when nothing was asked for
 * `Settings.unloadAfter` minutes (30 when that is never), on `/admin/unload`, and with the gateway. One process per
 * model; the weights are mapped files, so the page cache is shared with the gateway's own model; everything else
 * (KV, prefix cache, hot experts) is the Weft process's own and not the gateway's: no switching, guests, ladder or
 * prefix store here — a Weft model is for running code on Weft, the gateway's own models for serving.
 *
 * The weft launcher: OKAY_WEFT_BIN, else ../okay-weft/bin/weft beside this repository, else ~/.okay-weft/bin/weft;
 * OKAY_MLX_WEFT=0 turns it off. The first port tried is OKAY_MLX_WEFT_PORT (8190). Logs: ~/.okay-mlx/weft-<port>.log */
object Weft:
  val prefix = "weft/"

  def handles(model: Option[String]): Boolean = model.exists(_.startsWith(prefix))

  def disabled: Boolean = sys.env.get("OKAY_MLX_WEFT").contains("0")

  def binary: Option[Path] =
    val home = Path.of(sys.props("user.home"))
    val here = Path.of(sys.props.getOrElse("user.dir", ".")).toAbsolutePath
    (sys.env.get("OKAY_WEFT_BIN").map(Path.of(_)).toVector ++
      Vector(here.resolve("../okay-weft/bin/weft").normalize, home.resolve("work/my/okay-weft/bin/weft"),
        home.resolve(".okay-weft/bin/weft"))).find(Files.isExecutable).map(native)

  /** the NATIVE build of Weft (`sbt appNative/nativeLink`: no JVM, quick start, less memory) when it is built beside
   * the launcher; OKAY_WEFT_NATIVE=0 keeps the JVM launcher */
  private[mlx] def native(launcher: Path): Path =
    val bin = launcher.resolveSibling("../run/.native/target/scala-3.3.8/okay-weft-run").normalize
    if sys.env.get("OKAY_WEFT_NATIVE").contains("0") || !Files.isExecutable(bin) then launcher else bin

  /** the launcher wants `java` (and sbt, once, for its classpath): a service's PATH is /usr/bin:/bin — the JDK of
   * JAVA_HOME, SDKMAN's, Homebrew's and Coursier's directories are added when they are there */
  private[mlx] def toolPath: String =
    val home = sys.props("user.home")
    val more = sys.env.get("JAVA_HOME").map(_ + "/bin").toVector ++ Vector(s"$home/.sdkman/candidates/java/current/bin",
      "/opt/homebrew/bin", s"$home/Library/Application Support/Coursier/bin", s"$home/.local/share/coursier/bin")
    (more.filter(d => Files.isDirectory(Path.of(d))) ++ sys.env.get("PATH").toVector).mkString(":")

  private val firstPort = sys.env.get("OKAY_MLX_WEFT_PORT").flatMap(_.toIntOption).getOrElse(8190)

  /** a model of Weft: run IN this process (`weft.llm.WeftBackend`, port 0) or by a `weft serve` child (its port) */
  private final class Proc(val repo: String, val process: Process | Null, val port: Int, val inner: weft.llm.WeftBackend | Null):
    val http: Llm.Backend = if inner != null then inner else HttpBackend(s"http://127.0.0.1:$port/v1", repo)
    def alive: Boolean = inner != null || process.isAlive
    def kill(): Unit = if inner != null then inner.shutdown() else process.destroy()
    val since = System.currentTimeMillis()
    @volatile var used = System.nanoTime()
    @volatile var active = 0
    /** what its model holds (the files' resident size) and whose pages they are (the snapshot directory) */
    val (bytes, key) = _root_.mlx.llm.Models.snapshot(repo).fold((0L, repo))(d => (Memory.bytes(d), d.toString))

  private val procs = scala.collection.mutable.LinkedHashMap.empty[String, Proc]

  private def listening(port: Int): Boolean =
    try { val s = Socket(); try { s.connect(InetSocketAddress("127.0.0.1", port), 300); true } finally s.close() }
    catch case _: java.io.IOException => false

  /** in this process (the default; OKAY_MLX_WEFT_PROC=1: a `weft serve` child as before) */
  private def inProcess: Boolean = !sys.env.get("OKAY_MLX_WEFT_PROC").contains("1")

  private def launch(repo: String): Proc =
    if inProcess then launchHere(repo) else launchChild(repo)

  private def launchHere(repo: String): Proc =
    if disabled then sys.error("weft models are off (OKAY_MLX_WEFT=0)")
    System.err.println(s"[Info] weft: $repo in this process")
    Proc(repo, null, 0, weft.llm.WeftBackend.named(repo))

  private def launchChild(repo: String): Proc =
    val bin = if disabled then sys.error("weft models are off (OKAY_MLX_WEFT=0)") else
      binary.getOrElse(sys.error("okay-weft is not found: OKAY_WEFT_BIN, ../okay-weft/bin/weft or ~/.okay-weft/bin/weft"))
    // the port chosen under the monitor (it reads the map `stop` removes from), the launch itself outside it
    val port = synchronized {
      Iterator.from(firstPort).find(p => !listening(p) && !procs.values.exists(_.port == p)).get
    }
    val log = Path.of(sys.props("user.home"), ".okay-mlx", s"weft-$port.log")
    Files.createDirectories(log.getParent)
    System.err.println(s"[Info] weft: $repo on port $port ($bin; log $log)")
    val builder = ProcessBuilder(bin.toString, "serve", repo, "--port", port.toString)
      .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile))
    builder.environment.put("PATH", toolPath)
    val process = builder.start()
    // the server listens before it loads the model (the first request does): ready when the port answers
    val deadline = System.nanoTime() + 300_000_000_000L
    while !listening(port) do
      if !process.isAlive then sys.error(s"weft serve $repo ended (exit ${process.exitValue}); see $log")
      if System.nanoTime() > deadline then { process.destroy(); sys.error(s"weft serve $repo did not start; see $log") }
      Thread.sleep(250)
    Proc(repo, process, port, null)

  // one launch at a time, OUTSIDE the object's monitor: a launch waits for its port up to five minutes, and
  // /admin/status (state) and the reaper (stop) must not wait with it
  private val starting = new Object()

  private def proc(repo: String): Proc =
    def there: Option[Proc] = synchronized { procs.get(repo).filter(_.alive) }
    there.getOrElse(starting.synchronized {
      there match
        case Some(p) => p
        case None =>
          synchronized { procs.remove(repo) }
          // room under the memory ceiling first: idle holders give back, or a message names who holds what
          _root_.mlx.llm.Models.snapshot(repo).foreach(d => Ceiling.make(d.toString, prefix + repo, Memory.bytes(d)))
          val p = launch(repo)
          synchronized { procs(repo) = p }
          p
    })

  /** the repo a request names: `weft/<repo>`, or `weft/@<alias>` of the Workshop (`Aliases`): the session's version */
  private def repoOf(ask: Ask): String =
    val named = ask.model.get.stripPrefix(prefix)
    if !named.startsWith(Aliases.mark) then named
    else Aliases.model(named.drop(1), Switching.sessionKey(Option(Switching.client.get).getOrElse("?"), ask)).fold(sys.error, identity)

  def count(ask: Ask): Int = proc(repoOf(ask)).http.count(ask.copy(model = Some(repoOf(ask))))

  /** the generation Weft's server gives, counted as active while it goes */
  def start(ask: Ask): Llm.Generation =
    val p = proc(repoOf(ask))
    p.synchronized { p.active += 1; p.used = System.nanoTime() }
    val g = try p.http.start(ask.copy(model = Some(p.repo))) catch case e: Throwable =>
      p.synchronized(p.active -= 1); throw e
    val wrapped: Llm.Generation = new Llm.Generation:
      private var done = false
      def next(): Option[String] = { p.used = System.nanoTime(); g.next() }
      def text: String = g.text
      def timing: Timing = g.timing
      def byStop: Boolean = g.byStop
      override def reply(thinking: Boolean, tools: Seq[okay.effects.json.Json]) = g.reply(thinking, tools)
      def close(): Unit = synchronized {
        if !done then
          done = true
          try g.close() finally p.synchronized { p.active -= 1; p.used = System.nanoTime() }
      }
    Option(Switching.token.get).foreach(t => t.onEnd(() => wrapped.close()))
    wrapped

  /** the models Weft can run (`weft models`, asked once in the background: the JVM takes seconds), as `weft/<repo>` */
  @volatile private var runnableNow: Vector[String] = Vector.empty
  @volatile private var asked = false
  /** the list asked again (a model was made) */
  def refresh(): Unit = asked = false
  def models: Vector[String] =
    if !asked && !disabled && (inProcess || binary.isDefined) then
      asked = true
      Thread(() =>
        try
          val out =
            if inProcess then weft.app.Main.runnable().mkString("\n")
            else
              val p = ProcessBuilder(binary.get.toString, "models").redirectErrorStream(false).start()
              val o = String(p.getInputStream.readAllBytes, "UTF-8")
              p.waitFor()
              o
          val settings = Settings.read()   // once for the list, not once a model
          runnableNow = out.linesIterator.map(_.trim).filter(_.contains("/")).filterNot(Settings.hidden(_, settings))
            .map(prefix + _).toVector
        catch case e: Exception => System.err.println(s"[Warn] weft models: ${e.getMessage}")).start()
    runnableNow ++ Aliases.names

  /** stops the idle ones (nothing asked for their unload time), or all without a generation (`all`), or all at all (`force`) */
  def stop(all: Boolean = false, force: Boolean = false): Int = synchronized {
    val now = System.nanoTime()
    val gone = procs.values.filter { p =>
      (force || p.active == 0) && (all || !p.alive ||
        now - p.used > unloadMinutes(p.repo) * 60_000_000_000L) }.toVector
    gone.foreach { p =>
      procs.remove(p.repo)
      p.kill()
      System.err.println(s"[Info] weft: ${p.repo} stopped (port ${p.port})")
    }
    gone.size
  }

  private def unloadMinutes(repo: String): Long =
    Some(Settings.unloadAfter(prefix + repo)).filter(_ > 0).getOrElse(30).toLong

  /** a Weft model generating, or asked within `within` nanoseconds: the process (it holds Weft's model in its own heap)
   * must not be restarted to give memory back — the gateway's own idle clock does not see Weft's requests */
  def busy(within: Long): Boolean = synchronized {
    val now = System.nanoTime()
    procs.values.exists(p => p.alive && (p.active > 0 || now - p.used < within)) }

  /** what runs, for /admin/status */
  def state: Vector[(String, Int, Int, Long)] = synchronized {
    procs.values.map(p => (p.repo, p.port, p.active, p.since)).toVector }

  /** what the Weft models hold, for the ceiling; and giving one back when it is idle */
  private def holders(): Vector[Ceiling.Holder] = synchronized {
    val now = System.nanoTime()
    procs.values.map(p => Ceiling.Holder("weft", prefix + p.repo, p.key, p.bytes, now - p.used, p.active > 0)).toVector }
  private def giveBack(h: Ceiling.Holder): Boolean =
    h.kind == "weft" && synchronized {
      procs.get(h.name.stripPrefix(prefix)).filter(_.active == 0).exists { p =>
        procs.remove(p.repo); p.kill(); System.err.println(s"[Info] weft: ${p.repo} stopped (memory ceiling)"); true } }
  Ceiling.register(() => holders(), giveBack)
  // the held conversations of a Weft model in this process give memory back as the ceiling nears
  weft.app.Pressure.hint = () => Ceiling.pressureHint()

  private val reaper = Thread(() => while true do { Thread.sleep(30000); try stop() catch case _: Exception => () })
  reaper.setDaemon(true)
  reaper.start()
  try Runtime.getRuntime.addShutdownHook(Thread(() => { stop(all = true, force = true); () }))
  catch case _: Throwable => ()
