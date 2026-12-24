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

  test("options weighed: the right one is likelier, and an option of several tokens does not depend on its neighbours"):
    assume(dir.isDefined, "mlx-community/Qwen3-4B-4bit is not in the HuggingFace cache")
    val backend = MlxBackend.open("qwen3-4b", dir.get)
    val asked = Programs.user("What is the capital of France? Answer with the city's name only.").messages
    val long = "Saint Petersburg on the Neva" // several tokens: goes on from the snapshot
    val Vector(paris, rome, far) = backend.score(asked, Vector("Paris", "Rome", long)): @unchecked
    assert(paris > rome && paris > far, s"$paris $rome $far")
    assertEqualsDouble(backend.score(asked, Vector(long)).head, far, 1e-3)

  test("kept warm: tokens through the model, nothing kept — the next question answered as before"):
    assume(dir.isDefined, "mlx-community/Qwen3-4B-4bit is not in the HuggingFace cache")
    val backend = MlxBackend.open("qwen3-4b", dir.get)
    assert(backend.warm() > 0.0)
    assert(_root_.mlx.Mlx.cacheMemory == 0L, "its buffers given back")
    val f = run(Llm.on(backend)(Llm.complete[Llm](Programs.user("What is the capital of France? One word.")
      .copy(maxTokens = 16))))
    assert(f.reply.content.contains("Paris"), f.reply.content)

/** parallel agents on one model: a session decoding keeps moving while another's long prompt is read */
class ParallelSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")
  private lazy val dir = Models.snapshot("mlx-community/Qwen3-4B-4bit")

  test("a decoding session keeps a good part of its speed while another's 6k-token prompt is read"):
    assume(dir.isDefined, "mlx-community/Qwen3-4B-4bit is not in the HuggingFace cache")
    val backend = MlxBackend.open("qwen3-4b", dir.get)
    val salt = scala.util.Random.nextLong().abs
    val filler = (1 to 600).map(i => s"line $i of run $salt: the quick brown fox jumps over the lazy dog and keeps going.").mkString(" ")
    val a = backend.start(Programs.user("Write a very long, detailed 2000-word essay about the history of Rome, with many sections.").copy(maxTokens = 3000))
    val seen = new java.util.concurrent.ConcurrentLinkedQueue[Long]()
    @volatile var stop = false
    val reader: Runnable = () => while !stop && a.next().isDefined do seen.add(System.nanoTime())
    val thread = Thread(reader)
    thread.start()
    Thread.sleep(6000)                                           // A alone
    val t0 = System.nanoTime()
    val alone = seen.toArray.map(_.asInstanceOf[Long]).count(_ >= t0 - 4_000_000_000L) / 4.0
    val b = backend.start(Programs.user(filler + " Say done.").copy(maxTokens = 4))
    val first = b.next()                                         // B's prompt read (its first token out)
    val t1 = System.nanoTime()
    while b.next().isDefined do ()
    b.close()
    stop = true
    thread.join()
    a.close()
    val secs = (t1 - t0) / 1e9
    val inWindow = seen.toArray.map(_.asInstanceOf[Long]).count(t => t >= t0 && t <= t1) / secs
    println(f"A alone $alone%.1f tok/s; B's prompt read in $secs%.1f s, A beside it $inWindow%.1f tok/s")
    assert(first.isDefined)
    // one lane in arrival order gave A one token a chunk (a tenth of its speed or less); now a third or so
    assert(inWindow >= 0.2 * alone, f"A beside B's prompt: $inWindow%.1f tok/s against $alone%.1f alone")

