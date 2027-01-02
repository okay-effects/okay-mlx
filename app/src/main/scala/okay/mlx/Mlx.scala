package okay.mlx

import java.nio.file.Path
import java.util.concurrent.ExecutionException
import okay.effects.json.Json
import okay.llm.{Ask, Llm, Timing}
import mlx.llm.{Adaptable, Batch, Chat, Lora, Model, Pictures, PleRows, Port, PrefixCache, PrefixStore, Qwen4, Quote,
  Sampling, Session, Vision}

/** okay-llm's model on Apple's MLX (mlx-scala): the conversation through the model's own chat template — a
 * `Llm.Backend`; `Llm.on(backend)` handles the `Llm` effect. The messages pass as they are: okay-llm and mlx-scala
 * share one JSON. Prompts' prefixes are kept (`PrefixCache`): an agent's next turn computes only what is new.
 *
 * Every MLX call on ONE thread of its own — the model loaded there, each step run there — whichever thread asks:
 * requests served at once take turns on it a token at a time. Tokens drawn as a request says, else as the model's
 * generation_config.json does */
final class MlxBackend private (val name: String, model: Model, chat: Chat, defaults: Sampling, cache: PrefixCache,
    mlx: MlxBackend.OnThread, guessesSet: Int, draftsSet: Int, slotsAtLoad: Int, val mixture: Boolean,
    val bytes: Long) extends Llm.Backend:
  // THE HOT EXPERTS NOW (0: all of them): changed in place by `reslot`, no reload — drafts off on them (a pass of
  // several tokens wants up to 8 experts a token, mostly not there: a draft pass doubles the CPU round trip a step
  // costs there, measured 1.0-1.09x); the text's repeats still checked (copying a file: 13-18 tok/s -> 47-94 on Qwen4)
  @volatile private var slotsNow = slotsAtLoad
  def slots: Int = slotsNow
  // the layers on hot experts, when not all of them are (mlx-scala's `reslot(slots, layers)`); 0 on none
  @volatile private var hotLayersNow = 0
  def hotLayers: Int = hotLayersNow
  // copies on all the layers, or on most: with at most half of them the drafts pay as without copies, and the answer is
  // the same whatever the layers (a draft's pass and a plain one differ in bf16's near ties)
  private def onCopies = slotsNow > 0 && (hotLayersNow == 0 || hotLayersNow > 20)
  private def guesses = if onCopies && MlxBackend.hotGuessesOff then 0 else guessesSet
  private def drafts = if onCopies && !MlxBackend.hotDrafts then 0
    else if MlxBackend.draftsNow >= 0 then MlxBackend.draftsNow else draftsSet
  // whether the model drafts its own (it has a draft layer, and drafts are wanted)
  private val canDraft = draftsSet > 0 && { val d = model.newDraft(); if d != null then d.close(); d != null }
  private def drafting = canDraft && (!onCopies || MlxBackend.hotDrafts)

  // THE ROUTER LEANT ON THE HOT CACHE now (Qwen4: mlx-scala's `favourLive`; 0 off, and for a model that cannot)
  @volatile private var favourNow = 0f
  def favour: Float = favourNow
  /** the lean set (read by every following decode step; no generation need stop). False: the model has no such router.
   * NOT on the MLX thread: it is one volatile number, and that thread is the one a 150k-token prefill occupies (the
   * call waited behind it for minutes) */
  def setFavour(alpha: Float): Boolean =
    model match
      case q: _root_.mlx.llm.Qwen4 => q.favourLive = alpha; favourNow = alpha; true
      case _ => false

  /** A TEXT TRAINED INTO QWEN4'S PLE ROWS (`PleTrain`): a trainer of the model loaded here, no second copy. Left: not
   * Qwen4 */
  def pleRows(lr: Float, decay: Float = 0f, answerOnly: Boolean = false): Either[String, PleRows] =
    model match
      case q: Qwen4 => Right(PleRows(q, lr, decay, answerOnly))
      case _ => Left(s"$name has no PLE rows to train (not Qwen4)")

  /** WHAT ITS LAYERS LOSE AT FEWER BITS (`Bits`): the measure on the model loaded here, and how many layers it has */
  def sensitivity: Either[String, (_root_.mlx.llm.Sensitivity, Int)] =
    model match
      case q: Qwen4 => Right((_root_.mlx.llm.Sensitivity.of(q), q.config.layers))
      case _ => Left(s"$name: only Qwen4's experts are measured")

  /** the tokens an answer ends at */
  private[mlx] def stops: Set[Int] = chat.stops
  /** the model itself, when it is Qwen4 (`Against`); used on the MLX thread alone (`training`) */
  private[mlx] def qwen4: Either[String, Qwen4] = model match
    case q: Qwen4 => Right(q)
    case _ => Left(s"$name: only Qwen4 is compared")

  /** a training step run on the MLX thread's bulk lane as a BATCH chunk: a person's prompt is read first, sessions
   * decoding keep their share */
  def training[A](f: => A): A =
    mlx.bulk({ if shut then throw IllegalStateException(s"$name was unloaded"); f }, batch = true)

  /** a text's tokens (no template), under the tokenizer's lock */
  def encode(text: String): Array[Int] = tokenizing.synchronized(chat.tokenizer.encode(text).toArray)

  /** tokens as text */
  def decode(ids: Array[Int]): String = tokenizing.synchronized(chat.tokenizer.decode(ids.toSeq))

  /** a person's message and the model's answer as the chat template writes them (no thinking): the tokens, and where
   * the answer begins */
  def chatIds(user: String, answer: String): (Array[Int], Int) = tokenizing.synchronized {
    val p = chat.prompt(Vector(Json.obj("role" -> Json.Str("user"), "content" -> Json.Str(user))), Vector.empty,
      Map("enable_thinking" -> false))
    (p ++ chat.tokenizer.encode(answer).toArray, p.length)
  }

  /** its hot experts changed in place (mlx-scala's `Model.reslot`): `n` a layer, 0 all of them — the weights, the
   * prefix cache, the adapter kept; no generation may be running (the caller waits for them). False: the model
   * cannot (not a mixture, or not mapped) — the caller reloads instead */
  def reslot(n: Int, layers: Option[Int] = None): Boolean = mlx {
    val ok = layers.fold(model.reslot(n))(model.reslot(n, _))
    if ok then { slotsNow = model.expertSlots; hotLayersNow = model.hotLayers }
    if ok then measureHot()
    ok
  }

  // WHAT ITS HOT COPIES HOLD, bytes: measured where nothing else runs (after the load, after each reslot) as MLX's
  // active less the weights (MLX counts mapped ones too) and the prefixes in memory — for /admin/status. The weights
  // as MLX counts them: at most what the files hold (`bytes`), less where it holds less — a dense model's files hold
  // tensors it never loads, and their size read as weights gave a negative rest
  @volatile private var hotNow = 0L
  @volatile private var weightsNow = -1L
  def hotBytes: Long = hotNow
  /** the weights MLX counts, measured with the hot copies; -1 before */
  def weightsBytes: Long = weightsNow
  def measureHot(): Unit =
    val held = math.max(0L, _root_.mlx.Mlx.activeMemory - cacheStats.memoryBytes)
    val w = math.min(bytes, held)
    weightsNow = w
    hotNow = Memory.copies(held, w)
  // A PROMPT'S TOKENS, made on the caller's thread, not the MLX thread's: a 100k-token prompt takes a second or more
  // to render and tokenize, and every session decoding stopped for it (and twice: the gateway counts a request's
  // tokens, then starts it). The tokenizer keeps a word cache that is not thread safe, so one at a time here; the last
  // few asks' tokens are kept (by identity: the count and the start of a request are the same `Ask`)
  private val tokenizing = new Object
  private lazy val heads = Heads(file = Heads.at(name))
  private val shortHeads = ShortHeads()
  private val tokened = scala.collection.mutable.ArrayBuffer.empty[(Ask, Array[Int], Pictures | Null)]
  private def prompt(ask: Ask): Array[Int] = tokenizedPictured(ask)._1
  // the prompt's tokens and its PICTURES (`Seeing`: read and laid out here, on the caller's thread; seen by the tower
  // on the MLX thread when its session's state is made)
  private def tokenizedPictured(ask: Ask): (Array[Int], Pictures | Null) = tokenizing.synchronized {
    tokened.find(_._1 eq ask).map(e => (e._2, e._3)).getOrElse {
      MlxBackend.dump(chat, ask)
      val t = chat.prompt(ask.messages, ask.tools, MlxBackend.kwargs(ask))
      val pics: Pictures | Null = if !Seeing.has(ask.messages) then null else
        val v = vision.getOrElse(throw IllegalArgumentException(s"$name sees no pictures"))
        Pictures(t, chat.tokenizer.id("<|image_pad|>"), Seeing.urls(ask.messages).map(Seeing.read), v)
      val tokens = if pics == null then t else pics.nn.prompt
      tokened += ((ask, tokens, pics))
      if tokened.length > 4 then tokened.remove(0)
      (tokens, pics)
    }
  }

  /** where the model's files are (`open` sets it): its vision tower read from there */
  @volatile private[mlx] var dir: Path | Null = null
  // THE VISION TOWER, beside the model (Qwen4's own, 0.85 GB): loaded the first time a picture comes
  private lazy val vision: Option[Vision] = model match
    case _: Qwen4 if dir != null => mlx(Vision.load(dir.nn))
    case _ => None

  private def sampling(ask: Ask): Sampling =
    val s = ask.sampling
    Sampling(s.temperature.getOrElse(defaults.temperature), s.topP.getOrElse(defaults.topP),
      s.topK.getOrElse(defaults.topK), s.seed, s.presencePenalty.getOrElse(defaults.presencePenalty),
      s.frequencyPenalty.getOrElse(defaults.frequencyPenalty))

  def count(ask: Ask): Int = prompt(ask).length

  /** EACH OPTION'S mean log-probability a token as the next words after the messages: what an organ's reader weighs
   * (okay-weft organs). The messages are read once; an option of several tokens goes on from a snapshot of that */
  def score(messages: Vector[Json], options: Vector[String]): Vector[Double] =
    val (context, encoded) = tokenizing.synchronized {
      (chat.prompt(messages, Vector.empty, Map("enable_thinking" -> false)),
        options.map(o => chat.tokenizer.encode(o).toArray))
    }
    require(context.nonEmpty && encoded.forall(_.nonEmpty), "a context and every option have at least one token")
    mlx {
      import _root_.mlx.{Dtype, Mlx, Scope}
      val scope = new Scope
      try
        given Scope = scope
        /** the log probabilities of the token after position `i` of `logits` [1, n, V] */
        def after(logits: _root_.mlx.Arr, i: Int): Array[Float] =
          val v = logits.dim(-1)
          val row = Mlx.astype(Mlx.reshape(Mlx.slice(logits, Seq(0, i, 0), Seq(1, i + 1, v)), v), Dtype.Float32)
          val all = row.toFloats
          val sum = Mlx.logsumexp(row, 0).itemFloat
          all.map(_ - sum)
        val state = model.newState()
        try
          val last = model.logits(Mlx.ints(context, 1, context.length), state)
          val first = after(last, last.dim(1) - 1)
          val snapshot = if encoded.forall(_.length == 1) then null else state.snapshot()
          try
            encoded.map { tokens =>
              var sum = first(tokens(0)).toDouble
              if tokens.length > 1 then
                val on = model.restore(snapshot.nn)
                try
                  val rest = tokens.dropRight(1)
                  val logits = model.logitsAll(Mlx.ints(rest, 1, rest.length), on)
                  for i <- rest.indices do sum += after(logits, i)(tokens(i + 1))
                finally on.close()
              sum / tokens.length
            }
          finally if snapshot != null then snapshot.nn.close()
        finally state.close()
      finally scope.close()
    }

  // THE BATCH of the requests decoding on this model, and how many are open now (both on the MLX thread alone)
  private val batch = Batch(model)
  private var live = 0

  // THE ADAPTER ON the model now (`Adapters`), if any; a prefix cache for each (with one on, the model's states are
  // another model's: the base's prefixes do not hold) — the base's on disk too, an adapter's in memory alone
  @volatile private var adapterNow: Option[String] = None
  private var adapterScope: _root_.mlx.Scope | Null = null
  // changed on the MLX thread, read by a status from any thread: a concurrent map (no torn iteration)
  private val caches = scala.collection.concurrent.TrieMap[Option[String], PrefixCache](None -> cache)
  def adapter: Option[String] = adapterNow

  /** THE PLE ROWS A REQUEST NAMES (`<repo>+<adapter>`, an adapter `PleTrain` made), when this model is Qwen4 */
  private def ownRows(ask: Ask): Option[String] =
    model match
      case _: Qwen4 =>
        ask.model.map(Adapters.split(_)).collect { case (m, Some(a)) if m == name && Adapters.ple(a) => a }
      case _ => None

  // the rows read from their files once (their file's time: trained again, read again), on the MLX thread
  private type Rows = Map[Int, java.util.Map[Long, Array[Float]]]
  private val rowsRead = scala.collection.concurrent.TrieMap[String, (Long, Rows)]()
  private def rowsFor(a: String): _root_.mlx.llm.Model.State => Unit =
    val f = Adapters.path(a, name)
    val at = java.nio.file.Files.getLastModifiedTime(f).toMillis
    val rows = rowsRead.get(a).filter(_._1 == at).map(_._2).getOrElse {
      val r = mlx(PleRows.load(f.toString))
      rowsRead(a) = (at, r)
      System.err.println(s"[Info] $name: PLE rows $a read (${r.values.map(_.size).sum} rows)")
      r
    }
    model match
      case q: Qwen4 => q.pleFor(rows)
      case _ => _root_.mlx.llm.Session.asIs

  /** the adapter put on (or, None, taken off): no generation may be running (the caller waits for them). Whether it
   * is on the model now: a model that takes none says no (and the caller must not record it as on) */
  def use(a: Option[String]): Boolean =
    if a == adapterNow then true
    else mlx {
      model match
        case q: Qwen4 if a.isEmpty =>
          // PLE rows are a request's own (`ownRows`), never the model's: nothing on it to take off
          q.pleChanges = Map.empty
          adapterNow = None
          true
        case m: Adaptable =>
          m.lora = Map.empty
          if adapterScope != null then adapterScope.nn.close()
          adapterScope = a.map(n => Lora.attach(m, Adapters.path(n, name).toString)).orNull
          adapterNow = a
          System.err.println(s"[Info] $name: " + a.fold("no adapter")(n => s"adapter $n on"))
          true
        case _ =>
          System.err.println(s"[Warn] $name takes no adapters: ${a.mkString} not put on")
          false
    }

  /** MLX's freed buffers kept for reuse (up to `Settings.cacheBytes`) given back — the model and its prefixes kept: for
   * a pause with nothing generating. The bytes given back */
  def trim(): Long = mlx {
    val kept = _root_.mlx.Mlx.cacheMemory
    _root_.mlx.Mlx.clearCache()
    kept
  }

  /** KEPT WARM: every buffer of the model's own read once (mlx-scala's `Model.touch` of `resident`: its weights but a
   * mixture's experts — mapped, given up for free — and the hot experts' copies) and the newest
   * OKAY_MLX_WARM_PREFIXES (4) snapshots of each prefix cache: what the system paged out while idle comes back now,
   * not in the next request's prefill (after an hour idle: 8.75 s, not 0.34). 16 tokens through the model, as before,
   * read only the experts they picked, and no snapshot. Seconds it took */
  def warm(): Double = mlx {
    val t = System.nanoTime()
    _root_.mlx.llm.Model.touch(model.resident)
    caches.values.foreach(_.touch(MlxBackend.warmPrefixes))
    _root_.mlx.Mlx.clearCache()
    (System.nanoTime() - t) / 1e9
  }

  /** the prefix cache as it stands: snapshots and bytes in memory, files and bytes on disk */
  def cacheStats: MlxBackend.CacheStats =
    // read where we are, not through the MLX thread (a long prefill must not hold the status): NUMBERS only —
    // mlx-scala's PrefixCache keeps its count and bytes as numbers, a snapshot its bytes from when it was made;
    // never an MLX array here (a status reading a snapshot closed meanwhile crashed the gateway: okm_ndim).
    // Anything an array must tell goes through the MLX thread (`mlx { … }`), as an operation of its own
    try
      val ps = caches.values.toVector
      val st = cache.store
      MlxBackend.CacheStats(ps.map(_.size).sum, ps.map(_.bytes).sum, if st == null then 0 else st.nn.size,
        if st == null then 0L else st.nn.bytes)
    catch case _: RuntimeException => MlxBackend.CacheStats(0, 0, 0, 0)

  /** the prefixes in memory dropped (not the disk's): the next prompts compute from the beginning or the disk */
  def clearCache(): Unit = mlx(caches.values.foreach(_.clear()))

  /** the KV snapshots' configured budget before sharing: OKAY_MLX_PREFIX_GB */
  def kvBase: Long = Memory.gigabytes("OKAY_MLX_PREFIX_GB", if cache.store == null then 4.0 else 1.5)

  /** the KV snapshots' budget shared with `peers` gateways alive: every cache's budget set and the excess dropped
   * now. The bytes given back. On the MLX thread — the caches are its */
  def setKvPeers(peers: Int): Long = mlx {
    val bytes = Peers.share(kvBase, peers)
    val before = caches.values.map(_.bytes).sum
    caches.values.foreach { c => c.budget = bytes; c.trim() }
    before - caches.values.map(_.bytes).sum
  }

  /** THE CACHE TO DISK: every prefix in memory not on disk yet written to the store (budget
   * `OKAY_MLX_PREFIX_DISK_GB`) — before a close (a reload for the memory, an unload, a switch) and in a pause: a
   * conversation of 100k tokens on Qwen4 is 2.4 GB and ten minutes to compute, a second or two to read back. How many
   * were written */
  def persist(): Int = mlx {
    val t = System.nanoTime()
    val n = caches.values.map(_.persist()).sum
    if n > 0 then { Metrics.persists.incrementAndGet(); Metrics.persistedPrefixes.addAndGet(n) }
    if n > 0 then
      System.err.println(f"[Info] $name: $n prefix(es) written to disk (${(System.nanoTime() - t) / 1e9}%.1f s)")
    n
  }

  /** the model and its prefixes freed, MLX's buffers given back: the memory free for another model */
  @volatile private var shut = false
  def close(): Unit = mlx {
    shut = true
    try persist() catch case e: Exception => System.err.println(s"[Warn] $name: prefixes not written: $e")
    caches.values.foreach(_.clear())
    if adapterScope != null then adapterScope.nn.close()
    model.close()
    _root_.mlx.llm.BigModel.free(model)  // the machine's big-model lock back
    _root_.mlx.Mlx.clearCache()
  }

  def start(ask: Ask): Llm.Generation =
    val (tokens, pictures) = tokenizedPictured(ask)
    // a request's pictures are its session's alone: not laid out again for another
    if pictures != null then tokenizing.synchronized(tokened.filterInPlace(_._1 ne ask))
    val marks = tokenizing.synchronized {
      val ms = chat.marks(tokens)
      // where this client's prompts part (Heads): one more mark, FIRST — a prompt's first mark is the durable one, its
      // state written to the disk store at once. In memory it did not last to the next session: the KV budget
      // (OKAY_MLX_PREFIX_GB 2, shared by the gateways alive) holds three or four 13k-token Qwen4 states, and one
      // opencode request leaves that many. The system mark after it still kept in memory (and on disk in pauses)
      val learned = if !Heads.on || ms.isEmpty then None
        else heads.mark(Option(Switching.client.get).getOrElse("?"), tokens, ms.head,
          i => i > 0 && chat.tokenizer.decode(Seq(tokens(i - 1))).endsWith("\n"))
      learned.foreach(l => System.err.println(s"[Info] the head this client's prompts share: a state kept at $l"))
      (learned.toSeq ++ ms).distinct
    }
    // a short prompt: the beginning it shares with the client's last ones, one more place (after the chat's marks:
    // the first of them is the durable one)
    val shared = if pictures != null || MlxBackend.worth == 0 || ShortHeads.minTokens == 0 ||
        tokens.length >= Session.shortPrompt then None
      else tokenizing.synchronized(shortHeads.mark(Option(Switching.client.get).getOrElse("?"), tokens))
    startWith(ask, tokens, (marks ++ shared).distinct, pictures, shared.toSet)

  // the request's class and time read HERE, on its thread: the generation is made on the MLX thread, where
  // Switching.batch is never set (every request was interactive to the bulk lane: a batch queue starved an agent's
  // prompt all the same)
  private def startWith(ask: Ask, tokens: Array[Int], marks: Seq[Int], pictures: Pictures | Null,
      shared: Set[Int] = Set.empty): Llm.Generation =
    if pictures == null then
      Parted.all(tokens).foreach(f => System.err.println(s"[Info] [${Option(Switching.client.get).getOrElse("?")}] $f"))
    startOn(ask, tokens, marks, Switching.batch.get == java.lang.Boolean.TRUE, System.nanoTime(), pictures, shared)

  private def startOn(ask: Ask, tokens: Array[Int], marks: Seq[Int], askedBatch: Boolean,
      askedAt: Long, pictures: Pictures | Null, shared: Set[Int]): Llm.Generation = mlx(new MlxBackend.Cancellable:
    // A REQUEST'S OWN PLE ROWS (`<repo>+<adapter>` of `PleTrain`): on its session's states alone — the model, and the
    // sessions beside it, as they are (one batch for all); its prefixes its own, as an adapter's are
    private val own: Option[String] = ownRows(ask)
    private val prefixes = caches.getOrElseUpdate(own.orElse(adapterNow), PrefixCache(cache.budget))
    // a prompt's prefixes kept across requests: an agent's system prompt, tools and the conversation so far
    // kept too: the state after the answer and after a tool call's opener (the next turn begins there); the model's
    // own drafts when it has a draft layer (Settings.drafts), else guesses from the text
    // EXACT QUOTES when asked (okay_quote, okay-inlay specs/quotes.md): between the markers every token continues
    // a span of the sources given — each tokenized alone, a blank line between — or of the prompt
    private val quote: Quote | Null = ask.quote.fold(null) { q =>
      tokenizing.synchronized {
        val source = if q.sources.isEmpty then tokens
          else q.sources.map(chat.tokenizer.encode).reduce((a, b) => a ++ chat.tokenizer.encode("\n\n") ++ b)
        Quote(chat.tokenizer, source, q.open, q.close)
      }
    }
    // THE GRAMMAR when asked (`response_format: {"type": "weft_grammar", "name": "plan" | "prog"}`): a decode port, as
    // Weft's own engine has - a model that plans can only write a valid plan, one that writes a program a valid one
    // JUMP-FORWARD (Settings.jump): what the grammar allows only one way is fed without a pick; the tokenizer is shared,
    // so its text is tokenized under the same lock as the prompts
    private val encode: Option[String => Array[Int]] =
      Option.when(Settings.jump)((s: String) => tokenizing.synchronized(chat.tokenizer.encode(s)))
    private val grammar: Port | Null = ask.format.flatMap(f =>
      if f.field("type").exists(_.string == "weft_grammar") then
        PlanPort(chat.tokenizer, chat.stops, f.field("name").map(_.string).getOrElse(""),
          f.field("kind").map(_.string).getOrElse(""), encode)
      else JsonSchema.of(f).flatMap((node, unheld) => schemaPort(node, unheld))).orNull
    /** THE ANSWER A JSON VALUE of the shape asked (`response_format: json_schema | json_object`, JsonSchema): after the
     * thinking when the model thinks first; with tools, a tool call may come instead */
    private def schemaPort(node: JsonSchema.Node, unheld: Set[String]): Option[Port] =
      def token(s: String): Option[Int] =
        val ts = tokenizing.synchronized(chat.tokenizer.encode(s))
        Option.when(ts.length == 1)(ts(0))
      if unheld.nonEmpty then
        System.err.println(s"[Warn] $name: the schema's ${unheld.toVector.sorted.mkString(", ")} not held to")
      if ask.tools.nonEmpty && token("<tool_call>").isEmpty then
        System.err.println(s"[Warn] $name: tools and a JSON schema together: its tool calls are not known, not held to")
        None
      else
        val port = PlanPort.of(chat.tokenizer, chat.stops,
          JsonSchema.start(node, Option.when(ask.tools.nonEmpty)("<tool_call>")), encode)
        val thinking = for
          o <- token("<think>")
          c <- token("</think>")
          open = tokens.lastIndexOf(o) > tokens.lastIndexOf(c) && tokens.length - tokens.lastIndexOf(o) <= 4
          if open || ask.thinking
        yield Thinking(o, c, open)
        Some(thinking.fold(port: Port)(Ports.andThen(_, port)))
    // THE LESSON CONSTRAINTS when there are any (specs/decode-port-lessons.md): the Active lessons' constraints as a
    // mask over the next token — the model cannot write what the lessons forbid. Read per request: a retired or
    // superseded lesson's constraint disappears on the next request. Composes with a grammar or a quote (Ports.both):
    // a token is allowed only if every port allows it.
    private val lessonPort: Port | Null =
      if !Settings.lessonConstraints then null
      else
        val vocab = Vocab(chat.tokenizer)
        val constraints = try Lessons.decodeConstraints(vocab)
        catch case e: Exception =>
          System.err.println(s"[Warn] lessons not read: ${e.getMessage}"); Vector.empty
        if constraints.isEmpty then null
        else
          val port: Port = LessonPort(constraints, vocab)
          System.err.println(s"[Info] $name: ${constraints.size} lesson constraint(s) mask the next token")
          port
    // THE PORTS COMPOSED: the plan's grammar, an exact quote, the lessons' masks - each keeps its own state, and a
    // token is allowed only if all of them allow it (one alone: exactly its own rule)
    private val ports: Vector[Port] = Vector(grammar, quote, lessonPort).flatMap(p => Option(p))
    private val port: Port | Null = ports.reduceOption(Ports.both).orNull
    // BATCHED when not alone: a request that starts while another runs decodes plainly (no guesses, no drafts: a
    // pass of one sequence each) and joins the model's batch — a round steps every such request at once, the
    // weights read once for all (mlx-scala's `Batch`); alone it keeps its guesses or drafts, the single user's speed.
    // The drafts come to one begun beside others too, once it is alone (`Session.draftsBack`)
    private val alone = { val a = live == 0; live += 1; a }
    // a grammar request may set its guesses (`response_format.guesses`, 0: none) — to compare them on a live gateway
    private val guessesAsked: Option[Int] = ask.format.filter(f => f.field("type").exists(_.string == "weft_grammar"))
      .flatMap(_.field("guesses")).map(_.int).map(math.max(0, _))
    private val session = Session(model, tokens, ask.maxTokens, chat.stops, prefixes, marks,
      sampling(ask), if alone then guessesAsked.getOrElse(guesses) else 0, port = port, anchors = chat.anchors,
      drafts = drafts, batch = batch, prepare = own.fold(Session.asIs)(rowsFor), pictures = pictures)
    // TWINS: the same prompt asked while another request is still reading it (`n` answers, a retry) is read once -
    // the first (the leader) keeps the state of all but the last token, the others wait for it and restore it
    private val twinKey =
      MlxBackend.TwinKey(own.orElse(adapterNow), if pictures == null then tokens else pictures.nn.key)
    // A SHORT PROMPT IN ONE PASS (`Session.worth`): the state before its last token is another pass, so a short
    // prompt's leader keeps it only when somebody waits for it by then; a long one's always (cheap beside it)
    private val shortPrompt =
      MlxBackend.worth > 0 && pictures == null && tokens.length < Session.shortPrompt
    if shortPrompt then { session.worth = MlxBackend.worth; session.heads = shared }
    private var myGate: MlxBackend.Gate | Null = null
    /** this request the leader (null), or the gate of the one there is */
    private def lead(): MlxBackend.Gate | Null =
      val mine = MlxBackend.Gate()
      val other = MlxBackend.leaders.putIfAbsent(twinKey, mine)
      if other == null then myGate = mine else other.nn.wanted = true
      other
    private var twinGate: MlxBackend.Gate | Null = if !MlxBackend.twins then null else lead()
    private def leaderDone(): Unit =
      val g = myGate
      if g != null then
        myGate = null
        g.nn.shared = session.shareEnd
        MlxBackend.leaders.remove(twinKey)
        g.nn.countDown()
    private val stream = chat.tokenizer.Stream()
    private val sb = new StringBuilder
    // THE PROMPT IN CHUNKS, each its own task on the MLX thread: other requests' tokens run between them (a long
    // prompt no longer stops every other request until it is all read) — smaller chunks while others are going
    @volatile private var cancelled = false
    def cancel(): Unit = cancelled = true
    def progress: (Int, Int) = (math.max(0, session.prefillAt), session.promptLength)
    override def stateBytes: _root_.mlx.llm.Model.Bytes = session.stateBytes
    private var prefilled = false
    private var deciding = false   // counted in `mlx.decoders` (once)
    // closed (set and read on the MLX thread): a request asked on after that - closed by the watchdog, its thread alive -
    // reads nothing and is NOT counted: counted after its close, nothing counted it off, and every such request left
    // `decoders` one higher for the life of the process (14 on 2027-01-01): prompts waited for steps of nobody
    private var gone = false
    // the chunk in tokens: kept at about `chunkTargetMs` of work while others are going (a chunk is a read of the weights
    // and a mask over the context: its time grows with both the tokens and the depth), at most `sharedChunk`
    private val aloneChunk = Settings.prefillChunk(name)
    private val chunker = Chunker(MlxBackend.minChunk, aloneChunk)
    private val passes = PassLimit(MlxBackend.leastPass)
    private val keep = Settings.cacheBytes(name)
    // for the bulk lane: when this request began, and whether it is a batch job's (Switching.batch, set by Main)
    private val born = askedAt
    private val batchClass = askedBatch
    def next(): Option[String] =
      if !prefilled then
        // a follower: no reading of its own while its leader reads the same prompt (a leader gone releases it)
        if twinGate != null then
          val until = System.nanoTime() + MlxBackend.twinWaitSeconds * 1_000_000_000L
          var waiting = true
          while waiting do
            val g = twinGate.nn
            while !cancelled && g.getCount > 0 && System.nanoTime() < until do
              g.await(50, java.util.concurrent.TimeUnit.MILLISECONDS)
            // its leader had read it all before this one came, nothing kept: one of those waiting leads now
            waiting = !cancelled && g.getCount == 0 && !g.shared && System.nanoTime() < until
            if waiting then { twinGate = lead(); waiting = twinGate != null }
        var more = true
        while more && !cancelled do
          BigLock.yieldToPeer()
          // others on ANY model of this process (a guest's steps wait on this thread too: `live` is this model's)
          val shared = live > 1 || mlx.decoders.get > 0
          val cap = if shared then MlxBackend.sharedChunk else aloneChunk
          val target = if shared then MlxBackend.chunkTargetMs else MlxBackend.aloneChunkMs
          val left = session.promptLength - math.max(0, session.prefillAt)
          // a short prompt's little rest goes with the chunk: a pass costs 0.1 s whatever it holds
          val asked = MlxBackend.chunkNow
          val use = if asked > 0 && !shared then math.min(asked, math.max(1, left))
            else if !shared && MlxBackend.fills(bytes) then
              val u = passes.of(math.min(chunker.size, cap))
              if shortPrompt && left <= u * 3 / 2 then left else u
            else { val u = math.min(chunker.size, cap); if shortPrompt && left <= u * 3 / 2 then left else u }
          // the chunk's own run time, measured inside its task: the wall time of the call includes the steps that ran
          // first (the bulk lane's wait), and read as the chunk's cost it shrank every chunk to the floor. Alone too:
          // at 150k depth a 2048-token chunk is seconds, and a request arriving then waited for all of them
          val (m, nanos) = mlx.bulk({
              _root_.mlx.Mlx.setCacheLimit(keep) // each time: the limit is the process's, another model sets its own
              val g = myGate
              if g != null && (!shortPrompt || g.nn.wanted) then session.shareEnd = true
              val t = System.nanoTime()
              val before = session.prefillAt
              val r = !gone && session.prefillStep(use)
              // the first step finds the state kept: what it restored was not read
              mlx.timeline.tokensIn.addAndGet(math.max(0, session.prefillAt -
                (if before < 0 then session.timing.cachedTokens else before)))
              if !r && !gone && !cancelled && !deciding then { deciding = true; mlx.decoders.incrementAndGet() }
              (r, System.nanoTime() - t) },
            math.max(0, session.promptLength - session.prefillAt), born, batchClass)
          more = m
          val ms = math.max(1.0, nanos / 1e6)
          if MlxBackend.trace then System.err.println(f"[Trace] chunk $use tokens: $ms%.0f ms (at ${session.prefillAt})")
          if more then
            chunker.took(use, ms, target, latency = shared)
            if !shared then passes.took(use, ms, MlxBackend.passMs)
        prefilled = true
        leaderDone()
      if cancelled then return None
      mlx((if gone then None else session.next()).map { t =>
        mlx.timeline.tokensOut.incrementAndGet()
        val piece = stream.push(t)
        sb.append(piece)
        piece
      })
    def text: String = sb.toString
    def timing: Timing =
      val t = session.timing
      Timing(t.promptTokens, t.prefillNanos, t.tokens, t.decodeNanos, t.cachedTokens, t.prefillWorkNanos)
    def byStop: Boolean = session.endedByStop
    // closed once: the request's thread and another (the idle watchdog, a forced unload) both close it
    private val closed = MlxBackend.Once()
    def close(): Unit = mlx {
      closed {
        gone = true
        leaderDone()
        if deciding then { deciding = false; mlx.decoders.decrementAndGet() }
        session.close()
        if pictures != null then pictures.nn.close()
        live -= 1
        if batch.rounds > 0 then
          System.err.println(f"[Info] batch: ${batch.rounds} rounds, " +
            f"${batch.stepped.toDouble / batch.rounds}%.2f a round")
        if session.passes > 0 then
          val what = if drafting then "drafts" else "guesses"
          System.err.println(s"[Info] $what: ${session.taken} of ${session.guessed} taken, " +
            s"${session.passes} passes of ${session.timing.tokens} tokens")
        MlxBackend.memory()
      }
    })

