package okay.mlx

import okay.effects.json.Json
import okay.llm.{Abled, Ask, Llm, Own, ToolCall}
import weft.abilities.{Abilities, Proved, Seen, Tool, Usage}
import weft.organs.door.{Door, Models}

import java.nio.file.Path

/** ANY LOCAL MODEL WITH ABILITIES (okay-weft specs/abilities.md): `able/<model>` is that model, able to have things
 * done exactly — a client names it and configures nothing. What a user's message holds that can be computed is computed
 * before the model answers (it only said whether there is anything); in the middle of its work the model calls the
 * abilities itself. An agent (a request with tools) has them without the prefix;
 * `plain/<model>` is the model as it is, OKAY_MLX_ABLE=0 leaves only the prefix.
 *
 * `on` answers; `readers` read (the options weighed by their logits) and write for the abilities, by the model's plain
 * name; `reply` writes a text of a type; `loop` solves a task of a few classes; `proved` a task of conditions, every
 * step proved; `checks`: the folders whose edits may be checked. All are made on the thread of the
 * request they serve, and ask in its name (`Inside`). `web`: its search of the web, for a client that has none. `root`: the folder of what was taught and how it is used. */
final class AbilityPort(on: Llm.Backend, readers: String => Models, reply: String => Abilities.Typed,
    loop: String => (String, List[String]) => Json, agents: Boolean = true, val root: Path = Door.root,
    proved: String => Option[Proved] = _ => None, checks: Checks = Checks.ofUser,
    web: Option[Web] = None)
    extends Llm.Backend:
  import AbilityPort.*

  def name: String = on.name
  override def models: Vector[String] = on.models match
    case first +: rest => first +: (prefix + first) +: rest
    case none => none

  def count(ask: Ask): Int = able(ask).fold(on.count(bare(ask)))((plain, backend) => backend.count(plain))
  def start(ask: Ask): Llm.Generation = able(ask).fold(on.start(bare(ask)))((plain, backend) => backend.start(plain))

  /** the model a request wants able, by its plain name. Asked for by the prefix, or an AGENT's request, one that brings
   * tools: a script that measures a model, and the abilities' own questions, bring none and get the model as it is */
  private def wanted(ask: Ask): Option[String] =
    val m = ask.model.getOrElse("")
    if m.startsWith(prefix) then Some(m.stripPrefix(prefix))
    else Option.when(agents && ask.tools.nonEmpty && !m.startsWith(plain) && !m.startsWith("weft/"))(m)
  private def bare(ask: Ask): Ask = ask.copy(model = ask.model.map(_.stripPrefix(plain)).filter(_.nonEmpty))

  private def able(ask: Ask): Option[(Ask, Llm.Backend)] = wanted(ask).map { m =>
    val model = Option(m).filter(_.nonEmpty).getOrElse(on.name)
    val abilities = of(model)
    (ask.copy(model = Some(model), messages = round(ask.messages)), Abled(on, (abilities.tools ++ code(ask) ++ web.filterNot(_ => Web.has(ask.tools)).map(_.tool) :+
      Lessons.proposing).map(own), first(abilities, _)))
  }

  /** an agent going round in a circle is told so (`Again`) */
  private def round(messages: Vector[Json]): Vector[Json] = if !Again.on then messages else
    val (said, stale) = Again.told(messages)
    if stale >= Again.atLeast then System.err.println(s"[Info] again: $stale answers in a row brought nothing new")
    said

  /** an agent at work in a folder a person lets this gateway build is given the check of its edits (`CodeCheck`) */
  private def code(ask: Ask): Option[Tool] =
    checks.spoken(ask.messages.takeWhile(m => !m.field("role").contains(Json.Str("assistant"))).flatMap(words)
      .mkString("\n")).map(checks.tool)
  private def words(message: Json): Vector[String] = message.field("content").toVector.flatMap {
    case Json.Str(s) => Vector(s)
    case parts => parts.list.flatMap(_.field("text")).collect { case Json.Str(s) => s }
  }

  /** what the abilities make of a message before the model answers it; a failure lets it pass */
  private def first(abilities: Abilities, ask: Ask): Abled.First =
    val text = Abled.asked(ask).getOrElse("")
    val started = System.nanoTime()
    val seen = try abilities.look(text)
      catch case e: Exception => { System.err.println(s"[Warn] abilities: $e"); Seen.Nothing }
    System.err.println(f"[Info] abilities: ${seen.productPrefix.toLowerCase}, " +
      f"${(System.nanoTime() - started) / 1e9}%.1f s")
    seen match
      case Seen.Nothing => Abled.First.Pass
      case Seen.Answer(words) => Abled.First.Said(words)
      case Seen.Findings(words) => told(text, words, all = false)
      case Seen.Computed(words) => told(text, words, all = true)
  private def told(text: String, words: String, all: Boolean) =
    Abled.First.Told(ToolCall("solve", Json.obj("task" -> Json.Str(text))), words, all)

  private val usage = Usage(root)

  /** the loop asks the same model by its plain name */
  private def of(model: String): Abilities =
    val client = Option(Switching.client.get).getOrElse("?")
    Abilities(root, readers(model), loop(model), reply(model), said => System.err.println(s"[Info] abilities: $said"),
      // a count that cannot be kept is no reason to lose the answer
      used => try usage.add(used.copy(client = client))
        catch case e: java.io.IOException => System.err.println(s"[Warn] abilities: a use is not counted: $e"),
      proved = proved(model))

  /** every calculator with its state and its uses, for the panel and okay-remote (`GET /admin/calculators`) */
  def calculators: Json = of(on.name).overview(usage.all)

  /** what may be asked of the calculators by a request (`POST /admin/calculators`): `try` one on values, `make` one
   * for a question. What confirms, switches or removes one is not here: any program can send a request, and that word
   * is a person's (okay-weft specs/abilities.md §4.2) */
  def calculator(asked: Json): Either[String, Json] =
    def text(key: String) = asked.field(key).collect { case Json.Str(s) => s.trim }.filter(_.nonEmpty)
    (text("action"), text("name"), text("question")) match
      case (Some("try"), Some(name), _) =>
        val values = asked.field("values").toVector.flatMap {
          case Json.Obj(fs) => fs.toVector.collect { case (k, Json.Str(v)) => k -> v }
          case _ => Vector.empty }
        // a value it does not take is an answer too, for the person who tries
        val (key, said) = of(on.name).taught.attempt(name, values).fold("wrong" -> _, "gives" -> _)
        Right(Json.obj(key -> Json.Str(said)))
      case (Some("make"), _, Some(question)) =>
        Right(Json.obj("said" -> Json.Str(of(on.name).make(question, text("answer")))))
      case _ => Left("{\"action\": \"try\", \"name\", \"values\": {}} or {\"action\": \"make\", \"question\", " +
        "\"answer\"?} is wanted; to confirm, switch or remove one is a person's: in the panel, in a terminal " +
        "(okay-mlx confirm) or in okay-remote")

  /** the tools for an MCP client: the model's own, a person's, and those for code */
  def tools: Vector[Tool] = { val a = of(on.name); a.tools ++ a.managing ++ checks.tools ++ web.map(_.tool) }

