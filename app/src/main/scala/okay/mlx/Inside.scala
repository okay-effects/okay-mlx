package okay.mlx

import okay.effects.json.Json
import okay.llm.{Ask, Llm, Reply, Sampling, Timing}
import weft.graph.loop.{ChatHost, LoopDoor, Ty, TyJson}

import java.util.concurrent.CancellationException

/** THE MODEL ASKED BY THE GATEWAY ITSELF, in this process: a call, no HTTP and no socket. What the abilities, the
 * organs and the loop ask is a part of the request being served, so it is asked in that request's name: its client,
 * its class (a batch job's prompts after a person's), its token — a client gone stops it. Through the gateway's own
 * door each question was a stranger's: client `?`, interactive, and it ran on with nobody waiting.
 *
 * Made on the request's thread (`Inside.of`); asked from any (the loop has one of its own). */
final class Inside private (on: Llm.Backend, client: Option[String], batch: java.lang.Boolean | Null,
    token: Switching.Token | Null):

  /** a model, `model` where the asker names none, as a backend for a program that asks it (`Llm.on`): each turn is
   * made whole before it is given */
  def backend(model: Option[String]): Llm.Backend = new Llm.Backend:
    def name = on.name
    def count(ask: Ask) = on.count(ask)
    def start(ask: Ask) =
      val (made, measured) = whole(ask.copy(model = ask.model.orElse(model)), None)
      new Llm.Generation:
        private var left = Option(made.content).filter(_.nonEmpty)
        def next() = { val piece = left; left = None; piece }
        def text = made.content
        def timing = measured
        def byStop = true
        def close() = ()
        override def reply(thinking: Boolean, tools: Seq[Json]) = made

  /** throws once nobody waits for this request, for work done between the questions */
  def stop(): Unit =
    if token != null && token.nn.cancelled then throw new CancellationException("the client is gone")

  /** the reply, its reasoning cut, and the tokens it cost. `until` (nanoTime): it is stopped there */
  def ask(messages: Vector[Json], max: Int, model: Option[String], format: Option[Json] = None,
      sampling: Sampling = Sampling(temperature = Some(0)), until: Option[Long] = None): (String, Int) =
    val (reply, t) = whole(Ask(Ask.systemFirst(messages), maxTokens = max, sampling = sampling, model = model,
      format = format), until)
    (reply.content.split("</think>").lastOption.getOrElse("").trim, t.tokens)

  /** a turn made whole */
  private def whole(ask: Ask, until: Option[Long]): (Reply, Timing) =
    def stopped(): Unit =
      stop()
      if until.exists(_ - System.nanoTime() < 0) then throw new CancellationException("out of time")
    named {
      stopped()
      val g = on.start(ask)
      try
        while g.next().isDefined do stopped()
        stopped()   // a generation cancelled in its prompt ends with no text: no answer, not an empty one
        val t = g.timing
        System.err.println(f"[Info] [${client.getOrElse("?")}] inside: ${t.promptTokens} in (${t.cachedTokens} " +
          f"cached), prefill ${t.prefillNanos / 1e6}%.0f ms (work ${t.prefillWorkNanos / 1e6}%.0f ms); " +
          f"${t.tokens} out in ${t.decodeNanos / 1e6}%.0f ms")
        (g.reply(ask.thinking, ask.tools), t)
      finally g.close()
    }

  /** a reply that can only be of one of these types; `temperature` over 0 for one asked anew, when the likeliest was no
   * good */
  def typed(messages: Vector[Json], max: Int, model: Option[String], shape: List[Ty],
      until: Option[Long] = None, temperature: Double = 0): (String, Int) =
    val format = shape match
      case Nil => None
      case List(Ty.Enum(options)) => Some(Inside.grammar("options", options.mkString(",")))
      case types => Some(Inside.grammar("schema", TyJson.kind(types)))
    ask(messages, max, model, format, Sampling(temperature = Some(temperature)), until)

  /** the loop on a task of one of `classes`, for `seconds` at most: past them it asks nothing more, and what it is
   * asking then is stopped */
  def loop(model: String, seconds: Int = 120): (String, List[String]) => Json = (text, classes) =>
    val until = System.nanoTime() + seconds * 1_000_000_000L
    def host = new ChatHost((system: String, user: String, max: Int, shape: List[Ty]) =>
      typed(Vector(Inside.message("system", system), Inside.message("user", user)), max, Some(model),
        if ChatHost.grammars then shape else Nil, Some(until)), 1800)
    LoopDoor.solve(text, seconds * 1000L, host = host, classes = classes, proved = true)

  /** `f` in the name of the request this was made for, on whatever thread */
  private def named[A](f: => A): A =
    val (c, b, t, i) = (Switching.client.get, Switching.batch.get, Switching.token.get, Switching.inner.get)
    client.fold(Switching.client.remove())(Switching.client.set)
    Switching.batch.set(batch)
    Switching.token.set(token)
    Switching.inner.set(true)
    try f finally
      Switching.client.set(c); Switching.batch.set(b); Switching.token.set(t); Switching.inner.set(i)

object Inside:
  /** in the name of the request this thread serves */
  def of(on: Llm.Backend): Inside =
    new Inside(on, Option(Switching.client.get), Switching.batch.get, Switching.token.get)

  def message(role: String, content: String): Json =
    Json.obj("role" -> Json.Str(role), "content" -> Json.Str(content))

  private def grammar(name: String, kind: String): Json = Json.obj("type" -> Json.Str("weft_grammar"),
    "name" -> Json.Str(name), "kind" -> Json.Str(kind))
