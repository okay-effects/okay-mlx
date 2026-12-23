package okay.mlx

import java.nio.file.Path
import okay.scala3.*
import okay.scala3.std.*
import okay.llm.*
import okay.effects.json.Json
import mlx.llm.Models

/** okay-llm on MLX: `ask <question>` — one answer; `bench [runs] [source file]` — prefill and decode speed at three
 * prompt sizes; `serve [port]` — the gateway (OpenAI's and Anthropic's APIs, 127.0.0.1:8090). The model: MLX_MODEL
 * (a HuggingFace repository in the cache), mlx-community/Qwen3.5-4B-MLX-4bit by default — the gateway's
 * first, a request naming another (its `model`) loading that one in its place; `able [port] [url]` — the abilities
 * (`able/<model>`, and `/mcp`) before a gateway that runs, 127.0.0.1:8096 before :8090: no model of its own */
@main def okayMlx(args: String*): Unit =
  val repo = sys.env.getOrElse("MLX_MODEL", "mlx-community/Qwen3.5-4B-MLX-4bit")
  val platform = if System.getProperty("java.vm.name", "").contains("Scala Native") then "native" else "jvm"
  val stderr = (l: Level, m: String) => System.err.println(s"[$l] $m")
  /** a request's entries, its client named first ("[Info] [opencode] 17013 in, ..."): a crowd is attributed */
  def asking(client: String): (Level, String) => Unit = (l, m) => System.err.println(s"[$l] [$client] $m")
  // the gateway: the model a request names loaded in place of the one there (Switching); ask, bench: MLX_MODEL's
  lazy val switching = Switching(repo)
  lazy val backend: Llm.Backend =
    if args.headOption.contains("serve") then switching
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
      Weft.models   // asked now (the JVM takes seconds): the list of /v1/models has the weft/ models at the first look
      val port = rest.headOption.flatMap(_.toIntOption).getOrElse(8090)
      val able = AbilityPort.inside(switching)   // `able/<model>`: any model with abilities
      AbilityPort.serving = Some(able)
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
      Server.run(port) { (req, out) =>
        if !req.path.startsWith("/admin/") then Spawn.touch()   // the idle clock of a forked child
        // the gateway managed (Admin): the model loaded, unloaded, the state read
        if Admin.handles(req) then run(Http.socket(out)(Admin.route[Http](req, switching)))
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
          val streaming =
            try Json.fromText(req.body).field("stream").contains(Json.Bool(true)) catch case _: Exception => false
          val early = Early(out, token, streaming)
          try
            run(Log.to(asking(client), Level.Info)(Fresh.from(0)(Clock.system(Http.socket(early)(
              Llm.on(able)(Gateway.route[Gw](req)))))))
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
    case "able" :: rest =>
      val able = AbilityPort.before(rest.lift(1).getOrElse("http://127.0.0.1:8090").stripSuffix("/"))
      AbilityPort.serving = Some(able)
      type Gw[X] = (Llm + Http + Clock + Fresh + Log)[X]
      Server.run(rest.headOption.flatMap(_.toIntOption).getOrElse(8096)) { (req, out) =>
        try
          if Mcp.handles(req) then run(Http.socket(out)(AbilityPort.mcp[Http](req)))
          else run(Log.to(asking(Admin.clientOf(req)), Level.Info)(Fresh.from(0)(Clock.system(Http.socket(out)(
            Llm.on(able)(Gateway.route[Gw](req)))))))
        catch case _: java.io.IOException => () // the client went away
      }
    case _ => System.err.println(
      "usage: ask <question> | bench [runs] [source file] | serve [port] | able [port] [url]")