object AbilityPort:
  val prefix = "able/"
  /** the model with no abilities, for an agent too */
  val plain = "plain/"

  /** the port the gateway serves, whose tools are on its `/mcp`; none before it serves */
  @volatile var serving: Option[AbilityPort] = None

  /** the gateway's own models, asked in this process */
  def of(on: Switching): AbilityPort =
    AbilityPort(on, OrganPort.models(on, _), typed(on, _), Inside.of(on).loop(_),
      !sys.env.get("OKAY_MLX_ABLE").contains("0"), proved = m => Some(proof(on, m)),
      web = Option.when(Web.on)(Web()))

  /** the solver of tasks of conditions: it reads by the same model, and stops when the client is gone */
  private def proof(on: Llm.Backend, model: String): Proved =
    val inside = Inside.of(on)
    Proved((system, user, ty, temperature) => inside.typed(Vector(Inside.message("system", system),
      Inside.message("user", user)), 1500, Some(model), List(ty), temperature = temperature)._1, () => inside.stop())

  /** a reply under the grammar of its type: what comes before it is read once and kept, and it is decoded beside other
   * requests; `Models.score` reads it all again each time and holds the model alone */
  private def typed(on: Llm.Backend, model: String): Abilities.Typed =
    val inside = Inside.of(on)
    (messages, ty) => inside.typed(messages, 700, Some(model), List(ty))._1

  private def own(t: Tool): Own = Own(Json.obj("type" -> Json.Str("function"), "function" -> Json.obj(
    "name" -> Json.Str(t.name), "description" -> Json.Str(t.description), "parameters" -> t.schema)), t.call)

  /** the tools of `/mcp` */
  def specs: Vector[Json] = serving.toVector.flatMap(_.tools).map(t =>
    Json.obj("name" -> Json.Str(t.name), "description" -> Json.Str(t.description), "inputSchema" -> t.schema))

  /** a tool's name as what answers its call: (text, is it an error) */
  object Call:
    def unapply(name: String): Option[Json => (String, Boolean)] =
      serving.flatMap(_.tools.find(_.name == name)).map(t => args =>
        try (t.call(args), false) catch case e: Exception => (s"$name failed: ${e.getMessage}", true))
