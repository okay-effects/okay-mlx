package okay.mlx

import okay.llm.*
import mlx.llm.Models
import okay.effects.json.Json

class CountSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")
  private val a = "mlx-community/Qwen3-4B-4bit"

  test("a token count does not cancel a generation of the same session"):
    assume(Models.snapshot(a).isDefined, s"$a is not in the cache")
    val backend = Switching(a)
    val tools = (0 until 60).map { i =>
      Json.obj("name" -> Json.Str(s"t$i"), "description" -> Json.Str("x" * 1000))
    }.toVector
    val ask = Programs.user("Count this while I answer.").copy(maxTokens = 32, model = Some(a), tools = tools)
    assert(Memory.heavy(ask))
    val g = backend.start(ask)
    try
      assert(g.next().isDefined)
      backend.count(ask)
      assert(g.next().isDefined)
    finally g.close()