/** the gateway's models by request: the one a request names loaded in place; Claude's names never switch it */
class SwitchingSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")
  private val a = "mlx-community/Qwen3-4B-4bit"
  private val b = "mlx-community/Qwen3.5-4B-MLX-4bit"

  test("a light request for another model stays on the loaded one; a heavy one switches; claude-… and unknown names do not"):
    assume(Models.snapshot(a).isDefined && Models.snapshot(b).isDefined, s"$a and $b are not both in the cache")
    val backend = Switching(a)
    def ask(model: Option[String], text: String = "What is the capital of France? One word.") =
      run(Llm.on(backend)(Llm.complete[Llm](Programs.user(text).copy(maxTokens = 16, model = model))))
    assert(ask(Some("claude-haiku-4-5")).reply.content.contains("Paris"))
    assertEquals(backend.name, a)
    // light: served by the model there, which was used lately (a switch would lose its prefixes)
    assert(ask(Some(b)).reply.content.contains("Paris"))
    assertEquals(backend.name, a)
    ask(Some("claude-rozum-mlx-community-Qwen3-4B-4bit"))
    ask(Some("nobody/no-such-model"))
    assertEquals(backend.name, a)
    // heavy: a real choice of model, it switches
    val filler = (1 to 900).map(i => s"line $i: the quick brown fox jumps over the lazy dog.").mkString(" ")
    ask(Some(b), filler + " What is the capital of France? One word.")
    assertEquals(backend.name, b)
    assertEquals(backend.models.head, b)

  test("the router's lean: bounds checked, refused for a model without that router, shown in the status"):
    assume(Models.snapshot(a).isDefined, s"$a is not in the cache")
    val backend = Switching(a)
    run(Llm.on(backend)(Llm.complete[Llm](Programs.user("Hi").copy(maxTokens = 1))))
    assert(backend.setFavour(-1f).isLeft)
    assert(backend.setFavour(9f).isLeft)
    assert(backend.setFavour(0.2f).left.exists(_.contains("not Qwen4")))
    assertEquals(backend.state.loaded.map(_.favour), Some(0f))

  test("a switch waits for the old model's generation to end"):
    assume(Models.snapshot(a).isDefined && Models.snapshot(b).isDefined, s"$a and $b are not both in the cache")
    val backend = Switching(a)
    val g = backend.start(Programs.user("Count from one to twenty.").copy(maxTokens = 64, model = Some(a)))
    g.next()
    val switched = scala.concurrent.Promise[String]()
    // heavy: a light request for another model would be served by the loaded one and switch nothing
    val filler = (1 to 900).map(i => s"line $i: the quick brown fox jumps over the lazy dog.").mkString(" ")
    val other: Runnable = () =>
      backend.count(Programs.user(filler).copy(model = Some(b)))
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

  test("the router leant on the hot cache: by model, else \"*\", else off"):
    val j = okay.effects.json.Json.fromText("""{"*": {"expert_favour": 0.2}, "a/b": {"expert_favour": 0.5}}""")
    assertEquals(Settings.expertFavour("a/b", Some(j)), 0.5f)
    assertEquals(Settings.expertFavour("c/d", Some(j)), 0.2f)
    assertEquals(Settings.expertFavour("c/d", Some(okay.effects.json.Json.fromText("{}"))), 0f)

  test("a prompt's chunk: by model, else 2048; nonsense is not used"):
    val j = okay.effects.json.Json.fromText("""{"a/b": {"prefill_chunk": 512}, "e/f": {"prefill_chunk": 0}}""")
    assertEquals(Settings.prefillChunk("a/b", Some(j)), 512)
    assertEquals(Settings.prefillChunk("c/d", Some(j)), 2048)
    assertEquals(Settings.prefillChunk("e/f", Some(j)), 2048)

  test("MLX's kept buffers: by model, else 1 GB; 0 keeps none, nonsense is not used"):
    val j = okay.effects.json.Json.fromText("""{"a/b": {"cache_gb": 0.25}, "e/f": {"cache_gb": 0},
      "g/h": {"cache_gb": -1}}""")
    assertEquals(Settings.cacheBytes("a/b", Some(j)), 250_000_000L)
    assertEquals(Settings.cacheBytes("c/d", Some(j)), 1_000_000_000L)
    assertEquals(Settings.cacheBytes("e/f", Some(j)), 0L)
    assertEquals(Settings.cacheBytes("g/h", Some(j)), 1_000_000_000L)

  test("guesses: by model, else 6"):
    val j = okay.effects.json.Json.fromText("""{"a/b": {"guesses": 0}}""")
    assertEquals(Settings.guesses("a/b", Some(j)), 0)
    assertEquals(Settings.guesses("c/d", Some(j)), 6)

