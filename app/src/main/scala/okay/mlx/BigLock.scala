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
  /** forget the cached peers and co-holders (tests change the files under it) */
  def invalidate(): Unit = synchronized { peersAt = 0L; coAt = 0L }
  private var coAt = 0L
  private var coLabel = ""
  private var coSeen = 0
  /** cached for 5 s: each live line costs a `ps` */
  def coHolders(label: String): Int = synchronized {
    val now = System.currentTimeMillis()
    if label != coLabel || now - coAt >= 5000 then { coSeen = readCoHolders(label); coLabel = label; coAt = now }
    coSeen
  }
  private def readCoHolders(label: String): Int =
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
  def active(held: => Long = 0L): Unit =
    val now = System.currentTimeMillis()
    if now - activeAt > 1000 then
      activeAt = now
      publish(held)
  /** this gateway's state for its peers: "time priority nonWeightBytes weightBytes label" (the model's own pages are
   * shared with a peer on the same label; what is beyond them — KV caches, hot copies, buffers — is this process's) */
  def publish(held: Long): Unit =
    val w = ownWeights
    if w > 0 then
      ownNonWeight = math.max(0L, held - ownBase)
      try
        Files.createDirectories(lockFile.getParent)
        Files.writeString(activeFile(pid), s"${System.currentTimeMillis()} ${if low then "low" else "normal"} $ownNonWeight $w $ownLabel")
      catch case _: Exception => ()
  @volatile private var ownWeights = 0L
  @volatile private var ownBase = 0L   // what MLX held right after the load: the weights as it counts them (mapped pages partly resident)
  @volatile private var ownLabel = ""
  @volatile var ownNonWeight = 0L
  /** a model of `label` (`weights` bytes) is in this process / gone */
  def own(label: String, weights: Long, base: Long): Unit = { ownLabel = label; ownWeights = weights; ownBase = math.min(base, weights); activeAt = 0L }
  def disown(): Unit =
    ownWeights = 0L; ownNonWeight = 0L
    try Files.deleteIfExists(activeFile(pid)) catch case _: Exception => ()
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
            val parts = try Files.readString(f).trim.split(" ", 5) catch case _: Exception => Array.empty[String]
            p.exists(_ != pid) && parts.length >= 2 && parts(1) == "normal" &&
              parts(0).toLongOption.exists(t => System.currentTimeMillis() - t < fresh)
          }
        }
      finally files.close()
    catch case _: Exception => false
  /** why a big model another process holds is not loaded here too: that one is answering now, and the two do not fit —
   * the mapped weights are shared, but each one's own memory (contexts, buffers, heap) puts the weights' pages out: a
   * second Qwen4 for a measurement took a person's request from 25 tok/s to 0.5 for five minutes (2026-12-24). The
   * service itself (launchd's, of normal priority) is never refused: it is the one a person waits on */
  def beside(shared: Boolean, busy: => Boolean, service: Boolean): Option[String] =
    Option.when(shared && !service && busy)("another gateway is answering with this model now, and two of them do " +
      "not fit in memory: ask again when it is idle")
  /** whether this process is the service a person waits on */
  def service: Boolean = !low && sys.env.get("XPC_SERVICE_NAME").exists(_.contains("okay-mlx"))

  /** a low-priority gateway before a prompt's chunk: waits while a normal peer generates (at most `maxWaitMs`);
   * the milliseconds waited */
  def yieldToPeer(maxWaitMs: Long = 1500L): Long =
    if !low || sys.env.get("OKAY_MLX_YIELD").contains("off") then 0L
    else
      val t = System.nanoTime()
      while peerBusy() && (System.nanoTime() - t) / 1_000_000L < maxWaitMs do Thread.sleep(50)
      (System.nanoTime() - t) / 1_000_000L

  // THE MEMORY SHARED between gateways, cooperatively. The machine's memory beyond a reserve is a pool; weights are
  // mapped pages (the same model counted once); what each process holds beyond them (KV caches, buffers, hot copies)
  // draws on what is left. With no peer the process is not limited. With one, each is guaranteed an equal share and
  // may take more while the other uses less. A process over its share holds its prompt's next chunk back (decode
  // steps are never held); a normal-priority gateway waits briefly then goes on, a low-priority one gives up with an
  // error saying why.
  final case class Peer(pid: Long, low: Boolean, nonWeight: Long, weights: Long, label: String)
  private var peersAt = 0L
  private var peersSeen = Vector.empty[Peer]
  def peers(): Vector[Peer] = synchronized {
    val now = System.currentTimeMillis()
    if now - peersAt >= 1000 then { peersSeen = readPeers(); peersAt = now }
    peersSeen
  }
  private def readPeers(): Vector[Peer] =
    try
      val files = java.nio.file.Files.list(lockFile.getParent)
      try
        files.iterator.asScala.flatMap { f =>
          val n = f.getFileName.toString
          if !(n.startsWith("gateway-") && n.endsWith(".active")) then None
          else
            val p = n.stripPrefix("gateway-").stripSuffix(".active").toLongOption
            val parts = try Files.readString(f).trim.split(" ", 5) catch case _: Exception => Array.empty[String]
            // alive = the file was written lately (a gateway with a model rewrites it at least every 30 s): NO process is
            // started to ask (a `ps` per file per prompt chunk exhausted the Scala Native heap); a long-dead one is removed
            val age = System.currentTimeMillis() - Files.getLastModifiedTime(f).toMillis
            if age > 600_000L then
              try Files.deleteIfExists(f) catch case _: Exception => ()
              None
            else if p.exists(_ != pid) && age < 120_000L && parts.length == 5 then
              Some(Peer(p.get, parts(1) == "low", parts(2).toLongOption.getOrElse(0L), parts(3).toLongOption.getOrElse(0L), parts(4)))
            else None
        }.toVector
      finally files.close()
    catch case _: Exception => Vector.empty

  private lazy val physical: Long = run("/usr/sbin/sysctl", "-n", "hw.memsize").toLongOption.getOrElse(0L)
  def reserve: Long = (sys.env.get("OKAY_MLX_RESERVE_GB").flatMap(_.toDoubleOption).getOrElse(6.0) * 1e9).toLong

  /** this process's allowance beyond its weights: None while nothing limits it (no peer, no model, no memory size) */
  def allowance(ps: Vector[Peer] = peers()): Option[Long] =
    if ownWeights <= 0 || physical <= 0 || ps.isEmpty then None
    else
      val others = ps.filter(_.label != ownLabel).map(p => p.label -> p.weights).toMap   // another model: its own weights
      val pool = math.max(0L, physical - reserve - ownWeights - others.values.sum)
      val peerUse = ps.map(_.nonWeight).sum
      Some(math.max(pool / (1 + ps.length), pool - peerUse))

  /** before a prompt's chunk: waits while this process is over its allowance (up to `maxWaitMs`); a low-priority one
   * still over then fails */
  def admit(): Unit =
    if sys.env.get("OKAY_MLX_SHARE").contains("off") then return
    val limit = if low then 20_000L else 5_000L
    val t = System.nanoTime()
    def over = allowance().exists(a => ownNonWeight > a)
    while over && (System.nanoTime() - t) / 1_000_000L < limit do Thread.sleep(250)
    if over then
      val a = allowance().getOrElse(0L)
      val msg = f"memory is shared with another gateway: this one holds ${ownNonWeight / 1e9}%.1f GB beyond its weights, its allowance now ${a / 1e9}%.1f GB"
      if low then throw IllegalStateException(msg + " (retry later)") else System.err.println("[Warn] " + msg + ": going on")
