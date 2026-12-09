package okay.mlx

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** A PERSON'S REQUEST FIRST. The machine holds one big model at a time (mlx-scala's `BigModel`: a lock file with the
 * holder's pid); the gateway is the one an agent waits on, everything else a benchmark, a self-play round, a trainer.
 * Whoever came first kept the machine: the gateway, unloaded after its idle minutes, came back to a benchmark's
 * 12–27 GB, its request refused or its Qwen4 paging at 1 tok/s. Now, before a big model is loaded, a holder that is not
 * a gateway (`okay-mlx serve`: gateways never touch each other — stable and next share the machine) is asked to leave
 * (SIGTERM) and the lock is taken over when it is gone. OKAY_MLX_PREEMPT=off: not. The gateway also beats a heartbeat
 * file at each request (`interactive.beat` beside the lock) that mlx-scala's own `BigModel` reads, so a batch process
 * does not start a big model beside a gateway used lately */
object BigLock:
  def lockFile: Path = sys.env.get("MLX_SCALA_BIG_LOCK_FILE").orElse(sys.props.get("mlx.scala.big.lock")).map(Path.of(_))
    .getOrElse(Path.of(sys.props.getOrElse("user.home", sys.env.getOrElse("HOME", "/tmp")), ".cache", "mlx-scala",
      "big-model.lock"))
  def beatFile: Path = lockFile.resolveSibling("interactive.beat")

  private def run(cmd: String*): String =
    try
      val p = java.lang.ProcessBuilder(cmd*).redirectErrorStream(true).start()
      val out = String(p.getInputStream.readAllBytes()).trim
      p.waitFor()
      out
    catch case _: Exception => ""

  /** this process's id (Scala Native has no ProcessHandle): the parent of a shell it starts */
  lazy val pid: Long = run("/bin/sh", "-c", "echo $PPID").toLongOption.getOrElse(0L)

  def holderPid: Option[Long] =
    try Files.readString(lockFile).trim.takeWhile(_ != ' ').toLongOption catch case _: Exception => None
  def alive(p: Long): Boolean =
    try java.lang.ProcessBuilder("/bin/ps", "-p", p.toString).redirectErrorStream(true).start().waitFor() == 0
    catch case _: Exception => true
  def commandOf(p: Long): String = run("/bin/ps", "-o", "command=", "-p", p.toString)

  /** the OTHER live processes holding `label` (a model's directory) in the lock file, lines "pid [role] label": the
   * model's weights are mapped files whose pages they share, so a second gateway on the same model must not copy
   * experts into buffers of its own (each copy is memory the first one's pages then lack) */
  def coHolders(label: String): Int =
    try
      Files.readString(lockFile).linesIterator.map(_.trim).filter(_.nonEmpty).count { l =>
        val parts = l.split(" ", 3)
        parts.last == label && parts.head.toLongOption.exists(p => p != pid && alive(p))
      }
    catch case _: Exception => 0

  /** a gateway (this binary, any channel): never asked to leave */
  def isGateway(command: String): Boolean = command.contains("okay-mlx") && command.contains("serve")

  /** before a big model is loaded: a foreign live holder that is not a gateway is asked to leave and waited for (up to
   * `seconds`); whether the lock is free of one now */
  def reclaim(seconds: Int = 40): Boolean =
    if sys.env.get("OKAY_MLX_PREEMPT").contains("off") then return true
    holderPid match
      case Some(p) if p != pid && alive(p) =>
        val command = commandOf(p)
        if isGateway(command) then true   // another gateway's model: the load's own refusal says so
        else
          System.err.println(s"[Warn] big-model lock held by $p (${command.take(100)}), a gateway needs the machine: asked to leave (SIGTERM)")
          run("/bin/kill", "-TERM", p.toString)
          val until = System.nanoTime() + seconds * 1_000_000_000L
          while alive(p) && System.nanoTime() < until do Thread.sleep(500)
          if alive(p) then
            System.err.println(s"[Warn] $p did not leave in $seconds s")
            false
          else true
      case _ => true

  private var beatAt = 0L
  /** the heartbeat, at most every 5 s */
  def beat(): Unit =
    val now = System.currentTimeMillis()
    if now - beatAt > 5000 then
      beatAt = now
      try
        Files.createDirectories(beatFile.getParent)
        Files.writeString(beatFile, now.toString)
      catch case _: Exception => ()

  // GATEWAYS BESIDE EACH OTHER (stable and next, independent processes on one machine): each says while it generates
  // (`gateway-<pid>.active`: the time and its priority), and a LOW-priority one (OKAY_MLX_PRIORITY=low — next) holds
  // its prompt's next chunk back while a NORMAL one is generating, so the bulk work of a test channel does not take
  // the GPU from the service a person waits on. Decode steps are never held; a chunk waits at most `maxWaitMs`.
  def low: Boolean = sys.env.get("OKAY_MLX_PRIORITY").contains("low")
  private def activeFile(p: Long): Path = lockFile.resolveSibling(s"gateway-$p.active")
  private var activeAt = 0L
  /** this gateway is generating now (at most every second) */
  def active(): Unit =
    val now = System.currentTimeMillis()
    if now - activeAt > 1000 then
      activeAt = now
      try
        Files.createDirectories(lockFile.getParent)
        Files.writeString(activeFile(pid), s"$now ${if low then "low" else "normal"}")
      catch case _: Exception => ()
  /** another live gateway of NORMAL priority generated within `fresh` ms */
  def peerBusy(fresh: Long = 3000L): Boolean =
    try
      val dir = lockFile.getParent
      val files = java.nio.file.Files.list(dir)
      try
        files.iterator.asScala.exists { f =>
          val n = f.getFileName.toString
          n.startsWith("gateway-") && n.endsWith(".active") && {
            val p = n.stripPrefix("gateway-").stripSuffix(".active").toLongOption
            val parts = try Files.readString(f).trim.split(" ") catch case _: Exception => Array.empty[String]
            p.exists(_ != pid) && parts.length == 2 && parts(1) == "normal" &&
              parts(0).toLongOption.exists(t => System.currentTimeMillis() - t < fresh) && p.exists(alive)
          }
        }
      finally files.close()
    catch case _: Exception => false
  /** a low-priority gateway before a prompt's chunk: waits while a normal peer generates (at most `maxWaitMs`);
   * the milliseconds waited */
  def yieldToPeer(maxWaitMs: Long = 1500L): Long =
    if !low || sys.env.get("OKAY_MLX_YIELD").contains("off") then 0L
    else
      val t = System.nanoTime()
      while peerBusy() && (System.nanoTime() - t) / 1_000_000L < maxWaitMs do Thread.sleep(50)
      (System.nanoTime() - t) / 1_000_000L
