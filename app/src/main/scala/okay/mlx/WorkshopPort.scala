package okay.mlx

import okay.effects.json.Json
import weft.app.{Draft, Sandbox, WorkshopTools}

/** THE WORKSHOP ON THE GATEWAY'S `/mcp` (okay-weft's Workshop, `specs/agent-door.md` 3.2): an agent with MCP and no shell checks,
 * stores, runs and compares drafts of a model, asks for a promotion (`workshop_promote`: the owner's gate decides) and rolls
 * back. The tools are Weft's (`WorkshopTools`: one definition for this door and `weft workshop mcp`); here only the transport and
 * the children: a draft runs in a process of its own (`Sandbox`) started through the `weft` launcher, with this service's tool
 * PATH. A promoted alias is then a model name of this gateway: `weft/@<alias>` (`Aliases`). Not here: approving (the owner's
 * `weft workshop approve`), and `program` drafts (they compile with scala-cli on a JVM classpath this binary does not have;
 * the check says so). The workshop is `WEFT_WORKSHOP_DIR` or ~/.cache/weft/workshop; WEFT_WORKSHOP_OWNERS name who may approve. */
object WorkshopPort:
  val specs: Vector[Json] = WorkshopTools.specs.map(t =>
    Json.obj("name" -> Json.Str(t.name), "description" -> Json.Str(t.description), "inputSchema" -> t.schema))

  val names: Set[String] = WorkshopTools.specs.map(_.name).toSet

  private lazy val ready: Unit = Draft.launcher = Weft.binary.map(b => Seq(b.toString))

  private val launch: WorkshopTools.Launch = (cmd, ms) => Sandbox.run(cmd, ms, env = Map("PATH" -> Weft.toolPath))

  /** (text, is it an error) */
  def call(name: String, args: Json): (String, Boolean) =
    ready
    WorkshopTools.call(WorkshopTools.shop, name, args, launch)
