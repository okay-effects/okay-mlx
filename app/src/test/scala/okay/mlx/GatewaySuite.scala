package okay.mlx

import java.io.{ByteArrayOutputStream, IOException, OutputStream}
import okay.effects.json.Json
import okay.llm.Ask

/** the gateway's own pieces, no model: the stream that stays alive, the session key, the request's token */
class GatewaySuite extends munit.FunSuite:
  private def text(o: ByteArrayOutputStream) = String(o.toByteArray, "UTF-8")
  private def ask(system: String, user: String) = Ask(Vector(
    Json.obj("role" -> Json.Str("system"), "content" -> Json.Str(system)),
    Json.obj("role" -> Json.Str("user"), "content" -> Json.Str(user))))

  test("a quiet streaming request gets its head once and heartbeats; the gateway's head is dropped"):
    val out = ByteArrayOutputStream()
    val early = Early(out, Switching.Token(), streaming = true, idle = 300)
    Thread.sleep(1500)
    assert(early.started)
    val quiet = text(out)
    assert(quiet.startsWith("HTTP/1.1 200 OK"), quiet)
    assert(quiet.split(": keep-alive").length >= 3, quiet)
    // the gateway begins: its head is dropped, its events pass whole
    early.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n".getBytes("UTF-8"))
    early.write("data: {\"a\":1}\n\n".getBytes("UTF-8"))
    early.close()
    val all = text(out)
    assertEquals("HTTP/1.1".r.findAllIn(all).size, 1)
    assert(all.contains("data: {\"a\":1}\n\n"))

  test("a request that answers before the idle time is untouched; one that does not stream has no heartbeat"):
    val out = ByteArrayOutputStream()
    val early = Early(out, Switching.Token(), streaming = true, idle = 5000)
    early.write("HTTP/1.1 200 OK\r\n\r\nbody".getBytes("UTF-8"))
    early.close()
    assertEquals(text(out), "HTTP/1.1 200 OK\r\n\r\nbody")
    val plain = ByteArrayOutputStream()
    val e2 = Early(plain, Switching.Token(), streaming = false, idle = 100)
    Thread.sleep(500)
    e2.close()
    assertEquals(text(plain), "")

  test("a heartbeat that cannot be written means the client is gone: the token is cancelled"):
    val gone = new OutputStream:
      def write(b: Int): Unit = throw IOException("Broken pipe")
      override def write(b: Array[Byte], off: Int, len: Int): Unit = throw IOException("Broken pipe")
    val token = Switching.Token()
    var stopped = false
    token.attach(() => stopped = true)
    val early = Early(gone, token, streaming = true, idle = 200)
    Thread.sleep(1500)
    early.close()
    assert(token.cancelled)
    assert(stopped)

  test("a token cancelled before it is attached runs the action at once"):
    val token = Switching.Token()
    token.cancel()
    var ran = false
    token.attach(() => ran = true)
    assert(ran)

  test("a token ends what the request left open, once, and survives a failing closer"):
    val token = Switching.Token()
    var closed = 0
    token.onEnd(() => closed += 1)
    token.onEnd(() => sys.error("boom"))
    token.end()
    token.end()
    assertEquals(closed, 1)

  test("the session key: the same head of conversation, the same client — one session"):
    val a = Switching.sessionKey("opencode", ask("You are an agent.", "first"))
    assertEquals(Switching.sessionKey("opencode", ask("You are an agent.", "first")), a)
    assertNotEquals(Switching.sessionKey("opencode", ask("You write titles.", "first")), a)
    assertNotEquals(Switching.sessionKey("claude-cli", ask("You are an agent.", "first")), a)
    assertNotEquals(Switching.sessionKey("opencode", ask("You are an agent.", "another task")), a)
    val shared = "x" * 4000
    assertNotEquals(Switching.sessionKey("opencode", ask(shared, "first")),
      Switching.sessionKey("opencode", ask(shared + "a", "first")))

  test("the request key: only the very same request is one asked again"):
    val a = ask("You are an agent.", "first")
    val key = Switching.requestKey("opencode", a)
    assertEquals(Switching.requestKey("opencode", ask("You are an agent.", "first")), key)
    // two agents begun alike, or one agent's parallel steps: the same head, another end
    val next = a.copy(messages = a.messages :+ Json.obj("role" -> Json.Str("user"), "content" -> Json.Str("and then")))
    assertEquals(Switching.sessionKey("opencode", next), Switching.sessionKey("opencode", a))
    assertNotEquals(Switching.requestKey("opencode", next), key)
    assertNotEquals(Switching.requestKey("opencode", a.copy(maxTokens = a.maxTokens + 1)), key)
    assertNotEquals(Switching.requestKey("claude-cli", a), key)

  test("the log's lines begin with their time, a line of several threads is never cut"):
    val out = java.io.ByteArrayOutputStream()
    val log = Stamped(java.io.PrintStream(out, true, "UTF-8"))
    val ts = Vector.tabulate(4)(i => Thread(() => (0 until 50).foreach(_ => log.println(s"[Info] ${s"$i" * 40} ш"))))
    ts.foreach(_.start()); ts.foreach(_.join())
    val lines = out.toString("UTF-8").linesIterator.toVector
    assertEquals(lines.size, 200)
    val whole = """[A-Z][a-z]{2} \d\d \d\d:\d\d:\d\d \[Info\] (\d)\1{39} ш""".r
    lines.foreach(l => assert(whole.matches(l), l))

  test("once: a body runs once, whichever thread gets there first"):
    val once = MlxBackend.Once()
    val runs = java.util.concurrent.atomic.AtomicInteger(0)
    val threads = Vector.tabulate(8)(_ => Thread(() => once { runs.incrementAndGet(); Thread.sleep(20) }))
    threads.foreach(_.start())
    threads.foreach(_.join())
    assertEquals(runs.get(), 1)

  test("every channel's service gives its memory back by a restart, no other program does"):
    val stable = "io.github.okay-effects.okay-mlx"
    assert(Seq(stable, stable + "-next", stable + "-small").forall(Switching.service))
    assert(!Seq("", "0", "io.github.okay-effects.okay-mlxer", "io.github.okay-effects.okay-agent").exists(
      Switching.service))

  test("a light request gives way to a heavy one that waited long, unless a heavy one runs or its class is lower"):
    val long = 11_000_000_000L
    assert(Switching.givesWay(long, false, false, false))
    assert(Switching.givesWay(long, false, true, false))
    assert(Switching.givesWay(long, true, true, false))
    assert(!Switching.givesWay(5_000_000_000L, false, false, false), "it has only just come")
    assert(!Switching.givesWay(long, true, false, false), "a batch job's before a person's")
    assert(!Switching.givesWay(long, false, false, true), "a heavy one runs: light ones go beside it")

  test("the idle mark is per service: two gateways on one machine do not share it"):
    val home = java.nio.file.Path.of("/home/someone")
    val stable = Switching.idleFileFor(home, "io.github.okay-effects.okay-mlx")
    val next = Switching.idleFileFor(home, "io.github.okay-effects.okay-mlx-next")
    assertNotEquals(stable, next)
    assertEquals(stable.getFileName.toString, "idle-restart-io.github.okay-effects.okay-mlx")
