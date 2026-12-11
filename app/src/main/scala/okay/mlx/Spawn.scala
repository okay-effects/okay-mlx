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
 * releasing), and when its parent dies (`OKAY_MLX_PARENT`). */
object Spawn:
  final case class Child(model: String, port: Int, proc: Process, var users: Int, started: Long)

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

  /** in a child: leave when the parent dies or when idle too long */
  def watchSelf(): Unit =
    sys.env.get("OKAY_MLX_PARENT").flatMap(_.toLongOption).foreach { pid =>
      val t = Thread(() =>
        while true do
          try Thread.sleep(10000L) catch case _: InterruptedException => ()
          if sh(s"kill -0 $pid 2>/dev/null && echo up") != "up" then
            System.err.println("[Info] parent gone: leaving"); Runtime.getRuntime.halt(0)
          if System.currentTimeMillis() - lastRequest > idleSeconds * 1000L then
            System.err.println(s"[Info] idle ${idleSeconds}s: leaving"); Runtime.getRuntime.halt(0))
      t.setDaemon(true); t.setName("spawn-idle"); t.start()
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

  private def reap(): Unit = children.filterInPlace((_, c) => c.proc.isAlive)

  /** (status, message) on refusal */
  def spawn(model: String, ttl: Option[Long] = None): Either[(Int, String), (Child, Boolean)] = synchronized {
    reap()
    children.values.find(_.model == model) match
      case Some(c) => c.users += 1; Right((c, true))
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
          val pb = ProcessBuilder(me, "serve", port.toString)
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
          val log = Path.of(sys.props("user.home"), ".okay-mlx", s"serve-spawn-$port.log").toFile
          pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log))
          val proc = pb.start()
          val deadline = System.currentTimeMillis() + 120000L
          while proc.isAlive && !answers(port) && System.currentTimeMillis() < deadline do Thread.sleep(300)
          if !proc.isAlive || !answers(port) || !load(port, model) then
            proc.destroyForcibly()
            Left((502, s"the child for $model did not start (see ${log.getName})"))
          else
            val c = Child(model, port, proc, 1, System.currentTimeMillis())
            children(port) = c
            System.err.println(s"[Info] spawned $model on $port")
            Right((c, false))
  }

  def release(port: Int): Either[String, Int] = synchronized {
    children.get(port) match
      case None => Left(s"no child on $port")
      case Some(c) =>
        c.users -= 1
        if c.users <= 0 then
          children.remove(port); c.proc.destroy()
          System.err.println(s"[Info] released ${c.model} on $port: stopped")
        Right(math.max(0, c.users))
  }

  def stopAll(): Unit = synchronized { children.values.foreach(_.proc.destroy()); children.clear() }

  def json: Json = synchronized {
    reap()
    Json.obj("children" -> Json.Arr(children.values.toVector.map(c => Json.obj("model" -> Json.Str(c.model),
      "port" -> Json.num(c.port.toLong), "users" -> Json.num(c.users.toLong),
      "seconds" -> Json.num((System.currentTimeMillis() - c.started) / 1000)))))
  }
