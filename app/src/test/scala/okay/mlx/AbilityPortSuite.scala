package okay.mlx

import okay.effects.json.Json
import okay.llm.*
import okay.scala3.*
import okay.scala3.std.*
import weft.graph.Post
import weft.graph.loop.Ty
import weft.organs.door.Models

/** `able/<model>` over the wire: a gateway with a fake model and a client of it */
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
  private final class Fake extends Models:
    def reader = "fake"
    def write(messages: Vector[Json], attempt: Int) = "NONE"
    def score(messages: Vector[Json], options: Vector[String]) =
      options.map(o => if o == "yes" || o == "printed" then 1.0 else 0.0)

  private def first(ty: Ty): String = ty match
    case Ty.Enum(options) => options.find(_ == "yes").getOrElse(options.head)
    case other => fail(other.name)
  private val chosen: weft.abilities.Abilities.Typed = (_, ty) => ty match
    case Ty.Record(fields) => Json.Obj(fields.toVector.map((name, of) => name -> Json.Str(first(of)))).render
    case other => first(other)

  private object guessing extends Llm.Backend:
    def name = "fake"
    def count(ask: Ask) = 1
    def start(ask: Ask) = new Llm.Generation:
      private var left = Option(text)
      def next() = { val p = left; left = None; p }
      def text = "I would guess."
      def timing = Timing(1, 1, 1, 1)
      def byStop = true
      def close() = ()

  private val root = java.nio.file.Files.createTempDirectory("organs")

  private val question =
    "What does this print?\n```python\nx = 5\nfor i in range(4):\n    x = x * 3 % 17\nprint(x)\n```"
  private val tool = Json.fromText("""{"type":"function","function":{"name":"read","description":"a file",
    "parameters":{"type":"object","properties":{}}}}""")
  private def said(url: String, model: String, tools: Vector[Json] = Vector.empty): String =
    val body = Json.obj("model" -> Json.Str(model), "tools" -> Json.Arr(tools), "messages" -> Json.arr(
      Json.obj("role" -> Json.Str("user"), "content" -> Json.Str(question))))
    Json.fromText(Post.json(s"$url/v1/chat/completions", body.render))("choices").list.head("message")("content").string

  test("able/<model> computes, <model> is as it was; the same tools for an MCP client"):
    val port = AbilityPort(guessing, _ => Fake(), _ => chosen, _ => (_, _) => fail("no loop"), root = root)
    val url = gateway(port)
    assertEquals(said(url, "fake"), "I would guess.")
    assertEquals(said(url, "able/fake").linesIterator.toVector.last, "ANSWER: 14")
    // an agent, a request with tools, has them by default; `plain/` or the setting takes them away
    assertEquals(said(url, "fake", Vector(tool)).linesIterator.toVector.last, "ANSWER: 14")
    assertEquals(said(url, "plain/fake", Vector(tool)), "I would guess.")
    val asked = gateway(AbilityPort(guessing, _ => Fake(), _ => chosen, _ => (_, _) => fail("no loop"), agents = false,
      root = root))
    assertEquals(said(asked, "fake", Vector(tool)), "I would guess.")

    AbilityPort.serving = Some(port)
    try
      assertEquals(AbilityPort.specs.map(_("name").string), Vector("solve", "compute", "teach", "abilities", "suspend", "code_tests"))
      "compute" match
        case AbilityPort.Call(answer) =>
          assert(answer(Json.obj("program" -> Json.Str("print(6*7)")))._1.startsWith("PRINTED: 42"))
        case other => fail(other)
      assertEquals(AbilityPort.Call.unapply("no").isEmpty, true)
      // the code_tests tool is there, and it says when symdex is missing
      "code_tests" match
        case AbilityPort.Call(answer) =>
          val (said, _) = answer(Json.obj("files" -> Json.arr(Json.Str("app/src/main/scala/okay/mlx/Switching.scala"))))
          // symdex may or may not be installed; either way, it should not crash
          assert(said.nonEmpty)
        case other => fail(other)
    finally AbilityPort.serving = None

  test("the calculators are listed with their uses; one is tried on values, and no request confirms one"):
    val port = AbilityPort(guessing, _ => Fake(), _ => chosen, _ => (_, _) => fail("no loop"),
      root = java.nio.file.Files.createTempDirectory("organs"))
    val taught = weft.abilities.Taught(port.root)
    taught.catalogue.put(weft.abilities.Made("travel-distance", "motion", "how far a body goes at a steady speed",
      Vector(weft.abilities.Place("v", "the speed", "m/s"), weft.abilities.Place("t", "the time", "s")),
      weft.abilities.Place("d", "the distance", "m"), "v * t"))
    def entry(name: String) = port.calculators("calculators").list.find(_("name").string == name).get
    said(gateway(port), "able/fake")
    assertEquals(port.calculators("messages")("looked"), Json.num(1L))
    assertEquals(entry("run-program")("usage")("uses"), Json.num(1L))
    assertEquals(entry("travel-distance")("state").string, "waiting")
    def asked(json: String) = port.calculator(Json.fromText(json))
    assertEquals(asked("""{"action":"try","name":"travel-distance","values":{"v":"10 m/s","t":"3 s"}}""")
      .map(_("gives").string), Right("30 m"))
    List("confirm", "suspend", "remove").foreach(action =>
      assert(asked(s"""{"action":"$action","name":"travel-distance"}""").isLeft))
    assertEquals(entry("travel-distance")("state").string, "waiting")
