package okay.mlx

import okay.scala3.*
import okay.llm.*
import mlx.llm.Models

/** the gateway's programs on the real model — when mlx-community/Qwen3-4B-4bit is in the HuggingFace cache */
class MlxBackendSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")
  private lazy val dir = Models.snapshot("mlx-community/Qwen3-4B-4bit")

  test("a question through Llm.on(MlxBackend)"):
    assume(dir.isDefined, "mlx-community/Qwen3-4B-4bit is not in the HuggingFace cache")
    val backend = MlxBackend.open("qwen3-4b", dir.get)
    val f = run(Llm.on(backend)(Llm.complete[Llm](Programs.user("What is the capital of France? One word.")
      .copy(maxTokens = 16))))
    assert(f.reply.content.contains("Paris"), f.reply.content)
    assert(f.byStop)

/** the gateway's models by request: the one a request names loaded in place; Claude's names never switch it */
class SwitchingSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")
  private val a = "mlx-community/Qwen3-4B-4bit"
  private val b = "mlx-community/Qwen3.5-4B-MLX-4bit"

  test("a request naming another model switches to it; claude-… and unknown names do not"):
    assume(Models.snapshot(a).isDefined && Models.snapshot(b).isDefined, s"$a and $b are not both in the cache")
    val backend = Switching(a)
    def ask(model: Option[String]) = run(Llm.on(backend)(Llm.complete[Llm](Programs.user(
      "What is the capital of France? One word.").copy(maxTokens = 16, model = model))))
    assert(ask(Some("claude-haiku-4-5")).reply.content.contains("Paris"))
    assertEquals(backend.name, a)
    assert(ask(Some(b)).reply.content.contains("Paris"))
    assertEquals(backend.name, b)
    assertEquals(backend.models.head, b)
    ask(Some("claude-rozum-mlx-community-Qwen3-4B-4bit"))
    ask(Some("nobody/no-such-model"))
    assertEquals(backend.name, b)
    ask(Some(a))
    assertEquals(backend.name, a)

  test("a switch waits for the old model's generation to end"):
    assume(Models.snapshot(a).isDefined && Models.snapshot(b).isDefined, s"$a and $b are not both in the cache")
    val backend = Switching(a)
    val g = backend.start(Programs.user("Count from one to twenty.").copy(maxTokens = 64, model = Some(a)))
    g.next()
    val switched = scala.concurrent.Promise[String]()
    val other: Runnable = () =>
      backend.count(Programs.user("hi").copy(model = Some(b)))
      switched.success(backend.name)
    Thread(other).start()
    Thread.sleep(1500)
    assert(!switched.isCompleted, "switched while a generation ran on the old model")
    Iterator.continually(g.next()).takeWhile(_.isDefined).foreach(_ => ())
    g.close()
    assertEquals(scala.concurrent.Await.result(switched.future, scala.concurrent.duration.Duration(2, "min")), b)

/** a model's sampling: its own, the owner's for every model, the owner's for it — in that order */
class SettingsSuite extends munit.FunSuite:
  test("the owner's settings over the model's, by model, \"*\" first"):
    val j = okay.effects.json.Json.fromText("""{"*": {"presence_penalty": 1.5, "top_k": 40},
      "a/b": {"temperature": 0.6, "presence_penalty": 0}}""")
    val model = mlx.llm.Sampling(temperature = 1.0, topP = 0.95, topK = 20)
    assertEquals(Settings.of("a/b", model, Some(j)),
      mlx.llm.Sampling(temperature = 0.6, topP = 0.95, topK = 40, presencePenalty = 0))
    assertEquals(Settings.of("c/d", model, Some(j)),
      mlx.llm.Sampling(temperature = 1.0, topP = 0.95, topK = 40, presencePenalty = 1.5))
    assertEquals(Settings.of("c/d", model, None), model)

  test("hot experts: by model, else \"*\""):
    val j = okay.effects.json.Json.fromText("""{"*": {"expert_slots": 32}, "a/b": {"expert_slots": 128}}""")
    assertEquals(Settings.expertSlots("a/b", Some(j)), 128)
    assertEquals(Settings.expertSlots("c/d", Some(j)), 32)

  test("guesses: by model, else 6"):
    val j = okay.effects.json.Json.fromText("""{"a/b": {"guesses": 0}}""")
    assertEquals(Settings.guesses("a/b", Some(j)), 0)
    assertEquals(Settings.guesses("c/d", Some(j)), 6)

