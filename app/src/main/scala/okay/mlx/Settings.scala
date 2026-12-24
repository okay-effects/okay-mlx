package okay.mlx

import java.nio.file.{Files, Path}
import okay.effects.json.Json
import mlx.llm.Sampling

/** A MODEL'S SAMPLING, as the machine's owner wants it: ~/.config/okay-mlx/models.json (or OKAY_MLX_MODELS), by
 * model, `"*"` for every one —
 * {{{
 * {"*": {"presence_penalty": 1.5},
 *  "mlx-community/Qwen3.6-35B-A3B-4bit": {"temperature": 0.6, "top_p": 0.95, "top_k": 20, "presence_penalty": 0}}
 * }}}
 * Over the model's own (generation_config.json) and OKAY_MLX_PRESENCE_PENALTY / OKAY_MLX_FREQUENCY_PENALTY; a
 * request's own fields over all of it. Read when a model loads: an edit holds from the next load */
object Settings:
  def file: Path = sys.env.get("OKAY_MLX_MODELS").map(Path.of(_))
    .getOrElse(Path.of(sys.props("user.home"), ".config", "okay-mlx", "models.json"))

  def of(name: String, model: Sampling, settings: Option[Json] = read()): Sampling =
    def env(k: String) = sys.env.get(k).flatMap(_.toDoubleOption)
    val base = model.copy(presencePenalty = env("OKAY_MLX_PRESENCE_PENALTY").getOrElse(model.presencePenalty),
      frequencyPenalty = env("OKAY_MLX_FREQUENCY_PENALTY").getOrElse(model.frequencyPenalty))
    Seq("*", name).flatMap(k => settings.flatMap(_.field(k))).foldLeft(base)(over)

  private def over(s: Sampling, j: Json): Sampling =
    def d(k: String) = j.field(k).map(_.double)
    Sampling(d("temperature").getOrElse(s.temperature), d("top_p").getOrElse(s.topP),
      j.field("top_k").map(_.int).getOrElse(s.topK), j.field("seed").map(_.long).orElse(s.seed),
      d("presence_penalty").getOrElse(s.presencePenalty), d("frequency_penalty").getOrElse(s.frequencyPenalty))

  /** HOT EXPERTS: how many experts a layer a mixture of experts keeps in memory (mlx-scala's ExpertCache), the rest
   * read from the files as picked — `"expert_slots"` by model (or `"*"`), else OKAY_MLX_EXPERT_SLOTS; 0: all of them.
   * Qwen3.6-35B, 64 a layer: ~6 GB instead of 19.5, the decode ~45 tok/s instead of ~119 */
  def expertSlots(name: String, settings: Option[Json] = read()): Int = expertSlotsSet(name, settings).getOrElse(0)

  /** the hot experts as the owner set them, if they did — else the gateway decides by the machine's memory */
  def expertSlotsSet(name: String, settings: Option[Json] = read()): Option[Int] =
    Seq(name, "*").flatMap(k => settings.flatMap(_.field(k)).flatMap(_.field("expert_slots"))).headOption.map(_.int)
      .orElse(sys.env.get("OKAY_MLX_EXPERT_SLOTS").flatMap(_.toIntOption))

  /** THE ROUTER LEANT ON THE HOT CACHE (Qwen4): a decode step's picks favour, by this much (0.2: a gate 20% higher),
   * the experts in a slot now, so the cache misses less — `"expert_favour"` by model (or `"*"`), else
   * OKAY_MLX_EXPERT_FAVOUR,
   * else 0 (off). The mixture's weights stay the model's own; only which experts are asked changes (a quality
   * trade: measure with mlx-scala's `qwen4Lean`) */
  def expertFavour(name: String, settings: Option[Json] = read()): Float =
    Seq(name, "*").flatMap(k => settings.flatMap(_.field(k)).flatMap(_.field("expert_favour"))).headOption
      .map(_.double.toFloat)
      .orElse(sys.env.get("OKAY_MLX_EXPERT_FAVOUR").flatMap(_.toFloatOption)).getOrElse(0f)

  /** GUESSES CHECKED a pass (mlx-scala's Session: prompt lookup, speculative): `"guesses"` by model (or `"*"`), else
   * OKAY_MLX_GUESSES, else 6; 0: none. Qwen3.6-35B rewriting code: ~150 tok/s instead of ~117 */
  def guesses(name: String, settings: Option[Json] = read()): Int =
    Seq(name, "*").flatMap(k => settings.flatMap(_.field(k)).flatMap(_.field("guesses"))).headOption.map(_.int)
      .orElse(sys.env.get("OKAY_MLX_GUESSES").flatMap(_.toIntOption)).getOrElse(6)

  /** THE MODEL'S OWN DRAFTS a pass (mlx-scala's multi-token prediction, when its draft pack is there: mtpFetch):
   * `"drafts"` by model (or `"*"`), else OKAY_MLX_DRAFTS, else 2; 0: none (guesses from the text then).
   * Qwen3.6-35B-A3B: 2.35 tokens a pass, ~121 tok/s instead of ~93 (1 draft: 117, 3: 109) */
  def drafts(name: String, settings: Option[Json] = read()): Int =
    Seq(name, "*").flatMap(k => settings.flatMap(_.field(k)).flatMap(_.field("drafts"))).headOption.map(_.int)
      .orElse(sys.env.get("OKAY_MLX_DRAFTS").flatMap(_.toIntOption)).getOrElse(2)

  /** MLX'S FREED BUFFERS KEPT FOR REUSE at most, bytes: `"cache_gb"` by model (or `"*"`), else OKAY_MLX_CACHE_GB,
   * else 1 GB. Read at each request */
  def cacheBytes(name: String, settings: Option[Json] = read()): Long =
    Seq(name, "*").flatMap(k => settings.flatMap(_.field(k)).flatMap(_.field("cache_gb")))
      .collectFirst { case Json.Num(v) if v >= 0 => (v * 1e9).toLong }
      .getOrElse(Memory.gigabytes("OKAY_MLX_CACHE_GB", 1.0))

  /** A PROMPT'S CHUNK at most, tokens, when it is read alone: `"prefill_chunk"` by model (or `"*"`), else
   * OKAY_MLX_PREFILL_CHUNK, else 2048. Read at each request. A bigger one reads the weights fewer times, a smaller one
   * holds less while it runs, taken from the weights' own pages (Qwen4 at 2048: 36 GB at most, at 512: 28.5) */
  def prefillChunk(name: String, settings: Option[Json] = read()): Int =
    Seq(name, "*").flatMap(k => settings.flatMap(_.field(k)).flatMap(_.field("prefill_chunk"))).headOption.map(_.int)
      .orElse(sys.env.get("OKAY_MLX_PREFILL_CHUNK").flatMap(_.toIntOption)).filter(_ > 0)
      .getOrElse(_root_.mlx.llm.Session.chunk)

  /** THE LESSON CONSTRAINTS mask the next token (specs/decode-port-lessons.md): the Active lessons' `constraints`
   * as a decode port — `"lesson_constraints"` in `"*"` (or by model), else OKAY_MLX_LESSON_CONSTRAINTS, else true
   * (on: the constraints only bite when a lesson explicitly carries them). A plan grammar or a quote wins over it. */
  def lessonConstraints: Boolean =
    val env = sys.env.get("OKAY_MLX_LESSON_CONSTRAINTS").map(v => v == "1" || v == "true" || v == "on")
    read().flatMap(_.field("*")).flatMap(_.field("lesson_constraints")).map(_.boolean).orElse(env).getOrElse(true)

  /** JUMP-FORWARD in a grammar (mlx-scala `Port.forced`): text the grammar allows only one way is fed without a pick,
   * in one pass with the token just read — OKAY_MLX_JUMP, on unless "0"/"off"/"false" */
  def jump: Boolean = !sys.env.get("OKAY_MLX_JUMP").exists(v => v == "0" || v == "off" || v == "false")

  /** HIDDEN from the clients: `"hidden": true` by model — not in /v1/models (a model asked by name still loads); a
   * model built here (`local/…`: research derivatives, cut or pruned) hidden unless `"hidden": false` */
  def hidden(name: String, settings: Option[Json] = read()): Boolean =
    settings.flatMap(_.field(name)).flatMap(_.field("hidden")) match
      case Some(Json.Bool(b)) => b
      case _ => name.startsWith("local/")

  /** UNLOADED BY ITSELF after this many minutes with nothing asked: `"unload_after_minutes"` in `"*"`, else
   * OKAY_MLX_UNLOAD_AFTER, else 0 (never) — the memory back for the machine's other work */
  def unloadAfter: Int =
    read().flatMap(_.field("*")).flatMap(_.field("unload_after_minutes")).map(_.int)
      .orElse(sys.env.get("OKAY_MLX_UNLOAD_AFTER").flatMap(_.toIntOption)).getOrElse(0)

  /** the same for one model: its own `"unload_after_minutes"` (a model whose conversations are costly to compute again
   * — Qwen4 at 50–110k tokens, 5–14 minutes — is kept longer), else the general one */
  def unloadAfter(model: String): Int =
    read().flatMap(_.field(model)).flatMap(_.field("unload_after_minutes")).map(_.int).getOrElse(unloadAfter)

  /** a model shown (`"hidden": false`): the models made here (`local/…`) are hidden until the person says so — made by
   * the person's own request through the workshop, they are not */
  def unhide(name: String): Unit =
    val current = read().collect { case o: Json.Obj => o.fields }.getOrElse(Vector.empty)
    val entry = current.find(_._1 == name).collect { case (_, o: Json.Obj) => o.fields }.getOrElse(Vector.empty)
    val updated = current.filterNot(_._1 == name) :+ (name -> Json.Obj(entry.filterNot(_._1 == "hidden") :+
      ("hidden" -> Json.Bool(false))))
    val f = file
    Files.createDirectories(f.getParent)
    // beside, then moved over: a crash mid-write must not leave half the settings
    val tmp = Files.createTempFile(f.getParent, f.getFileName.toString, ".tmp")
    try
      Files.writeString(tmp, Json.Obj(updated).render)
      Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(tmp)

  def read(): Option[Json] =
    val f = file
    if !Files.exists(f) then None
    else
      try Some(Json.fromText(Files.readString(f)))
      catch case e: Exception =>
        System.err.println(s"[Warn] $f: ${e.getMessage} — not used")
        None
