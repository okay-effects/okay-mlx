package okay.mlx

import okay.effects.json.Json
import okay.llm.*
import okay.scala3.*
import okay.scala3.std.*
import weft.graph.Post

/** `able/<model>` over the wire: a gateway with a fake model, the abilities before it, a client of both */
class AbilityPortSuite extends munit.FunSuite:
  type Gw[X] = (Llm + Http + Clock + Fresh + Log)[X]

  private def serving(handle: (Request, java.io.OutputStream) => Unit): String =
    val probe = java.net.ServerSocket(0)
    val port = probe.getLocalPort
    probe.close()
    val t = Thread(() => Server.run(port)(handle))
    t.setDaemon(true)
    t.start()
    var up = false
    while !up do
      try { java.net.Socket("127.0.0.1", port).close(); up = true }
      catch case _: java.io.IOException => Thread.sleep(20)
    s"http://127.0.0.1:$port"

  private def gateway(b: Llm.Backend): String = serving((req, out) =>
    run(Log.collect()(Fresh.from(0)(Clock.system(Http.socket(out)(Llm.on(b)(Gateway.route[Gw](req)))))))
    ())

  /** a model that says yes to what the abilities ask it, and is asked for the printed value */
  private object fake extends Llm.Backend:
    @volatile var plain = 0
    def name = "fake"
    def count(ask: Ask) = 1
    def start(ask: Ask) =
      val last = ask.messages.last("content").string
      val said = if last.contains("The values:") then "printed" else if last.startsWith("The message:") then "yes"
        else { plain += 1; "I would guess." }
      new Llm.Generation:
        private var left = Option(said)
        def next() = { val p = left; left = None; p }
        def text = said
        def timing = Timing(1, 1, 1, 1)
        def byStop = true
        def close() = ()

  private val question =
    "What does this print?\n```python\nx = 5\nfor i in range(4):\n    x = x * 3 % 17\nprint(x)\n```"
  private def said(url: String, model: String): String =
    val body = Json.obj("model" -> Json.Str(model), "messages" -> Json.arr(
      Json.obj("role" -> Json.Str("user"), "content" -> Json.Str(question))))
    Json.fromText(Post.json(s"$url/v1/chat/completions", body.render))("choices").list.head("message")("content").string

  test("before a running gateway: able/<model> computes, <model> is as it was; the same tools on /mcp"):
    val port = AbilityPort.before(gateway(fake))
    val url = gateway(port)
    assertEquals(port.models.take(2).toVector, Vector("fake", "able/fake"))
    assertEquals(said(url, "fake"), "I would guess.")
    assertEquals(fake.plain, 1)
    assertEquals(said(url, "able/fake").linesIterator.toVector.last, "ANSWER: 14")
    assertEquals(fake.plain, 1) // the model only chose

    AbilityPort.serving = Some(port)
    try
      val mcp = serving((req, out) => run(Http.socket(out)(AbilityPort.mcp[Http](req))))
      def call(body: String) = Json.fromText(Post.json(s"$mcp/mcp", body))("result")
      assertEquals(call("""{"id":1,"method":"tools/list"}""")("tools").list.toVector.map(_("name").string),
        Vector("solve", "compute", "teach", "abilities", "confirm"))
      val r = call("""{"id":2,"method":"tools/call",
        "params":{"name":"compute","arguments":{"program":"print(6*7)"}}}""")
      assert(r("content").list.head("text").string.startsWith("PRINTED: 42"), r.render)
      assertEquals(call("""{"id":3,"method":"tools/call","params":{"name":"no"}}""")("isError"), Json.Bool(true))
    finally AbilityPort.serving = None
