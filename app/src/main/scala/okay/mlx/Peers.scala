package okay.mlx

import java.nio.file.{Files, Path}

/** THE GATEWAYS LIVE on this machine, for one shared memory budget: each writes a heartbeat file while it runs
 * (`~/.cache/okay-mlx/gateways/gateway-<port>`), and the KV snapshots' budget is the configured one divided by how
 * many are alive: alone a gateway keeps all of it, with a second one each gets half and the excess is dropped at once
 * (`Switching`'s idle thread applies it, mlx-scala's `PrefixCache.trim`). A file not beaten for six heartbeats is
 * stale (its process gone). A gateway of an older build writes none: it counts as nobody, and the others keep more.
 *
 * OKAY_MLX_GATEWAYS: the directory; OKAY_MLX_HEARTBEAT_SECONDS (30): the beat */
object Peers:
  def dir: Path =
    sys.env.get("OKAY_MLX_GATEWAYS").map(Path.of(_))
      .orElse(sys.props.get("OKAY_MLX_GATEWAYS").map(Path.of(_)))
      .getOrElse(Path.of(sys.props("user.home"), ".cache", "okay-mlx", "gateways"))
  def heartbeatSeconds: Long =
    sys.env.get("OKAY_MLX_HEARTBEAT_SECONDS").flatMap(_.toLongOption)
      .orElse(sys.props.get("OKAY_MLX_HEARTBEAT_SECONDS").flatMap(_.toLongOption)).getOrElse(30L)
  def staleMillis: Long = heartbeatSeconds * 6 * 1000L

  @volatile private var mine: Path | Null = null

  /** this gateway joins (its port names its file): written now, beaten while it runs, removed at exit */
  def join(port: Int): Unit =
    try
      Files.createDirectories(dir)
      val f = dir.resolve(s"gateway-$port")
      Files.writeString(f, s"$port ${System.currentTimeMillis()}")
      mine = f
      try Runtime.getRuntime.addShutdownHook(Thread(() => leave())) catch case _: Throwable => ()
      val beat = Thread(() =>
        while mine != null do
          try Thread.sleep(heartbeatSeconds * 1000L) catch case _: InterruptedException => ()
          beatNow())
      beat.setDaemon(true)
      beat.start()
    catch case _: Exception => ()

  private def beatNow(): Unit = Option(mine).foreach { f =>
    try Files.writeString(f, s"${f.getFileName.toString.stripPrefix("gateway-")} ${System.currentTimeMillis()}")
    catch case _: Exception => () }

  def leave(): Unit =
    val f = mine
    mine = null
    Option(f).foreach(f => try Files.deleteIfExists(f) catch case _: Exception => ())

  /** how many gateways are alive now: the fresh heartbeat files (none when no gateway writes one, as before) */
  def live: Int =
    if !Files.isDirectory(dir) then 0
    else
      val stream = Files.list(dir)
      try
        val now = System.currentTimeMillis()
        stream.toArray.map(_.asInstanceOf[Path]).count(p =>
          p.getFileName.toString.startsWith("gateway-") && now - Files.getLastModifiedTime(p).toMillis < staleMillis)
      catch case _: Exception => 0
      finally stream.close()

  /** the machine's share this gateway may hold of `total`: all of it alone, a fraction with each other one alive */
  def share(total: Long, gateways: Int = math.max(1, live)): Long = if gateways <= 1 then total else total / gateways
