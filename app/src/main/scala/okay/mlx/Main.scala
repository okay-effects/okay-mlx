package okay.mlx

import java.nio.file.Path
import okay.scala3.*
import okay.scala3.std.*
import okay.llm.*
import okay.effects.json.Json
import mlx.llm.Models

/** okay-llm on MLX: `ask <question>` — one answer; `bench [runs] [source file]` — prefill and decode speed at three
 * prompt sizes; `serve [port]` — the gateway (OpenAI's and Anthropic's APIs, 127.0.0.1:8090);
 * `taught`, `confirm <name>`, `suspend <name> <why>` — what models were taught (TaughtCommand);
 * `lessons`, `lessons approve <id>` — what agents are told of earlier sessions (LessonsCommand);
 * `code-check hook` — an agent's edits checked as it ends its turn (CheckHook). The model: MLX_MODEL
 * (a HuggingFace repository in the cache), mlx-community/Qwen3.5-4B-MLX-4bit by default — the gateway's
 * first, a request naming another (its `model`) loading that one in its place */
@main def okayMlx(args: String*): Unit =
  if !TaughtCommand.run(args.toList) && !LessonsCommand.run(args.toList) && !CheckHook.run(args.toList) then
    serveOrAsk(args)

/** the gateway's log: each line begins with its local time and is written whole */
private[mlx] final class Stamped(to: java.io.PrintStream) extends java.io.PrintStream(to, true):
  override def println(line: String | Null): Unit =
    // Date's own text, `Mon Dec 28 10:05:03 CET 2026`: the local time without a time zone database on Native
    val bytes = s"${java.util.Date().toString.substring(4, 19)} $line\n".getBytes("UTF-8")
    to.synchronized { to.write(bytes, 0, bytes.length); to.flush() }
  override def println(x: Any | Null): Unit = println(String.valueOf(x))

/** waits until the port can be taken, 40 s at most: a gateway started afresh finds the connections of the one before it
 * still closing, and one that fell over them was started again by launchd, with a model (every 5 idle minutes) */
private def bound(port: Int): Unit =
  def free = try { java.net.ServerSocket(port, 50, java.net.InetAddress.getByName("127.0.0.1")).close(); true }
    catch case _: java.net.BindException => false
  val until = System.nanoTime() + 40_000_000_000L
  while !free && System.nanoTime() < until do Thread.sleep(500)