object MlxBackend:
  /** the drafts a round, set live (/admin/qwen4 `drafts`): -1 as configured; a model with no draft layer drafts none */
  @volatile var draftsNow: Int = -1
  /** a pass of a prompt read alone, tokens, set live (/admin/qwen4 `prefill_chunk`): 0 as configured and steered. To
   * compare sizes within one long read: past the memory there is, a pass reads the experts from the disk again, and its
   * time grows with its tokens (512, 1024 and 2048 all gave 70-97 tokens/s at 90-130k deep, 2027-01-02) */
  @volatile var chunkNow: Int = 0
  /** OKAY_MLX_TWINS=0: identical prompts read together are each read (as before) */
  def twins: Boolean = !sys.env.get("OKAY_MLX_TWINS").contains("0")
  def twinWaitSeconds: Long = sys.env.get("OKAY_MLX_TWIN_WAIT").flatMap(_.toLongOption).getOrElse(600L)
  final class TwinKey(val adapter: Any, val tokens: Array[Int]):
    override def hashCode: Int = java.util.Arrays.hashCode(tokens) * 31 + adapter.hashCode
    override def equals(o: Any): Boolean = o match
      case k: TwinKey => k.adapter == adapter && java.util.Arrays.equals(k.tokens, tokens)
      case _ => false
  /** the prompts being read now: the first of each is its leader; the gate opens when its reading is done */
  val leaders = java.util.concurrent.ConcurrentHashMap[TwinKey, Gate]()
  /** a leader's gate. `wanted`: somebody waits at it; `shared`: the state was kept for them */
  final class Gate extends java.util.concurrent.CountDownLatch(1):
    @volatile var wanted = false
    @volatile var shared = false
  /** OKAY_MLX_WORTH (128): a prompt under `Session.shortPrompt` tokens keeps a state only this many tokens or more
   * past the last kept, and its rest is read in one pass (`Session.worth`); 0: every mark kept, as before */
  val worth: Int = sys.env.get("OKAY_MLX_WORTH").flatMap(_.toIntOption).getOrElse(128)

  /** OKAY_MLX_HOT_DRAFTS=1: the model's own drafts also on hot experts (a pass of several tokens picking more experts than
   * the slots runs on the mapped full tensors) — for measuring; off by default */
  /** the weights mapped (mlx-scala's SafeTensors), not read: OKAY_MLX_MMAP=0 reads them */
  def mapped: Boolean = !sys.env.get("OKAY_MLX_MMAP").contains("0")
  def hotDrafts: Boolean = sys.env.get("OKAY_MLX_HOT_DRAFTS").contains("1")
  /** OKAY_MLX_HOT_GUESSES=0: no repeats checked on hot experts either */
  def hotGuessesOff: Boolean = sys.env.get("OKAY_MLX_HOT_GUESSES").contains("0")
  /** a wired limit set by hand (POST /admin/wired): kept over OKAY_MLX_WIRED_LIMIT for the next loads too (a load
   * puts every weight in the residency set: a limit set later leaves the buffers already made out of it) */
  @volatile var wiredByHand: Option[Long] = None
  /** the newest snapshots of each prefix cache read when the idle model is kept warm (OKAY_MLX_WARM_PREFIXES, 4) */
  val warmPrefixes: Int = sys.env.get("OKAY_MLX_WARM_PREFIXES").flatMap(_.toIntOption).getOrElse(4)

  final case class CacheStats(memoryEntries: Int, memoryBytes: Long, diskEntries: Int, diskBytes: Long)

  /** a generation that can be stopped from another thread: its prefill and decode end at the next step */
  trait Cancellable extends Llm.Generation:
    def cancel(): Unit
    /** the prompt fed so far and its length: a long prefill's progress */
    def progress: (Int, Int)
    /** what its state holds on the GPU (mlx-scala's `Session.stateBytes`: as of its last chunk or 32nd token) */
    def stateBytes: _root_.mlx.llm.Model.Bytes = _root_.mlx.llm.Model.Bytes(0L, 0L, 0L)

  /** a body run once, whichever thread gets there first: a generation closed from the request's thread and from
   * another (the idle watchdog, a forced unload) frees its session and its live count once */
  final class Once:
    private val done = java.util.concurrent.atomic.AtomicBoolean(false)
    def apply(f: => Unit): Unit = if done.compareAndSet(false, true) then f

  /** a prompt's chunk while other requests are going: about a third of a second of prefill on Qwen3.6-35B */
  val sharedChunk: Int = sys.env.get("OKAY_MLX_SHARED_CHUNK").flatMap(_.toIntOption).getOrElse(1024)
  /** how long a prefill chunk may hold the MLX thread while others are going (ms): the steps wait for at most that */
  val trace: Boolean = sys.env.contains("OKAY_MLX_TRACE")
  val chunkTargetMs: Double = sys.env.get("OKAY_MLX_CHUNK_MS").flatMap(_.toDoubleOption).getOrElse(250.0)
  /** the least a shared chunk shrinks to (tokens): at depth even this is a long pass */
  /** how long a chunk may take while the prompt is read alone (ms): the next request waits for at most that */
  val aloneChunkMs: Double = sys.env.get("OKAY_MLX_ALONE_CHUNK_MS").flatMap(_.toDoubleOption).getOrElse(4000.0)
  /** a pass of a prompt read alone at most about so long (ms), on a model that fills the machine (`PassLimit`), live
   * (/admin/qwen4 `pass_ms`; OKAY_MLX_PASS_MS; 0: no limit) */
  @volatile var passMs: Double = sys.env.get("OKAY_MLX_PASS_MS").flatMap(_.toDoubleOption).getOrElse(750.0)
  val leastPass = 128
  /** a model of half the machine's memory or more: its weights are what macOS lets go of first */
  def fills(bytes: Long): Boolean = Ceiling.physicalBytes > 0 && bytes >= Ceiling.physicalBytes / 2
  val minChunk: Int = sys.env.get("OKAY_MLX_MIN_CHUNK").flatMap(_.toIntOption).getOrElse(64)

  /** MLX's memory after a request: what its arrays hold, what it keeps for reuse, the most it held */
  def memory(): Unit =
    val m = _root_.mlx.Mlx
    System.err.println(f"[Info] memory: MLX active ${m.activeMemory / 1e9}%.1f GB, kept for reuse " +
      f"${m.cacheMemory / 1e9}%.1f GB, peak ${m.peakMemory / 1e9}%.1f GB")

  /** the chat template's arguments: thinking as asked, and the model's past think blocks kept — Qwen3.6's template
   * draws them apart once a person speaks again unless asked to keep them, and a prompt whose beginning changed
   * misses the prefix cache (every new message computed the agent's last task again; mlx-scala's PrefixLawSuite) */
  def kwargs(ask: Ask): Map[String, Any] = Map("enable_thinking" -> ask.thinking, "preserve_thinking" -> true)

  /** the model of a directory, loaded on the backend's own MLX thread; its prompts' prefixes kept in memory and on
   * disk — under OKAY_MLX_PREFIXES (`off`: memory alone), else ~/.cache/okay-mlx/prefixes — so a restart does not
   * compute an agent's system prompt again. Sampling as `Settings` says: the model's generation_config.json, the
   * penalties' variables, ~/.config/okay-mlx/models.json (for clients that send none: Anthropic's API has none) */
  def open(name: String, dir: Path, mlx: OnThread = OnThread.shared, hot: Option[Int] = None): MlxBackend =
    mlx {
      // the weights mapped (mlx-scala's SafeTensors): loaded at once, the pages the file's — OKAY_MLX_MMAP=0 reads them;
      // an unaligned file aligned where it is, once (HuggingFace's blob) — OKAY_MLX_ALIGN=copy keeps it, copies it
      val mapped = MlxBackend.mapped
      val mixture = Memory.mixture(dir)
      // the hot experts: as asked, else as the owner set them, else as the machine's memory allows
      val slots =
        if !mapped || !mixture then 0
        else hot.orElse(Settings.expertSlotsSet(name))
          .getOrElse(Memory.slotsFor(Memory.bytes(dir), Memory.room, Memory.pressure, Memory.contextReserve, Ceiling.physicalBytes))
      if slots > 0 then System.err.println(f"[Info] $name: $slots hot experts a layer (room ${Memory.room / 1e9}%.1f GB " +
        f"for ${Memory.bytes(dir) / 1e9}%.1f, pressure ${Memory.pressure})")
      val model = Model.load(dir, mapped, inPlace = !sys.env.get("OKAY_MLX_ALIGN").contains("copy"),
        expertSlots = slots)
      val root = sys.env.get("OKAY_MLX_PREFIXES") match
        case Some("off") => None
        case Some(p) => Some(Path.of(p))
        case None => Some(Path.of(sys.props("user.home"), ".cache", "okay-mlx", "prefixes"))
      val disk = Memory.gigabytes("OKAY_MLX_PREFIX_DISK_GB", 12.0)
      val store = root.map(r => PrefixStore.forModel(r, dir, model, disk)).orNull
      // what MLX keeps beyond the weights, bounded: its freed buffers (a long prompt's, gigabytes, else kept whole) and
      // the prefixes in memory (on disk too: one evicted comes back from there) — unbounded, a 16k prompt on
      // Qwen3.6-35B left 23 GB active + 5 GB kept on a 38 GB machine: it paged, 0.2 tok/s until restarted
      _root_.mlx.Mlx.setCacheLimit(Settings.cacheBytes(name))
      val prefixes = Peers.share(Memory.gigabytes("OKAY_MLX_PREFIX_GB", if store == null then 4.0 else 1.5))
      val sampling = Settings.of(name, Sampling.of(dir))
      System.err.println(s"[Info] $name samples as $sampling")
      // WIRED LIMIT (Metal residency budget): OKAY_MLX_WIRED_LIMIT — "0" disables (Metal pages buffers in and out;
      // stable speed, but system GPU memory grows); else a byte value caps residency (speed when under the cap, drops
      // ~5x when buffers are evicted — see github.com/jundot/omlx/issues/5996). The previous limit back (0: disabled)
      MlxBackend.wiredByHand.map(_.toString).orElse(sys.env.get("OKAY_MLX_WIRED_LIMIT")).foreach { v =>
        val prev = _root_.mlx.Mlx.setWiredLimit(v.toLong)
        System.err.println(s"[Info] $name: wired limit ${prev / 1e9} -> ${v.toLong / 1e9} GB")
      }
      val backend = MlxBackend(name, model, Chat.load(dir), sampling, PrefixCache(prefixes, store), mlx,
        Settings.guesses(name), Settings.drafts(name), slots, mixture,
        Memory.bytes(dir))
      backend.dir = dir
      val alpha = Settings.expertFavour(name)
      if alpha > 0f && backend.setFavour(alpha) then
        System.err.println(s"[Info] $name: the router leans on the hot cache by $alpha")
      backend
    }

  /** a thread all MLX calls run on: `apply(f)` runs `f` there (at once if on it already) and gives its value */
  object OnThread:
    /** the share of the MLX thread's time prompts get while steps wait (0.5: as much as the steps) */
    val prefillShare: Double = sys.env.get("OKAY_MLX_PREFILL_SHARE").flatMap(_.toDoubleOption).getOrElse(0.5)
    /** OKAY_MLX_LANES=0: one lane in arrival order, as before the lanes (for measuring) */
    val lanes: Boolean = !sys.env.get("OKAY_MLX_LANES").contains("0")
    val graceMs: Double = sys.env.get("OKAY_MLX_GRACE_MS").flatMap(_.toDoubleOption).getOrElse(500.0)
    /** a prompt read for longer than this (OKAY_MLX_BULK_AGE_SECONDS, 60) goes by its arrival, not by its length */
    @volatile var ageNanos: Long =
      sys.env.get("OKAY_MLX_BULK_AGE_SECONDS").flatMap(_.toDoubleOption).getOrElse(60.0).*(1e9).toLong
    /** the MLX thread ahead of the other programs' for a core (`ThreadClass`), live (/admin/qwen4 `thread_class`;
     * OKAY_MLX_THREAD_CLASS=0: as any thread). A step is a third or more encoding on the CPU, and a thread that works
     * sinks (31 to 10) among busy programs. Two answers beside 14 busy loops, 2027-01-01: the 4B 98 -> 163 tok/s, on a
     * quiet machine the same */
    @volatile var interactive: Boolean = !sys.env.get("OKAY_MLX_THREAD_CLASS").contains("0")
    /** THE process's: MLX's streams are the thread's that started MLX (mlx-scala keeps them once), so every model
     * of a process runs on this one */
    lazy val shared: OnThread = OnThread(keepTimeline = true)
  /** THE MLX THREAD, in two lanes: `apply` (a token's step, a status read, a load: short, someone waiting on a stream)
   * and `bulk` (a prompt's chunk: long, and nobody sees it move). While steps wait, a bulk task runs only once the
   * bulk lane's share of the time is due: after a task of `d` ms, the steps get `d * (1 - share) / share` ms
   * (OKAY_MLX_PREFILL_SHARE, 0.5: as much as the prompts) — before, one lane in arrival order gave a session
   * decoding beside another's long prompt ONE step a chunk (Qwen4 at 40k depth: 0.4 tok/s against 30 alone). With
   * no session decoding a bulk task goes at once (a prompt alone is read at full speed). A session decoding comes
   * back for its next step only after it has written its token out (milliseconds, on a busy server tens): its
   * share is kept for it (`decoders`, counted by the sessions) unless it has not come back in `graceMs` (a hung
   * client, a pause) */
  final class OnThread(share: Double = OnThread.prefillShare, graceMs: Double = OnThread.graceMs,
      keepTimeline: Boolean = false):
    /** the sessions decoding now (past their prompt, not closed): they come back for steps */
    val decoders = java.util.concurrent.atomic.AtomicInteger()
    /** what this thread's time goes to (`Timeline`): the process's own thread writes it down */
    val timeline = Timeline(if keepTimeline then Timeline.at else null)
    @volatile private var thread: Thread | Null = null
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val wake = lock.newCondition()
    private val steps = java.util.ArrayDeque[Runnable]()
    // THE BULK LANE'S CHOICE: an interactive request's chunk before a batch one's; among them the SHORTEST prompt first
    // (by the tokens it has left), arrival order among equals — in arrival order four 190-token prompts each waited
    // behind a 150k-token one's chunk (6 s) and took a minute to start. But shortest-first alone STARVES a long prompt
    // while shorter ones keep coming: opencode's 17k-token first request waited ~50 min behind a batch of 4476-token
    // prompts (2026-12-21). So a request whose prompt has been read for longer than `OnThread.ageNanos` goes by its
    // arrival, the oldest first, before the young ones
    private final class Bulk(val left: Int, val seq: Long, val task: Runnable, val born: Long, val batch: Boolean)
    private val bulkSeq = java.util.concurrent.atomic.AtomicLong()
    private val bulks = java.util.ArrayList[Bulk]()
    private def takeBulk(now: Long): Bulk =
      var best = -1
      def better(a: Bulk, b: Bulk): Boolean =
        if a.batch != b.batch then !a.batch
        else
          val aOld = now - a.born > OnThread.ageNanos
          val bOld = now - b.born > OnThread.ageNanos
          if aOld != bOld then aOld
          else if aOld then a.born < b.born || a.born == b.born && a.seq < b.seq
          else a.left < b.left || a.left == b.left && a.seq < b.seq
      var i = 0
      while i < bulks.size do
        if best < 0 || better(bulks.get(i), bulks.get(best)) then best = i
        i += 1
      bulks.remove(best)
    private var bulkAfter = 0L      // nanoTime before which a bulk task waits while steps do
    private var lastStep = 0L       // nanoTime the step lane last ran
    private var stepBusy = 0L; private var bulkBusy = 0L; private var traceAt = System.nanoTime()   // OKAY_MLX_TRACE
    private val owed = if share >= 1.0 then 0.0 else (1.0 - share) / math.max(share, 0.01)
    locally:
      val t = Thread(() => loop(), "mlx")
      t.setDaemon(true)
      thread = t
      t.start()
    private var classNow = false
    private def loop(): Unit =
      while true do
        if classNow != OnThread.interactive then { classNow = OnThread.interactive; ThreadClass.set(classNow): Unit }
        var task: Runnable | Null = null
        var isBulk = false
        var waiting = 0
        lock.lock()
        try
          while task == null do
            val now = System.nanoTime()
            val idle = decoders.get == 0 || now - lastStep > graceMs * 1e6
            if !bulks.isEmpty && (steps.isEmpty && idle || now >= bulkAfter) then
              task = takeBulk(now).task; isBulk = true
            else if !steps.isEmpty then task = steps.poll()
            else if !bulks.isEmpty then
              // a session decoding is about to come back for its step: wait for it (or the share's end, or the grace's)
              val wait = math.max(1L, (graceMs * 1e6).toLong - (now - lastStep))
              wake.awaitNanos(math.min(wait, math.max(1L, bulkAfter - now)))
              if decoders.get > 0 then timeline.stood(System.nanoTime() - now)
            else
              wake.await()
              if decoders.get > 0 then timeline.stood(System.nanoTime() - now)
          waiting = bulks.size
        finally lock.unlock()
        val t0 = System.nanoTime()
        try task.nn.run() catch case _: Throwable => ()   // a task reports its own failure to its caller
        val t1 = System.nanoTime()
        timeline.took(isBulk, t1 - t0, decoders.get, waiting, t1)
        BigLock.active()   // this gateway is working: a low-priority peer holds its prompt chunks back
        if MlxBackend.trace then
          if isBulk then bulkBusy += t1 - t0 else stepBusy += t1 - t0
          if t1 - traceAt > 5_000_000_000L then
            val wall = (t1 - traceAt).toDouble
            System.err.println(f"[Trace] thread: steps ${stepBusy / wall * 100}%.0f%%, bulk ${bulkBusy / wall * 100}%.0f%%, idle ${100 - (stepBusy + bulkBusy) / wall * 100}%.0f%%")
            traceAt = t1; stepBusy = 0; bulkBusy = 0
        lock.lock()
        try
          if isBulk then bulkAfter = t1 + ((t1 - t0) * owed).toLong
          else lastStep = t1
        finally lock.unlock()
    private def run[A](lane: java.util.ArrayDeque[Runnable], f: => A): A = submit(lane.add(_), f)
    private def submit[A](add: Runnable => Unit, f: => A): A =
      // a latch, not a CompletableFuture: Scala Native's CompletableFuture.get SPINS (a thread of each waiting request at
      // 100% CPU — ten requests starved the MLX thread: 0.1 tok/s, 2026-12-12); a latch parks
      val done = java.util.concurrent.CountDownLatch(1)
      val out = java.util.concurrent.atomic.AtomicReference[Either[Throwable, A] | Null](null)
      val r: Runnable = () =>
        try out.set(Right(f)) catch case e: Throwable => out.set(Left(e))
        finally done.countDown()
      lock.lock()
      try { add(r); wake.signal() } finally lock.unlock()
      done.await()
      out.get().nn match
        case Right(a) => a
        case Left(e) => throw e
    def apply[A](f: => A): A =
      if Thread.currentThread() eq thread then f else run(steps, f)
    /** a long task (a prompt's chunk) in the bulk lane: waits for the steps' turns. `left`: the prompt's tokens still
     * to read; `born`: when its request began reading (nanoTime); `batch`: a batch job's, after interactive ones */
    def bulk[A](f: => A, left: Int = Int.MaxValue, born: Long = System.nanoTime(), batch: Boolean = false): A =
      if Thread.currentThread() eq thread then f
      else if OnThread.lanes then
        submit(r => { bulks.add(Bulk(left, bulkSeq.getAndIncrement(), r, born, batch)); () }, f)
      else run(steps, f)

  /** OKAY_MLX_DUMP=<dir>: each rendered prompt written there (where two turns' prompts part, a cache misses) */
  private val dumped = java.util.concurrent.atomic.AtomicInteger()
  private def dump(chat: Chat, ask: Ask): Unit = sys.env.get("OKAY_MLX_DUMP").foreach { dir =>
    java.nio.file.Files.writeString(Path.of(dir, s"prompt-${dumped.incrementAndGet()}.txt"),
      chat.template(ask.messages.map(identity), ask.tools, true, kwargs(ask)))
  }