/** memory as it bears on a mixture of experts: hot under pressure, whole again when it has been easy a while */
class MemorySuite extends munit.FunSuite:
  private val minute = 60L * 1000 * 1000 * 1000
  private val gb = 1000L * 1000 * 1000
  test("whole when it fits; hot when not (fewer when not half fits, or critical); whole again with room, later"):
    assertEquals(Memory.slotsFor(20 * gb, 30 * gb, 1), 0)
    assertEquals(Memory.slotsFor(20 * gb, 17 * gb, 1), 64)     // pressure normal, room short: it pages
    assertEquals(Memory.slotsFor(20 * gb, 30 * gb, 2), 64)
    assertEquals(Memory.slotsFor(20 * gb, 9 * gb, 1), 32)
    assertEquals(Memory.slotsFor(20 * gb, 30 * gb, 4), 32)
    assertEquals(Memory.slotsWanted(64, 20 * gb, 31 * gb, 1, 11 * minute), 0)
    assertEquals(Memory.slotsWanted(64, 20 * gb, 31 * gb, 1, 5 * minute), 64)
    assertEquals(Memory.slotsWanted(64, 20 * gb, 25 * gb, 1, 30 * minute), 0)
    assertEquals(Memory.slotsWanted(64, 20 * gb, 23 * gb, 1, 30 * minute), 64)    // not a fifth to spare
    assertEquals(Memory.slotsWanted(0, 20 * gb, 17 * gb, 1, 0), 64)
  test("a model loaded counts its own memory as its room; real pressure, or nothing to spare, still makes it hot"):
    val model = 204L * gb / 10 // Qwen3.6-35B-A3B-4bit
    // whole, its own 20 GB in, 6 GB free: stays whole (its own not counted, it was reloaded hot after each request)
    assertEquals(Memory.slotsWanted(0, model, Memory.roomWith(6 * gb, 20 * gb, model), 1, minute), 0)
    assertEquals(Memory.slotsWanted(0, model, 6 * gb, 1, minute), 32)
    assertEquals(Memory.slotsWanted(0, model, Memory.roomWith(6 * gb, 20 * gb, model), 2, minute), 64)
    assertEquals(Memory.slotsWanted(0, model, Memory.roomWith(gb / 2, 20 * gb, model), 1, minute), 64)
    assertEquals(Memory.roomWith(gb, 25 * gb, model), gb + model) // MLX's caches beyond the model: not its room
    // hot, its 6 GB counted: whole again after ten easy minutes
    assertEquals(Memory.slotsWanted(64, model, Memory.roomWith(19 * gb, 6 * gb, model), 1, 11 * minute), 0)
  test("the machine tells its pressure and what is free"):
    assert(Set(1, 2, 4).contains(Memory.pressure), Memory.pressure.toString)
    assert(Memory.freePercent >= 0 && Memory.freePercent <= 100)
    assert(Memory.room > 0, Memory.room.toString)
  test("a mixture of experts, or not, by its config"):
    for dir <- Models.snapshot("mlx-community/Qwen3.6-35B-A3B-4bit") do assert(Memory.mixture(dir))
    for dir <- Models.snapshot("mlx-community/Qwen3.5-9B-MLX-4bit") do assert(!Memory.mixture(dir))
  test("hot experts only for a model that keeps them: Qwen4 maps every expert and takes no slots"):
    for dir <- Models.snapshot("mlx-community/Qwen4-35B-A3B-oQ4e-mtp") do
      assert(Memory.mixture(dir))
      assert(!Memory.hotExperts(dir))
    for dir <- Models.snapshot("mlx-community/Qwen3.6-35B-A3B-4bit") do assert(Memory.hotExperts(dir))
  test("hot 64 and the room under half the model: 32 at once (Qwen4's state on 2026-12-04)"):
    val qwen4 = 35 * gb
    assertEquals(Memory.slotsWanted(64, qwen4, 16 * gb, 1, 30 * minute), 32)
    assertEquals(Memory.slotsWanted(64, qwen4, 30 * gb, 4, 30 * minute), 32)
    // 32 and the room between half and a fifth short: it stays 32 (no room to grow into)
    assertEquals(Memory.slotsWanted(32, qwen4, 30 * gb, 1, 30 * minute), 32)
  test("the room for a generation: its own reservation and those of the ones running"):
    val reserve = 3 * gb
    assert(Memory.roomFor(3 * gb, 0, reserve))
    assert(!Memory.roomFor(2 * gb, 0, reserve))
    assert(Memory.roomFor(6 * gb, 1, reserve))
    // one 117k-token stream on Qwen4 leaves 3.5 GB: a second heavy one waits rather than page with it
    assert(!Memory.roomFor(35L * gb / 10, 1, reserve))
  test("a request's size, from its text: heavy from the gate on, the tools counted"):
    import okay.effects.json.Json
    def ask(chars: Int) = Ask(Vector(Json.obj("role" -> Json.Str("user"), "content" -> Json.Str("x" * chars))))
    assert(!Memory.heavy(ask(1000)), s"${Memory.estimated(ask(1000))} tokens estimated")
    assert(Memory.heavy(ask(40000)), s"${Memory.estimated(ask(40000))} tokens estimated")
    val withTools = Ask(Vector(Json.obj("role" -> Json.Str("user"), "content" -> Json.Str("hi"))),
      tools = Vector(Json.obj("name" -> Json.Str("t"), "description" -> Json.Str("y" * 60000))))
    assert(Memory.heavy(withTools))

/** the chat template's arguments: the past think blocks kept, so a prompt's beginning stays (the prefix cache) */
class KwargsSuite extends munit.FunSuite:
  test("thinking as asked, past think blocks kept"):
    val a = Programs.user("hi")
    assertEquals(MlxBackend.kwargs(a), Map[String, Any]("enable_thinking" -> false, "preserve_thinking" -> true))

/** adapters by name: `<repo>+<adapter>` when the adapter's file for that repository is there */
class AdaptersSuite extends munit.FunSuite:
  test("a model's name split into its repository and an adapter that is there"):
    val root = java.nio.file.Files.createTempDirectory("adapters")
    val f = Adapters.path("okay", "org/model", root)
    java.nio.file.Files.createDirectories(f.getParent)
    java.nio.file.Files.write(f, Array[Byte](0))
    assertEquals(f, root.resolve("okay/org--model.safetensors"))
    assertEquals(Adapters.split("org/model+okay", root), ("org/model", Some("okay")))
    assertEquals(Adapters.split("org/model", root), ("org/model", None))
    assertEquals(Adapters.split("org/model+none", root), ("org/model+none", None)) // not there: the name as it is
    assertEquals(Adapters.split("org/other+okay", root), ("org/other+okay", None))
    assertEquals(Adapters.of("org/model", root), Vector("okay"))
    assertEquals(Adapters.of("org/other", root), Vector.empty)
