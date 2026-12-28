package okay.mlx

import okay.effects.json.Json
import okay.llm.{Ask, Llm, Timing}
import weft.graph.loop.*

/** the gateway asking its own model: in the request's name, on any thread, and stopped with it */
class InsideSuite extends munit.FunSuite:
  /** a model that answers `answer(ask)`, a character a step, and remembers in whose name it was asked */
  private final class Fake(answer: Ask => String, step: () => Unit = () => ()) extends Llm.Backend:
    @volatile var asked = Vector.empty[(Ask, String, java.lang.Boolean, Switching.Token)]
    @volatile var inner = Vector.empty[java.lang.Boolean]
    @volatile var steps = 0
    @volatile var closed = 0
    def name = "fake"
    def count(ask: Ask) = 1
    def start(ask: Ask) =
      asked :+= (ask, Switching.client.get, Switching.batch.get, Switching.token.get)
      inner :+= Switching.inner.get
      new Llm.Generation:
        private val all = answer(ask)
        private var at = 0
        def next() =
          step(); steps += 1
          if at == all.length then None else { at += 1; Some(all.substring(at - 1, at)) }
        def text = all.take(at)
        def timing = Timing(1, 1, at, 1)
        def byStop = true
        def close() = closed += 1

  private val hi = Vector(Inside.message("user", "hi"))
  private def serving[A](client: String, token: Switching.Token)(f: => A): A =
    Switching.client.set(client); Switching.batch.set(true); Switching.token.set(token)
    try f finally { Switching.client.remove(); Switching.batch.remove(); Switching.token.remove() }

  test("asked in the request's name from another thread, whose own name is put back"):
    val (b, token) = (Fake(_ => "<think>hm</think> yes "), Switching.Token())
    val inside = serving("opencode", token)(Inside.of(b))
    var said = ""
    var after: String | Null = "?"
    val t = Thread(() => { said = inside.ask(hi, 10, Some("m"))._1; after = Switching.client.get })
    t.start(); t.join()
    assertEquals(said, "yes")
    assertEquals(after, null)
    val (ask, client, batch, tok) = b.asked.head
    assertEquals((ask.model, ask.maxTokens, client, batch.booleanValue), (Some("m"), 10, "opencode", true))
    assert(tok eq token)
    assertEquals(b.inner, Vector[java.lang.Boolean](true))
    assertEquals(Switching.inner.get, null)
    assertEquals(b.closed, 1)

  test("a client gone stops it in the middle, and nothing more is asked"):
    val token = Switching.Token()
    lazy val b: Fake = Fake(_ => "a" * 1000, () => if b.steps == 5 then token.cancel())
    val inside = serving("opencode", token)(Inside.of(b))
    intercept[java.util.concurrent.CancellationException](inside.ask(hi, 10, None))
    assert(b.steps < 10, b.steps.toString)
    assertEquals(b.closed, 1)
    intercept[java.util.concurrent.CancellationException](inside.ask(hi, 10, None))
    assertEquals(b.asked.size, 1)

  test("out of time stops what is being asked"):
    val b = Fake(_ => "a" * 1000, () => Thread.sleep(5))
    intercept[java.util.concurrent.CancellationException](
      Inside.of(b).ask(hi, 10, None, until = Some(System.nanoTime() + 50_000_000L)))
    assert(b.steps < 100, b.steps.toString)

  test("a choice is held to its options, the loop's model to the types it may be of; the answer is the solver's"):
    val model = Hashing(7, List(10, 17, 3), ProbeRule.Linear(1), 7, weft.graph.loop.Ask("slot of 3", AskKind.Index(0)))
    val b = Fake(a =>
      if a.format.exists(_("name") == Json.Str("options")) then "yes" else ModelJson.encode(model).render)
    val token = Switching.Token()
    val inside = serving("opencode", token)(Inside.of(b))
    assertEquals(inside.typed(hi, 10, None, List(Ty.Enum(List("yes", "no"))))._1, "yes")
    assertEquals(b.asked.last._1.format.map(_("kind").string), Some("yes,no"))
    val r = inside.loop("m")("A table has 7 slots. Insert keys 10, 17, 3 with h(k) = k mod 7 and linear probing " +
      "step 1. At which slot does the key 3 land?", List("hashing"))
    assertEquals(r.field("by").map(_.string), Some("solver"), r.render)
    assertEquals(r.field("answer").map(_.string), Some("5"), r.render)
    assert(b.asked.tail.forall(x => x._2 == "opencode" && (x._4 eq token) && x._1.format.nonEmpty))