/** memory as it bears on a mixture of experts: the ladder of hot experts, the room a generation reserves, the
 * requests that wait for it — the pure decisions, no model */
class MemorySuite extends munit.FunSuite:
  private val minute = 60L * 1000 * 1000 * 1000
  private val gb = 1000L * 1000 * 1000

  test("the ladder: whole, 64, 32, 16 — a step at a time, 16 the floor, whole the top"):
    assertEquals(Memory.down(0), 64)
    assertEquals(Memory.down(64), 32)
    assertEquals(Memory.down(32), 16)
    assertEquals(Memory.down(16), 16)
    assertEquals(Memory.up(16), 32)
    assertEquals(Memory.up(32), 64)
    assertEquals(Memory.up(64), 0)
    assertEquals(Memory.up(0), 0)

  test("where the ladder starts: whole with a tenth to spare; 64, 32, 16 as the room and the pressure fall"):
    assertEquals(Memory.slotsFor(20 * gb, 30 * gb, 1), 0)
    assertEquals(Memory.slotsFor(20 * gb, 17 * gb, 1), 64)     // pressure normal, room short: it pages
    assertEquals(Memory.slotsFor(20 * gb, 30 * gb, 2), 32)
    assertEquals(Memory.slotsFor(20 * gb, 9 * gb, 1), 32)
    assertEquals(Memory.slotsFor(20 * gb, 4 * gb, 1), 16)
    assertEquals(Memory.slotsFor(20 * gb, 30 * gb, 4), 16)
    // a "36 GB" Mac (hw.memsize 38654705664) right after a start, all of it free: Qwen4 (22.4) on 32, not whole;
    // a 48 GB one keeps it whole
    assertEquals(Memory.slotsFor(224 * gb / 10, 30 * gb, 1, 5 * gb, 38654705664L), 32)
    assertEquals(Memory.slotsFor(224 * gb / 10, 293 * gb / 10, 1, 5 * gb, 38654705664L), 32) // the fresh start seen
    assertEquals(Memory.slotsFor(224 * gb / 10, 40 * gb, 1, 5 * gb, 51539607552L), 0)

  test("down at once when the room is gone, the pressure up, or a decode crawled; up after ten easy minutes"):
    val qwen4 = 35 * gb
    // Qwen4's state on 2026-12-04: 2.0 GB of room at 32 hot — under a reservation: 16
    assertEquals(Memory.slotsWanted(32, qwen4, 2 * gb, 1, 30 * minute), 16)
    assertEquals(Memory.slotsWanted(64, qwen4, 30 * gb, 4, 30 * minute), 32)
    // the measured collapse: 64 hot at 0.4 tok/s — one step down, and once (the measurement is used once)
    assertEquals(Memory.slotsWanted(64, qwen4, 6 * gb, 1, 30 * minute, speed = 0.4), 32)
    // a slow decode with the room to spare is the context's (130k tokens), not paging: the set stays where it is
    assertEquals(Memory.slotsWanted(0, qwen4, 46 * gb, 1, 30 * minute, speed = 0.8), 0)
    assertEquals(Memory.slotsWanted(64, qwen4, 30 * gb, 1, 5 * minute, speed = 0.8), 64)
    assertEquals(Memory.slotsWanted(0, qwen4, 24 * gb, 1, 30 * minute, speed = 0.8), 64)   // whole, but no room beside it
    assertEquals(Memory.slotsWanted(32, qwen4, 6 * gb, 1, 30 * minute, speed = 30.0), 32) // no room to grow into
    // ten easy minutes with the room: 16 grows to 32, and 64 to whole only when the model fits with a fifth
    assertEquals(Memory.slotsWanted(16, qwen4, 30 * gb, 1, 11 * minute, speed = 30.0), 32)
    assertEquals(Memory.slotsWanted(64, 20 * gb, 30 * gb, 1, 11 * minute), 0)
    assertEquals(Memory.slotsWanted(64, 20 * gb, 17 * gb, 1, 11 * minute), 64)   // not the rest of it and a reservation
    assertEquals(Memory.slotsWanted(64, 20 * gb, 30 * gb, 1, 5 * minute), 64)    // not ten minutes yet
    // a step up must fit in what is FREE, not in a room that counts the model's own pages (all35, 2026-12-15: room
    // 12.5 GB, MLX 33 of 36 GB held, the step to 64 swapped 5.3 of 6 GB)
    assertEquals(Memory.slotsWanted(32, 224 * gb / 10, 12 * gb, 1, 30 * minute, speed = 21.0, free = 2 * gb), 32)
    assertEquals(Memory.slotsWanted(32, 224 * gb / 10, 12 * gb, 1, 30 * minute, speed = 21.0, free = 8 * gb), 64)
    assertEquals(Memory.slotsWanted(32, 224 * gb / 10, 12 * gb, 1, 30 * minute, speed = 21.0), 64) // free unknown
    // what is free does not step it down: the room does
    assertEquals(Memory.slotsWanted(64, 224 * gb / 10, 12 * gb, 1, 30 * minute, free = 0L), 64)
    // whole and no longer fitting: as the load rule says
    assertEquals(Memory.slotsWanted(0, 20 * gb, 17 * gb, 1, 0), 64)
    assertEquals(Memory.slotsWanted(0, 20 * gb, 4 * gb, 1, 0), 16)

  test("a model loaded counts its own memory as its room; real pressure, or nothing to spare, still makes it hot"):
    val model = 204L * gb / 10 // Qwen3.6-35B-A3B-4bit
    val room = Memory.roomWith(6 * gb, 20 * gb, model)
    assertEquals(Memory.slotsWanted(0, model, room, 1, minute), 0)
    assertEquals(Memory.slotsWanted(0, model, 6 * gb, 1, minute), 32)
    assertEquals(Memory.slotsWanted(0, model, room, 2, minute), 32)
    assertEquals(Memory.roomWith(gb, 25 * gb, model), gb + model) // MLX's caches beyond the model: not its room

  test("the machine tells its pressure and what is free"):
    assert(Set(1, 2, 4).contains(Memory.pressure), Memory.pressure.toString)
    assert(Memory.freePercent >= 0 && Memory.freePercent <= 100)
    assert(Memory.room > 0, Memory.room.toString)

  test("a mixture of experts, or not, by its config"):
    for dir <- Models.snapshot("mlx-community/Qwen3.6-35B-A3B-4bit") do assert(Memory.mixture(dir))
    for dir <- Models.snapshot("mlx-community/Qwen3.5-9B-MLX-4bit") do assert(!Memory.mixture(dir))

  test("a hot set more than half the room the model found is too big to keep"):
    // Qwen4's 64 hot experts: 21.1 GB taken of the 27 GB it found, a 27k prompt then read from the disk 240 s
    assert(Memory.tooHot(211L * gb / 10, 27 * gb))
    // Qwen3.6-35B's 64: ~6 GB of 17 — kept, its own pages have the rest
    assert(!Memory.tooHot(6 * gb, 17 * gb))
    assert(!Memory.tooHot(0, 30 * gb))
    // the hot copies alone: Qwen4 mapped held 26.2 GB on 64 hot for 22.4 of weights — 3.8 GB of copies, kept
    val qwen4 = 224 * gb / 10
    assertEquals(Memory.copies(262 * gb / 10, qwen4), 262 * gb / 10 - qwen4)
    assert(!Memory.tooHot(Memory.copies(262 * gb / 10, qwen4), 26 * gb))
    assert(Memory.tooHot(262 * gb / 10, 26 * gb)) // the whole active, as it was read: always "too hot"
    assertEquals(Memory.copies(gb, qwen4), 0L)

  test("what is free beside everyone's pages is read from the machine"):
    val f = Memory.free
    assert(f > 0 && f <= Ceiling.physical, f)
    val m = Memory.machine.get
    assert(m.fileCache > 0 && m.wired > 0, m)

  test("the machine's memory from sysctl's lines; the gateway's split into its parts"):
    val out = "16384\n3540\n438\n674297\n345856\n478099\n12284035072\n" +
      "total = 6144.00M  used = 4554.75M  free = 1589.25M  (encrypted)\n"
    val m = Memory.machineFrom(out).get
    assertEquals(m.free, 16384L * (3540 + 438))
    assertEquals(m.fileCache, 16384L * 674297)
    assertEquals(m.compressed, 12284035072L)
    assertEquals(m.swap, (4554.75 * 1024 * 1024).toLong)
    assertEquals(Memory.machineFrom("nothing"), None)
    // Qwen4 on 32 hot under four requests: 31.8 GB active, 22.4 mapped, 1.5 copies, 1 GB of prefixes, 2 GB of states
    val p = Memory.parts(318 * gb / 10, 224 * gb / 10, 15 * gb / 10, gb, 2 * gb)
    assertEquals(p.contexts, 2 * gb)
    assertEquals(p.other, 318 * gb / 10 - 224 * gb / 10 - 15 * gb / 10 - gb - p.contexts)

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