private def serveOrAsk(args: Seq[String]): Unit =
  val repo = sys.env.getOrElse("MLX_MODEL", "mlx-community/Qwen3.5-4B-MLX-4bit")
  val platform = if System.getProperty("java.vm.name", "").contains("Scala Native") then "native" else "jvm"
  val stderr = (l: Level, m: String) => System.err.println(s"[$l] $m")
  /** a request's entries, its client named first ("[Info] [opencode] 17013 in, ..."): a crowd is attributed */
  def asking(client: String): (Level, String) => Unit = (l, m) => System.err.println(s"[$l] [$client] $m")
  if args.headOption.contains("books") then
    return BookDoor.serve(args.lift(1).flatMap(_.toIntOption).getOrElse(8092), repo)
  // the gateway: the model a request names loaded in place of the one there (Switching); ask, bench: MLX_MODEL's
  lazy val switching = Switching(repo)
  val backend: Llm.Backend =
    if args.headOption.contains("serve") then { PleTrain.switching = switching; switching }
    else
      val dir = Models.snapshot(repo).getOrElse(sys.error(s"$repo is not in the HuggingFace cache"))
      stderr(Level.Info, s"$repo at $dir")
      MlxBackend.open(repo, dir)

  type App[X] = (Llm + Console + Clock + Log)[X]
  def go[A](p: A ! App): A = run(Log.to(stderr, Level.Info)(Clock.system(Console.stdout(Llm.on(backend)(p)))))
  args.toList match
    case "ask" :: words => go(Programs.ask[App](words.mkString(" "), 256))
    case "bench" :: rest =>
      val runs = rest.headOption.map(_.toInt).getOrElse(3)
      val source = rest.drop(1).headOption.map(Path.of(_))
        .getOrElse(Path.of(sys.props("user.home"), "work/my/okay-rust/src/typed.rs"))
      val text = run(Files.disk(Files.read[Files](source)))
      go(Programs.ask[App]("Say hello.", 8))     // warm-up: the kernels compiled
      go(Programs.bench[App](s"okay-mlx-$platform", text, Seq(400, 16000, 32000), runs, 256))
    case "serve" :: rest =>
      System.setErr(Stamped(System.err))
      Weft.models   // asked now (the JVM takes seconds): the list of /v1/models has the weft/ models at the first look
      val port = rest.headOption.flatMap(_.toIntOption).getOrElse(8090)
      val able = AbilityPort.of(switching)   // `able/<model>`: any model with abilities
      AbilityPort.serving = Some(able)
      val shelf = Books(Adapters.dir)   // `GET /v1/books`
      shelf.warm()
      val door = BookPort.of(able, switching, shelf) // `<model>+<book>`: a book's program beside the model
      OrganPort.switching = switching   // the MCP tools `organ_*` read on this gateway's models
      ModelTools.port = port   // the MCP tools `models` and `model_run` call this gateway's own door
      Peers.join(port)   // the gateways alive share the machine's KV budget (the heartbeat this process leaves)
      Spawn.watchSelf()  // a forked child (OKAY_MLX_PARENT) leaves when idle
      Spawn.adopt()      // the children a gateway before this one left running
      Sampler.start(() => Admin.status(switching))
      type Gw[X] = (Llm + Http + Clock + Fresh + Log)[X]
      // THE READ-ONLY DOOR (OKAY_MLX_MONITOR_PORT): the monitor page and its two reads on every address of the machine (a
      // phone on the same wifi), nothing else — the API, the model, Cancel, Unload stay on 127.0.0.1
      sys.env.get("OKAY_MLX_MONITOR_PORT").flatMap(_.toIntOption).foreach { port =>
        val door = Thread(() => Server.run(port, "0.0.0.0") { (req, out) =>
          val path = req.path.takeWhile(_ != '?')
          if req.method == "GET" && Set("/admin/monitor", "/admin/history", "/admin/status")(path) then
            run(Http.socket(out)(Admin.route[Http](req, switching)))
          else run(Http.socket(out)(Http.json(404, Json.obj("error" -> Json.Str("read-only: the monitor only")))))
        })
        door.setDaemon(true); door.setName("monitor-door"); door.start()
      }
      Lessons.tell()
      bound(port)
      Server.watched(port) { (req, out, leaving) =>
        val stranger = Origin.refused(req.headers)
        if stranger.isEmpty && !req.path.startsWith("/admin/") then Spawn.touch()   // the idle clock of a forked child
        if stranger.nonEmpty then
          System.err.println(s"[Warn] ${req.method} ${req.path.takeWhile(_ != '?')} refused: ${stranger.get}")
          run(Http.socket(out)(Http.json(403, Json.obj("error" -> Json.Str(stranger.get)))))
        // the gateway managed (Admin): the model loaded, unloaded, the state read
        else if Admin.handles(req) then run(Http.socket(out)(Admin.route[Http](req, switching)))
        else if BookPort.lists(req) then run(Http.socket(out)(Http.json(200, BookPort.list(shelf))))
        // MCP (Events): an agent, okay-loop, the desktop app sleep on the gateway's changes
        else if Mcp.handles(req) then
          type Ev[X] = (Events.Gauge + Clock + Http)[X]
          try run(Http.socket(out)(Clock.system(Events.Gauge.of(switching)(
            Mcp.route[Ev](req, () => Admin.status(switching), () => Lessons.json(Lessons.read()))))))
          catch case _: java.io.IOException => () // the client went away: its stream ends
        else
          // the client this thread serves, for /admin/status's generations
          val client = Admin.clientOf(req)
          Switching.client.set(client)
          Switching.batch.set(Switching.isBatch(client, req.headers.get("x-okay-class")))
          val token = Switching.Token()
          Switching.token.set(token)
          // at once, streaming or not: a write that fails tells of it late, or never
          leaving.onGone(() => token.cancel())
          val asked = try Json.fromText(req.body) catch case _: Exception => Json.Null
          val early = Early(out, token, asked.field("stream").contains(Json.Bool(true)))
          val refused = JsonSchema.refused(asked)
          try
            if refused.nonEmpty then
              // a shape the model could not be held to is said, not answered with some other text
              System.err.println(s"[Warn] [$client] ${refused.get}")
              run(Http.socket(early)(Http.json(400, Json.obj("error" -> Json.obj(
                "type" -> Json.Str("invalid_request_error"), "param" -> Json.Str("response_format"),
                "message" -> Json.Str(refused.get))))))
            else run(Log.to(asking(client), Level.Info)(Fresh.from(0)(Clock.system(Http.socket(early)(
              Llm.on(door)(Gateway.route[Gw](req)))))))
          catch
            case e: Ceiling.Refused if !early.started =>
              // no room under the memory ceiling: 503 with who holds what (the client may retry when it frees)
              System.err.println(s"[Warn] ${req.path}: ${e.getMessage}")
              val body = s"{\"error\":{\"type\":\"memory_ceiling\",\"message\":${Json.quote(e.getMessage)}}}"
              try early.write((s"HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nRetry-After: 30\r\n" +
                s"Content-Length: ${body.getBytes("UTF-8").length}\r\nConnection: close\r\n\r\n$body").getBytes("UTF-8"))
              catch case _: java.io.IOException => ()
            case e: Throwable if early.started =>
                // the head is out already: the failure is an event of the stream, not a status
                System.err.println(s"[Warn] ${req.path}: $e")
                try early.write(s"data: {\"error\":{\"message\":${Json.quote(e.toString)}}}\n\n".getBytes("UTF-8"))
                catch case _: java.io.IOException => ()
          finally
            early.close()
            token.end()
      }
    case _ => System.err.println("usage: ask <question> | bench [runs] [source file] | serve [port] | books [port]")
