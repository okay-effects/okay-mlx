package okay.mlx

import okay.effects.json.Json
import weft.organs.door.{Door, Models}

/** THE ORGANS ON THE GATEWAY'S `/mcp` (okay-weft `organs-door`, specs/organs.md §23): an agent gives facts and a
 * question, a small model of this gateway reads which relation of whom is asked, datalog derives the answer — so any
 * agent with MCP has exact answers over relations, grows the missing ones from examples, and is told when it was not
 * understood. The tools and their laws are Weft's; here only the two models they need.
 *
 * The READER is `OKAY_ORGANS_READER`, else Qwen3.5-4B (the best measured reader) when it is in the cache — a guest
 * beside a big model when the room allows; when it cannot be had the model loaded serves (the reply names which). The
 * AUTHOR of new rules is `OKAY_ORGANS_AUTHOR`, else the model loaded, asked through the gateway's own door. */
object OrganPort:
  /** the gateway's models (set by `serve`) */
  @volatile var switching: Switching | Null = null

  private val preferred = "mlx-community/Qwen3.5-4B-MLX-4bit"

  val specs: Vector[Json] = Door.specs.map(t =>
    Json.obj("name" -> Json.Str(t.name), "description" -> Json.Str(t.description), "inputSchema" -> t.schema))

  val names: Set[String] = Door.names

  /** the models of one call: `reader` is what scored it */
  private final class Gateway(on: Switching, only: Option[String] = None) extends Models:
    private var last = ""
    private val log = sys.env.contains("OKAY_ORGANS_LOG")
    def reader = last
    private val wanted = only.orElse(sys.env.get("OKAY_ORGANS_READER").orElse(Some(preferred)))

    def score(messages: Vector[Json], options: Vector[String]): Vector[Double] =
      on.using(wanted) { backend =>
        last = backend.name
        val scores = backend.score(messages, options)
        if log then System.err.println(s"[Info] organ reader $last: " +
          options.zip(scores).map((o, x) => f"$o $x%.2f").mkString(", "))
        scores
      }

    def write(messages: Vector[Json], attempt: Int): String =
      val author = only.orElse(sys.env.get("OKAY_ORGANS_AUTHOR")).map(m => "model" -> Json.Str(m)).toVector
      val body = Json.Obj(author ++ Vector("messages" -> Json.Arr(messages), "max_tokens" -> Json.num(700),
        "temperature" -> Json.num(if attempt == 1 then 0.0 else 0.7), "seed" -> Json.num(attempt * 1000),
        "stream" -> Json.Bool(false))).render
      ModelTools.complete(body).fold(why => sys.error(why), identity)

  /** one model as both the reader and the author */
  def models(on: Switching, model: String): Models = Gateway(on, Some(model))

  /** (text, is it an error) */
  def call(name: String, args: Json): (String, Boolean) =
    val on = switching
    if on == null then ("the organs need the gateway: not serving", true)
    else Door(Door.root, Gateway(on)).call(name, args)