/** what a model needs in memory: the files less what stays on disk */
class ResidentSuite extends munit.FunSuite:
  private val gb = 1000L * 1000 * 1000
  test("the files less the tables; never under a tenth of the files"):
    assertEquals(Memory.resident(352L * gb / 10, 128L * gb / 10), 224L * gb / 10)
    assertEquals(Memory.resident(20 * gb, 0), 20 * gb)
    assertEquals(Memory.resident(20 * gb, 25 * gb), 2 * gb)
  test("Qwen4 by its resident bytes goes whole with room, hot without"):
    val q4 = Memory.resident(352L * gb / 10, 128L * gb / 10)
    assertEquals(Memory.slotsFor(q4, 26 * gb, 1), 0)
    assertEquals(Memory.slotsFor(q4, 26 * gb, 1, 5 * gb), 64)   // loading: the weights fit, a long context beside them does not
    assertEquals(Memory.slotsFor(q4, 32 * gb, 1, 5 * gb), 0)
    assertEquals(Memory.slotsFor(q4, 32 * gb, 1, 5 * gb, 36 * gb), 32)   // 36 GB: 13.6 left beside the weights, under 17 (aebcf5a)
    assertEquals(Memory.slotsFor(q4, 40 * gb, 1, 5 * gb, 64 * gb), 0)
    assertEquals(Memory.slotsFor(q4, 20 * gb, 1), 64)
    assertEquals(Memory.slotsFor(q4, 10 * gb, 1), 32)
    assertEquals(Memory.slotsFor(q4, 4 * gb, 1), 16)
    // hot and with ten easy minutes: 64 grows to whole only with the room beside it for the rest of the model and a reservation
    assertEquals(Memory.slotsWanted(64, q4, 27 * gb, 1, 11L * 60 * 1000 * 1000 * 1000), 0)
    assertEquals(Memory.slotsWanted(64, q4, 16 * gb, 1, 11L * 60 * 1000 * 1000 * 1000), 64)
    assertEquals(Memory.slotsWanted(64, q4, 21 * gb, 1, 11L * 60 * 1000 * 1000 * 1000), 0)
  test("Qwen4's tables are read from the headers (the real model, when it is cached)"):
    for dir <- mlx.llm.Models.snapshot("mlx-community/Qwen4-35B-A3B-oQ4e-mtp") do
      val files = Memory.files(dir)
      val resident = Memory.bytes(dir)
      assert(resident < files * 7 / 10 && resident > files / 2, s"$resident of $files")
