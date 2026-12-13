package okay.mlx

import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.nio.file.Path
import mlx.llm.Models
import okay.effects.json.Json

/** MORE MODELS ON DEMAND, each in a gateway of its own: the one stable gateway forks a child (`okay-mlx serve <free
 * port>`, the same binary, `MLX_MODEL` the model asked, no guests; its prefixes kept on disk per model like the parent's) when a client needs one more model beside the one
 * it holds, and the child goes away when nobody needs it — so two roles on two models never make one gateway swap
 * models back and forth.
 *
 *  - `POST /admin/spawn {"model": "<repo>"}` (+ `"ttl"`: its idle seconds) → `{"port": n, "model": …, "shared": bool}`: a child serving that model
 *    (the same model asked again shares the child: its count of users goes up); refused (507) when the machine has no
 *    room for it (the model's bytes + `OKAY_MLX_GUEST_MARGIN_GB`, memory pressure under 2) — the model held is never
 *    evicted — or `OKAY_MLX_SPAWN_MAX` (2) children live;
 *  - `POST /admin/spawn/release {"port": n}`: one user fewer; the last one's release stops the child;
 *  - `GET /admin/spawn`: the children (model, port, users, idle seconds).
 *
 * A child leaves by itself after `OKAY_MLX_SPAWN_IDLE_SECONDS` (600) without a request (a client that died without
 * releasing), and NOT when its parent dies: it runs detached, a restarted gateway adopts the children still alive (`adopt`, the registry
 * ~/.okay-mlx/spawn) — a promotion of the stable gateway leaves the clients' ports as they are. */
