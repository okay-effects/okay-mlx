package okay.mlx

import okay.effects.json.Json
import okay.llm.{Abled, Ask, Http, HttpBackend, Llm, Own, Request, ToolCall}
import okay.scala3.*
import weft.abilities.{Abilities, Seen, Tool}
import weft.graph.{Chat, Post}
import weft.organs.door.{Door, Models}

/** ANY LOCAL MODEL WITH ABILITIES (okay-weft specs/abilities.md): `able/<model>` is that model, able to have things
 * done exactly — a client names it and configures nothing. What a user's message holds that can be computed is computed
 * before the model answers (it only said whether there is anything); in the middle of its work the model calls the
 * abilities itself. Without the prefix a model is as it was.
 *
 * `on` answers, `readers` read and write for the abilities, by the model's plain name, and `door` is where the loop
 * asks. Two uses: inside the gateway (`serve`: the options weighed by their logits), and before one that runs (`able`, a
 * process with no model: the options held by a grammar). */
final class AbilityPort(on: Llm.Backend, readers: String => Models, door: () => String) extends Llm.Backend:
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
    System.err.println(f"[Info] abilities: ${seen.getClass.getSimpleName.toLowerCase}, " +
      f"${(System.nanoTime() - started) / 1e9}%.1f s")
    seen match
      case Seen.Nothing => Abled.First.Pass
      case Seen.Answer(words) => Abled.First.Said(words)
      case Seen.Findings(words) => Abled.First.Told(ToolCall("solve", Json.obj("task" -> Json.Str(text))), words)

  /** the loop asks the same model by its plain name */
  private def of(model: String): Abilities = Abilities(Door.root, readers(model), Abilities.loop(door(), model))

  /** the tools for an MCP client: the model's own and a person's */
  def tools: Vector[Tool] = { val a = of(on.name); a.tools ++ a.managing }

object AbilityPort:
  val prefix = "able/"

  /** the port this process serves, whose tools are on its `/mcp`; none before it serves */
  @volatile var serving: Option[AbilityPort] = None

  /** inside the gateway: its models, asked through its own door */
  def inside(on: Switching): AbilityPort =
    AbilityPort(on, OrganPort.models(on, _), () => s"http://127.0.0.1:${ModelTools.port}")

  /** before the gateway at `url`: no model here */
  def before(url: String): AbilityPort = AbilityPort(Upstream(url), Remote(url, _), () => url)

  /** the models behind another gateway, each asked by its name */
  private final class Upstream(url: String) extends Llm.Backend:
    override def models: Vector[String] =
      Json.fromText(Post.get(s"$url/v1/models"))("data").list.toVector.map(_("id").string)
    def name: String = models.headOption.getOrElse("")
    private def of(ask: Ask) = HttpBackend(s"$url/v1", ask.model.filter(_.nonEmpty).getOrElse(name))
    def count(ask: Ask): Int = of(ask).count(ask)
    def start(ask: Ask): Llm.Generation = of(ask).start(ask)

  /** a model over HTTP as a reader and an author. It gives no scores: the options' grammar holds the choice, and the
   * chosen one weighs 1 */
  private final class Remote(url: String, model: String) extends Models:
    private val chat = Chat(url, model)
    def reader: String = model
    private def ask(messages: Vector[Json], most: Int, kind: String, format: Option[String]) =
      val (system, rest) = messages.partition(_("role") == Json.Str("system"))
      def text(ms: Vector[Json]) = ms.map(_("content").string).mkString("\n\n")
      chat.ask(text(system), text(rest), most, kind, format)._1.trim
    def score(messages: Vector[Json], options: Vector[String]): Vector[Double] =
      val said = ask(messages, 32, options.mkString(","), Some("options"))
      options.map(o => if o == said then 1.0 else 0.0)
    def write(messages: Vector[Json], attempt: Int): String = ask(messages, 700, "", None)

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

  /** `/mcp` of the process that has the abilities alone */
  def mcp[R[_]](req: Request)(using In[Http, R]): Unit ! R =
    val m = try Json.fromText(req.body) catch case _: Exception => Json.Null
    def params(key: String) = m.field("params").flatMap(_.field(key))
    def reply(result: Json) = Http.json[R](200,
      Json.obj("jsonrpc" -> Json.Str("2.0"), "id" -> m.field("id").getOrElse(Json.Null), "result" -> result))
    def said(text: String, bad: Boolean) = reply(Json.obj(
      "content" -> Json.arr(Json.obj("type" -> Json.Str("text"), "text" -> Json.Str(text))),
      "isError" -> Json.Bool(bad)))
    m.field("method").collect { case Json.Str(x) => x } match
      case Some("initialize") => reply(Json.obj(
        "protocolVersion" -> params("protocolVersion").getOrElse(Json.Str("2025-06-18")),
        "capabilities" -> Json.obj("tools" -> Json.obj()),
        "serverInfo" -> Json.obj("name" -> Json.Str("okay-abilities"), "version" -> Json.Str("0.1"))))
      case Some("tools/list") => reply(Json.obj("tools" -> Json.Arr(specs)))
      case Some("tools/call") => params("name").collect { case Json.Str(n) => n }.getOrElse("") match
          case Call(answer) => said.tupled(answer(params("arguments").getOrElse(Json.obj())))
          case other => said(s"no tool `$other`", true)
      case Some("ping") => reply(Json.obj())
      case Some(x) if x.startsWith("notifications/") => Http.respond[R](202, "text/plain", "")
      case _ => Http.respond[R](405, "text/plain", "POST JSON-RPC to /mcp")
