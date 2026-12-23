package okay.mlx

import okay.effects.json.Json
import okay.llm.{Abled, Ask, Llm, Own, ToolCall}
import weft.abilities.{Abilities, Seen, Tool}
import weft.organs.door.Door

/** ANY MODEL OF THE GATEWAY WITH ABILITIES (okay-weft specs/abilities.md): `able/<model>` is that model, able to have
 * things done exactly — a client names it and configures nothing. A user's message that is a task is answered before
 * the model is asked (it only said whether there is something to compute); in the middle of its work it calls `solve`
 * and `teach` itself. Without the prefix a model is as it was. The same two are on `/mcp`, with a person's `abilities` and
 * `confirm`. */
final class AbilityPort(on: Switching) extends Llm.Backend:
  import AbilityPort.*

  def name: String = on.name
  override def models: Vector[String] = on.models match
    case first +: rest => first +: (prefix + first) +: rest
    case none => none

  def count(ask: Ask): Int = able(ask).fold(on.count(ask))((plain, backend) => backend.count(plain))
  def start(ask: Ask): Llm.Generation = able(ask).fold(on.start(ask))((plain, backend) => backend.start(plain))

  private def able(ask: Ask): Option[(Ask, Llm.Backend)] = ask.model.filter(_.startsWith(prefix)).map { m =>
    val model = Option(m.stripPrefix(prefix)).filter(_.nonEmpty).getOrElse(on.name)
    val abilities = of(on, model)
    (ask.copy(model = Some(model)), Abled(on, abilities.tools.map(own), a => first(abilities, model, a)))
  }

  /** the message looked at before the model answers it, the model itself weighing what it needs; a failure lets it
   * pass */
  private def first(abilities: Abilities, model: String, ask: Ask): Abled.First =
    val text = Abled.asked(ask).getOrElse("")
    val seen = try abilities.look(text, (ms, os) => on.using(Some(model))(_.score(ms, os)))
      catch case e: Exception => { System.err.println(s"[Warn] abilities: $e"); Seen.Nothing }
    seen match
      case Seen.Nothing => Abled.First.Pass
      case Seen.Answer(words) => Abled.First.Said(words)
      case Seen.Findings(words) => Abled.First.Told(ToolCall("solve", Json.obj("task" -> Json.Str(text))), words)

object AbilityPort:
  val prefix = "able/"

  /** the loop asks the same model, by its plain name, through this gateway's own door; organs are read by theirs */
  private def of(on: Switching, model: String): Abilities =
    Abilities(Door.root, OrganPort.models(on), Abilities.loop(s"http://127.0.0.1:${ModelTools.port}", model))

  private def own(t: Tool): Own = Own(Json.obj("type" -> Json.Str("function"), "function" -> Json.obj(
    "name" -> Json.Str(t.name), "description" -> Json.Str(t.description), "parameters" -> t.schema)), t.call)

  private def offered(on: Switching): Vector[Tool] = { val a = of(on, on.name); a.tools ++ a.managing }

  /** the tools of `/mcp`; none before the gateway serves */
  def specs: Vector[Json] = Option(OrganPort.switching).toVector.flatMap(on => offered(on.nn)).map(t =>
    Json.obj("name" -> Json.Str(t.name), "description" -> Json.Str(t.description), "inputSchema" -> t.schema))

  /** a tool's name as what answers its call: (text, is it an error) */
  object Call:
    def unapply(name: String): Option[Json => (String, Boolean)] =
      Option(OrganPort.switching).flatMap(on => offered(on.nn).find(_.name == name)).map(t => args =>
        try (t.call(args), false) catch case e: Exception => (s"$name failed: ${e.getMessage}", true))
