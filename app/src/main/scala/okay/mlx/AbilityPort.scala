package okay.mlx

import okay.effects.json.Json
import okay.llm.{Abled, Ask, Llm, Own, ToolCall}
import weft.abilities.{Abilities, Seen, Tool}
import weft.graph.loop.{Ty, TyJson}
import weft.organs.door.{Door, Models}

/** ANY LOCAL MODEL WITH ABILITIES (okay-weft specs/abilities.md): `able/<model>` is that model, able to have things
 * done exactly — a client names it and configures nothing. What a user's message holds that can be computed is computed
 * before the model answers (it only said whether there is anything); in the middle of its work the model calls the
 * abilities itself. Without the prefix a model is as it was.
 *
 * `on` answers; `readers` read (the options weighed by their logits) and write for the abilities, by the model's plain
 * name; `reply` writes a text of a type; `door` is where the loop asks. */
final class AbilityPort(on: Llm.Backend, readers: String => Models, reply: String => Abilities.Typed,
    door: () => String) extends Llm.Backend:
  import AbilityPort.*

  def name: String = on.name
  override def models: Vector[String] = on.models match
    case first +: rest => first +: (prefix + first) +: rest
    case none => none

  def count(ask: Ask): Int = able(ask).fold(on.count(ask))((plain, backend) => backend.count(plain))
  def start(ask: Ask): Llm.Generation = able(ask).fold(on.start(ask))((plain, backend) => backend.start(plain))

  private def able(ask: Ask): Option[(Ask, Llm.Backend)] = ask.model.filter(_.startsWith(prefix)).map { m =>
    val model = Option(m.stripPrefix(prefix)).filter(_.nonEmpty).getOrElse(on.name)
    val abilities = of(model)
    (ask.copy(model = Some(model)), Abled(on, abilities.tools.map(own), first(abilities, _)))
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
      case Seen.Findings(words) => Abled.First.Told(ToolCall("solve", Json.obj("task" -> Json.Str(text))), words)

  /** the loop asks the same model by its plain name */
  private def of(model: String): Abilities = Abilities(Door.root, readers(model), Abilities.loop(door(), model),
    reply(model))

  /** the tools for an MCP client: the model's own and a person's */
  def tools: Vector[Tool] = { val a = of(on.name); a.tools ++ a.managing }

object AbilityPort:
  val prefix = "able/"

  /** the port the gateway serves, whose tools are on its `/mcp`; none before it serves */
  @volatile var serving: Option[AbilityPort] = None

  /** the gateway's own models, asked through its own door */
  def of(on: Switching): AbilityPort =
    AbilityPort(on, OrganPort.models(on, _), typed, () => s"http://127.0.0.1:${ModelTools.port}")

  /** a reply under the grammar of its type: what comes before it is read once and kept, and it is decoded beside other
   * requests; `Models.score` reads it all again each time and holds the model alone */
  private def typed(model: String): Abilities.Typed = (messages, ty) =>
    val (name, kind) = ty match
      case Ty.Enum(options) => ("options", options.mkString(","))
      case other => ("schema", TyJson.kind(List(other)))
    ModelTools.complete(Json.obj("model" -> Json.Str(model), "messages" -> Json.Arr(messages),
      "max_tokens" -> Json.num(700), "temperature" -> Json.num(0), "stream" -> Json.Bool(false),
      "response_format" -> Json.obj("type" -> Json.Str("weft_grammar"), "name" -> Json.Str(name),
        "kind" -> Json.Str(kind))).render).fold(why => sys.error(why), _.trim)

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