object Spawn:
  final case class Child(model: String, port: Int, pid: String, var users: Int, started: Long)

  private val children = scala.collection.mutable.LinkedHashMap.empty[Int, Child]
  @volatile private var lastRequest = System.currentTimeMillis()

  def max: Int = sys.env.get("OKAY_MLX_SPAWN_MAX").flatMap(_.toIntOption).getOrElse(2)
  def idleSeconds: Long = sys.env.get("OKAY_MLX_SPAWN_IDLE_SECONDS").flatMap(_.toLongOption).getOrElse(600L)

  /** a request came in (the child's idle clock) */
  def touch(): Unit = lastRequest = System.currentTimeMillis()

  private def sh(cmd: String): String =
    val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
    val out = scala.io.Source.fromInputStream(p.getInputStream, "UTF-8").mkString.trim
    p.waitFor(); out

  /** in a child: leave when idle too long (the parent may restart, a promotion: the child stays, the next parent adopts it) */
  def watchSelf(): Unit =
    if sys.env.contains("OKAY_MLX_PARENT") then
      val t = Thread(() =>
        while true do
          try Thread.sleep(10000L) catch case _: InterruptedException => ()
          if System.currentTimeMillis() - lastRequest > idleSeconds * 1000L then
            System.err.println(s"[Info] idle ${idleSeconds}s: leaving"); Runtime.getRuntime.halt(0))
      t.setDaemon(true); t.setName("spawn-idle"); t.start()

  private def registry: Path = Path.of(sys.props("user.home"), ".okay-mlx", "spawn")
  private def alive(pid: String): Boolean = sh(s"kill -0 $pid 2>/dev/null && echo up") == "up"

  /** a gateway starting: the children a gateway before it left running (one registry file each: pid, model, start) */
  def adopt(): Unit = if !sys.env.contains("OKAY_MLX_PARENT") then synchronized {
    try
      if java.nio.file.Files.isDirectory(registry) then
        java.nio.file.Files.list(registry).forEach { f =>
          val port = f.getFileName.toString.toIntOption
          val parts = java.nio.file.Files.readString(f).trim.split('\t')
          if port.isEmpty || parts.length < 3 || !alive(parts(0)) || !answers(port.get) then java.nio.file.Files.deleteIfExists(f)
          else
            children(port.get) = Child(parts(1), port.get, parts(0), parts.lift(3).flatMap(_.toIntOption).filter(_ > 0).getOrElse(1), parts(2).toLong)
            System.err.println(s"[Info] adopted ${parts(1)} on ${port.get}")
        }
    catch case e: Exception => System.err.println(s"[Warn] adopting children: ${e.getMessage}")
  }

  private def freePort(): Int =
    val s = ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    try s.getLocalPort finally s.close()

  private def answers(port: Int): Boolean =
    try
      val s = Socket()
      try
        s.connect(InetSocketAddress("127.0.0.1", port), 2000); s.setSoTimeout(2000)
        s.getOutputStream.write("GET /admin/status HTTP/1.0\r\n\r\n".getBytes("UTF-8")); s.getOutputStream.flush()
        scala.io.Source.fromInputStream(s.getInputStream, "UTF-8").take(12).mkString.contains(" 200")
      finally s.close()
    catch case _: Exception => false

  /** the child loads its model now (the first request would pay for it): true when it answered 200 */
  private def load(port: Int, model: String): Boolean =
    try
      val s = Socket()
      try
        s.connect(InetSocketAddress("127.0.0.1", port), 2000); s.setSoTimeout(300000)
        val body = "{\"model\":\"" + model + "\"}"
        s.getOutputStream.write(("POST /admin/load HTTP/1.0\r\nContent-Length: " + body.length + "\r\n\r\n" + body).getBytes("UTF-8"))
        s.getOutputStream.flush()
        scala.io.Source.fromInputStream(s.getInputStream, "UTF-8").take(12).mkString.contains(" 200")
      finally s.close()
    catch case _: Exception => false

  /** the registry file of a child: pid, model, start, users - a gateway that restarts adopts the children WITH their count (a count
   * reset to one let the first of two clients to leave stop a child the other still used) */
  private def save(c: Child): Unit =
    try
      java.nio.file.Files.createDirectories(registry)
      java.nio.file.Files.writeString(registry.resolve(c.port.toString), s"${c.pid}\t${c.model}\t${c.started}\t${c.users}")
    catch case e: Exception => System.err.println(s"[Warn] registry: ${e.getMessage}")

  private def reap(): Unit = children.filterInPlace { (port, c) =>
    val up = alive(c.pid)
    if !up then java.nio.file.Files.deleteIfExists(registry.resolve(port.toString))
    up
  }

  /** (status, message) on refusal */
  def spawn(model: String, ttl: Option[Long] = None): Either[(Int, String), (Child, Boolean)] = synchronized {
    reap()
    children.values.find(_.model == model) match
      case Some(c) => c.users += 1; save(c); Right((c, true))
      case None =>
        val bytes = Models.snapshot(model).map(Memory.bytes).getOrElse(Long.MaxValue)
        val room = Memory.room
        if children.size >= max then Left((507, s"$max children live already"))
        else if Memory.pressure >= 2 || room < bytes + Switching.guestMargin then
          Left((507, f"no room for $model: needs ${bytes / 1e9}%.1f GB + margin, the machine has ${room / 1e9}%.1f GB, " +
            s"pressure ${Memory.pressure}"))
        else
          val port = freePort()
          val me = sh("ps -o comm= -p $PPID").takeWhile(_ != '\n')
          val log = Path.of(sys.props("user.home"), ".okay-mlx", s"serve-spawn-$port.log").toFile
          // detached (nohup, in the background of a shell that exits): a promotion of this gateway does not take it along;
          // the descriptors above 2 are closed first — this gateway's listening socket must not stay open in the child
          val closing = "i=3; while [ $i -lt 256 ]; do eval \"exec $i>&-\"; i=$((i+1)); done; "
          val pb = ProcessBuilder("sh", "-c", closing + s"nohup '$me' serve $port >> '${log.getPath}' 2>&1 < /dev/null & echo $$!")
          val env = pb.environment()
          env.put("MLX_MODEL", model); env.put("OKAY_MLX_GUESTS", "0")
          env.put("OKAY_MLX_PARENT", sh("echo $PPID"))
          env.put("OKAY_MLX_SPAWN_IDLE_SECONDS", ttl.filter(_ > 0).getOrElse(idleSeconds).toString)
          env.remove("OKAY_MLX_MONITOR_PORT"); env.remove("OKAY_MLX_UNLOAD_AFTER")
          // a child never unloads by itself (its own idle exit gives the memory back): the owner's settings, none of them unloading
          val cfg = Path.of(sys.props("user.home"), ".okay-mlx", "spawn-models.json")
          val text = if java.nio.file.Files.exists(Settings.file) then java.nio.file.Files.readString(Settings.file) else "{}"
          java.nio.file.Files.writeString(cfg, text.replaceAll("\"unload_after_minutes\"\\s*:\\s*[0-9]+", "\"unload_after_minutes\": 0"))
          env.put("OKAY_MLX_MODELS", cfg.toString)
          pb.redirectErrorStream(true)
          val launcher = pb.start()
          val pid = scala.io.Source.fromInputStream(launcher.getInputStream, "UTF-8").mkString.trim
          launcher.waitFor()
          val deadline = System.currentTimeMillis() + 120000L
          while alive(pid) && !answers(port) && System.currentTimeMillis() < deadline do Thread.sleep(300)
          if !alive(pid) || !answers(port) || !load(port, model) then
            sh(s"kill $pid")
            Left((502, s"the child for $model did not start (see ${log.getName})"))
          else
            val c = Child(model, port, pid, 1, System.currentTimeMillis())
            children(port) = c
            save(c)
            System.err.println(s"[Info] spawned $model on $port")
            Right((c, false))
  }

  def release(port: Int): Either[String, Int] = synchronized {
    children.get(port) match
      case None => Left(s"no child on $port")
      case Some(c) =>
        c.users -= 1
        if c.users <= 0 then
          children.remove(port); sh(s"kill ${c.pid}"); java.nio.file.Files.deleteIfExists(registry.resolve(port.toString))
          System.err.println(s"[Info] released ${c.model} on $port: stopped")
        else save(c)
        Right(math.max(0, c.users))
  }

  def json: Json = synchronized {
    reap()
    Json.obj("children" -> Json.Arr(children.values.toVector.map(c => Json.obj("model" -> Json.Str(c.model),
      "port" -> Json.num(c.port.toLong), "users" -> Json.num(c.users.toLong),
      "seconds" -> Json.num((System.currentTimeMillis() - c.started) / 1000)))))
  }
