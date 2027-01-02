package okay.mlx

import okay.llm.{Ask, Llm, Timing}
import mlx.llm.Models
import scala.jdk.CollectionConverters.*

/** MODELS BY REQUEST: the model a request names — a repository in the HuggingFace cache that loads
 * (`mlx-community/Qwen3.5-9B-MLX-4bit`) — loaded in place of the one there, ONE in memory at a time — but a SMALL one
 * (at most half the size of the one there, 8 GB, with the room for it) is loaded BESIDE it as a GUEST: a title
 * request on a 4B model must not unload a 35B model with 100k tokens of conversation cached (its prefixes lost: ten
 * minutes to compute them again); any other name
 * (Claude Code's `claude-…`, rozum's `claude-rozum-…` for its small requests) the one there now, so those never
 * switch it. A switch waits for the generations on the old model to end — one with no token asked for a minute
 * (its client gone) closed — then frees the old model before loading the new. All on one MLX thread.
 *
 * MANAGED (`Admin`): a model loaded or reloaded at once (`switchTo`), the memory given back (`unload`: none in memory,
 * the next request loads the one it names, else the last one), unloaded by itself after `Settings.unloadAfter`
 * minutes with nothing asked; its state read without waiting for a load (`state`) */
final class Switching(first: String, mlx: MlxBackend.OnThread = MlxBackend.OnThread.shared) extends Llm.Backend:
  private var current: MlxBackend | Null = null
  // a small model beside `current` (see above), unloaded after its own idle time; its requests do not keep `current` busy
  private var guest: MlxBackend | Null = null
  @volatile private var guestUsed = System.nanoTime()
  // the model to load when none is: the one there last (and its adapter)
  @volatile private var last: (String, Option[String]) = (first, None)
  private val running = scala.collection.mutable.LinkedHashSet.empty[Running]
  // heavy requests waiting for room: first come first served
  private val heavyWaiters = scala.collection.mutable.Queue.empty[Waiter]
  // their count for `state`, which reads it without the lock (a queue's size read there races with enqueue/dequeue)
  private val waitingCount = java.util.concurrent.atomic.AtomicInteger(0)
  // what a phone (okay-remote) or an owner said of a client: held (its next heavy request waits), a priority (the
  // waiters' order: the higher first, then the older); in memory, gone with the gateway
  private val controls = java.util.concurrent.ConcurrentHashMap[String, Switching.Control]()
  private def controlOf(client: String): Switching.Control = Option(controls.get(client)).getOrElse(Switching.Control())
  /** a client held or released, given a priority; one of the two defaults is no entry. Wakes the waiters */
  def control(client: String, paused: Option[Boolean], priority: Option[Int]): Switching.Control = synchronized {
    val c = controlOf(client)
    val now = Switching.Control(paused.getOrElse(c.paused), priority.getOrElse(c.priority).max(-9).min(9))
    if now == Switching.Control() then controls.remove(client) else controls.put(client, now)
    notifyAll()
    now
  }
  /** a client's generations running stopped (not its waiting request: that is held or released) */
  def cancelClient(client: String): Int = synchronized {
    val mine = running.toVector.filter(_.client == client)
    Metrics.cancelled.addAndGet(mine.size)
    mine.foreach(_.cancel())
    notifyAll()
    mine.size
  }
  /** the waiter to go next: not held, the highest priority, the oldest of those */
  private def nextWaiter: Option[Waiter] = Switching.pick(heavyWaiters.toSeq, _.client, controlOf, _.batch)
  @volatile private var switching = false
  @volatile private var loading: Option[String] = None

  private var changed = System.nanoTime()
  private var warned = false
  // the gateways alive when the KV budget was last applied (see the idle thread)
  private var kvPeers = -1
  @volatile private var used = System.nanoTime()
  // MLX's buffers given back in this pause already (a request starts a new one)
  @volatile private var trimmed = false
  @volatile private var warmedAt = 0L
  @volatile private var lastTiming: Option[(Timing, Long)] = None
  // when a generation's measurement was already acted on (epoch ms): one slow one walks the ladder down once
  @volatile private var judgedAt = 0L
  // whether the last judged generation ran beside another (per-session speed then need not mean paging)
  @volatile private var lastConcurrent = false
  // the hot experts set by hand and held: the ladder does not move them
  @volatile private var held = false
  // WHAT THE MACHINE READ BACK WHILE THE MODEL WORKED (`Layered`): the time something ran since the last look, and the
  // machine's pageins then; not judged before `settled`: a model just loaded, or idle for minutes, reads its pages
  // back once
  private var busySince = 0L
  private var busyNanos = 0L
  private var pageinsThen = -1L
  private var promptsThen = 0L
  private var settled = 0L
  private var quiet = Layered.easy
  private var steppedBack = false
  private def settle(seconds: Int): Unit =
    settled = System.nanoTime() + seconds * 1_000_000_000L
    pageinsThen = -1L
  @volatile private var snapshot: Switching.Loaded | Null = null

  // the first model: a model not there (deleted since) leaves the gateway up with none loaded; none after an idle
  // restart (the process started afresh to give its memory back: the next request loads the model it names)
  current = Switching.afterIdle() match
    case Some(model) =>
      last = (model, None)
      System.err.println(s"[Info] started afresh after an idle unload: no model loaded ($model next, if none is named)")
      null
    // MLX_MODEL=none: nothing is loaded until a request names its model
    case None if first == "none" =>
      System.err.println("[Info] no model loaded: the first request names it")
      null
    case None =>
      try load(first) catch case e: Exception =>
        System.err.println(s"[Warn] $first did not load: ${e.getMessage}")
        null

  private def load(repo: String, hot: Option[Int] = None, asGuest: Boolean = false): MlxBackend =
    val dir = Models.snapshot(repo).getOrElse(sys.error(s"$repo is not in the HuggingFace cache"))
    System.err.println(s"[Info] loading $repo" + (if asGuest then " (a guest)" else ""))
    loading = Some(repo)
    if !asGuest then held = false
    // a benchmark or a trainer holding the big-model lock leaves for a gateway (BigLock)
    if Memory.bytes(dir) >= 8_000_000_000L then BigLock.reclaim()
    val found = Memory.room
    // the same big model already held by another process (stable + next): its pages are shared, so no hot copies of
    // our own — every expert read from the mapped weights (0 hot)
    val shared = Memory.bytes(dir) >= 8_000_000_000L && !asGuest && BigLock.coHolders(dir.toString) > 0
    val hotNow = if shared then Some(0) else hot
    BigLock.beside(shared, BigLock.peerBusy(), BigLock.service).foreach { why =>
      loading = None
      throw Ceiling.Refused(s"$repo is not loaded: $why")
    }
    if shared then System.err.println(s"[Info] $repo is held by another process: its weights are shared, no hot copies of ours")
    try
      if !asGuest then changed = System.nanoTime()
      // room under the memory ceiling: idle holders (a Weft model) give back, or the load is refused saying who holds what
      if !asGuest then Ceiling.make(dir.toString, repo, Memory.bytes(dir))
      // by layers (`Layered`): opened on copies (its experts' pages then read as they are used, not all
      // ahead) and put on the layers it needs at once
      val layered = !asGuest && hotNow.isEmpty && Memory.layered(dir) && Settings.expertSlotsSet(repo).isEmpty
      val b = MlxBackend.open(repo, dir, mlx, if layered then Some(Layered.slots) else hotNow)
      if layered && b.slots > 0 then
        val n = Layered.forContext(Ceiling.physicalBytes, b.bytes, 0L)
        b.reslot(if n == 0 then 0 else Layered.slots, Some(n))
      if !asGuest then { settle(60); quiet = Layered.easy; steppedBack = false }
      // A HOT SET TOO BIG TO KEEP: its experts in memory take room that the model's own pages then want — Qwen4's 64
      // hot (21.1 GB of a 35.2 GB model that found 27 GB) left nothing, and a 27k-token prompt's prefill read them
      // back from the disk for 240 s, its decode 0.4 tok/s; 32 hot (10.6 GB) gave 32 tok/s (2026-12-04). Measured
      // after the load — the config says the file's size, not what the hot copy costs (oQ4e keeps them wider)
      if !asGuest && hotNow.isEmpty then
        // the hot copies alone: MLX counts the mapped weights in its active memory too
        val held = Memory.copies(mlx(_root_.mlx.Mlx.activeMemory), if MlxBackend.mapped then Memory.bytes(dir) else 0L)
        if b.mixture && b.slots > 32 && Memory.tooHot(held, found) then
          System.err.println(f"[Warn] ${b.name}: ${b.slots} hot experts take ${held / 1e9}%.1f GB of the " +
            f"${found / 1e9}%.1f GB it found: 32, the pages of its own experts need the room")
          if b.reslot(32) then changed = System.nanoTime()
      mlx(b.measureHot())
      System.err.println(f"[Info] $repo loaded: MLX holds ${mlx(_root_.mlx.Mlx.activeMemory) / 1e9}%.1f GB " +
        s"(${b.slots} hot experts a layer)")
      if !asGuest then
        last = (repo, b.adapter)
        snapshot = Switching.Loaded(repo, b.adapter, b.bytes, b.mixture, b.slots, System.currentTimeMillis(), b.favour,
          b.hotLayers)
        BigLock.own(dir.toString, b.bytes, mlx(_root_.mlx.Mlx.activeMemory))
      b
    finally loading = None

  private def free(): Unit =
    val c = current
    if c != null then
      last = (c.name, c.adapter)
      // the state first: a close that throws must not leave a closed model as the one in memory
      current = null
      snapshot = null
      BigLock.disown()
      try c.close()
      finally
        try System.err.println(f"[Info] ${c.name} closed: MLX holds ${mlx(_root_.mlx.Mlx.activeMemory) / 1e9}%.1f GB")
        catch case _: Exception => ()

  private def freeGuest(): Unit =
    val g = guest
    if g != null then
      guest = null
      g.close()
      System.err.println(f"[Info] guest ${g.name} closed: MLX holds ${mlx(_root_.mlx.Mlx.activeMemory) / 1e9}%.1f GB")

  /** the guest for a request naming `w` (no adapter) while `current` is another model: the one there, or one loaded now
   * when it is small and the room allows; none when the request should switch `current` instead. Called holding the lock */
  private def guestFor(w: String, a: Option[String]): Option[MlxBackend] =
    val c = current
    if c == null || Switching.guestsOff || a.nonEmpty || (w == c.name && a == c.adapter) then None
    else if guest != null && guest.nn.name == w then Some(guest.nn)
    else
      val bytes = Models.snapshot(w).map(Memory.bytes).getOrElse(Long.MaxValue)
      val room = Memory.room
      val ok = !switching && bytes <= c.bytes / 2 && bytes <= (8L << 30) && room >= Switching.guestMargin &&
        Memory.pressure < 2
      if !ok then
        System.err.println(f"[Info] $w (${bytes / 1e9}%.1f GB) is not a guest beside ${c.name} " +
          f"(${c.bytes / 1e9}%.1f GB; room ${room / 1e9}%.1f GB, pressure ${Memory.pressure}): it takes its place")
        None
      else
        freeGuest()
        try
          val b = load(w, asGuest = true)
          guest = b
          guestUsed = System.nanoTime()
          System.err.println(f"[Info] guest $w beside ${c.name}: MLX holds ${mlx(_root_.mlx.Mlx.activeMemory) / 1e9}%.1f GB")
          Some(b)
        catch case e: Exception =>
          System.err.println(s"[Warn] guest $w did not load: ${e.getMessage}")
          None

  def name: String =
    val (m, a) = Option(snapshot).fold(last)(s => (s.model, s.adapter))
    m + a.fold("")("+" + _)

  // THE MODEL LIST, kept a few seconds: `Models.cached` walks the HuggingFace cache and reads each model's
  // config.json, and it is asked on every request (`wanted`) and on every `/v1/models` poll (a client polls it);
  // a model downloaded a moment ago is under the TTL too late for `wanted`, which serves it from the loaded one
  @volatile private var modelsAt: Long = 0L
  @volatile private var modelsNow: Vector[String] = Vector.empty
  private def modelsCached: Vector[String] =
    if System.nanoTime() - modelsAt < Switching.modelsKept then modelsNow
    else
      val v = Models.cached()
      modelsNow = v
      modelsAt = System.nanoTime()
      v

  override def models: Vector[String] =
    val settings = Settings.read()   // once for the list, not once a model
    val all = modelsCached.filterNot(Settings.hidden(_, settings))
      .flatMap(m => m +: Adapters.of(m).map(a => s"$m+$a"))
    name +: (all.filterNot(_ == name) ++ Weft.models)

  /** the model for a request and its adapter: the one it names if that one loads (`<repo>+<adapter>`: with an
   * adapter that is there), else the one there now (or last) as it is */
  // an adapter of PLE rows is the request's own (`MlxBackend.start`): the model as it is, nothing switched
  private def wanted(ask: Ask): (String, Option[String]) =
    ask.model.map(Adapters.split(_)).map((m, a) => (m, a.filterNot(Adapters.ple(_))))
      .filter((m, _) => m.contains("/") && modelsCached.contains(m))
      .getOrElse(Option(current).fold(last)(c => (c.name, c.adapter)))

  /** its client gone without a word: no step for a minute, nor of another answer to the SAME request - `n` answers are
   * written one after another, and the second of two was closed as abandoned while the first was being written: it
   * came back empty (21 answers on 2027-01-01) */
  private def silent(r: Running, now: Long): Boolean =
    Switching.silent(now, r.inside, r.last,
      running.iterator.filter(o => (o ne r) && o.token != null && (o.token eq r.token)).map(o => (o.inside, o.last)))

  /** the generations running let end (one silent for a minute: its client gone, closed) */
  private def drain(): Unit =
    while running.nonEmpty do
      val now = System.nanoTime()
      running.filter(silent(_, now)).foreach(_.abandon())
      if running.nonEmpty then wait(1000)

  /** `w` with adapter `a` in memory — loaded, switched to, or (`reload`) loaded again — the generations on another
   * let end first. Called holding the lock */
  private def ensure(w: String, a: Option[String], reload: Boolean = false): MlxBackend =
    while switching do wait(1000)
    val c = current
    if c == null || reload || w != c.name || a != c.adapter then
      switching = true
      try
        drain()
        if current == null || reload || w != current.nn.name then
          freeGuest()
          free()
          current = load(w)
        // what the model has, not what was asked: one that takes no adapters keeps none
        current.nn.use(a)
        snapshot = snapshot.nn.copy(adapter = current.nn.adapter)
        last = (w, current.nn.adapter)
      finally
        switching = false
        notifyAll()
    current.nn

  /** the backend for `ask`, the model switched first if it names another — or its adapter put on or off (the model
   * not loaded again, the generations on it let end first: an adapter is the model's for all of them); held (a
   * generation) until released */
  private def hold(ask: Ask, reserve: Boolean = true, inner: Boolean = false): (MlxBackend, Running) = synchronized {
    val client = Option(Switching.client.get).getOrElse("?")
    val heavy = Memory.heavy(ask)
    if reserve && !heavy && !inner then giveWay(client)
    val (w, a) = wanted(ask)
    // who asks for another model than the one there: the name asked, the client, what runs (a switch loses the
    // prefixes of the model unloaded: with 100k tokens of an agent's conversation, ten minutes to compute again)
    val c0 = current
    if c0 != null && (w != c0.name || a != c0.adapter) then
      System.err.println(s"[Info] request for $w${a.fold("")("+" + _)} (named: ${ask.model.getOrElse("-")}, client: $client) " +
        s"while ${c0.name} is loaded and ${running.size} generation(s) run")
    guestFor(w, a) match
      case Some(g) =>
        val r = Running(g.name, client, onGuest = true)
        if reserve then
          guestUsed = System.nanoTime()
          begin(r)
          if running.size > 1 then running.foreach(_.crowded = true)
        (g, r)
      case None =>
        val key = Switching.requestKey(client, ask)
        // A LIGHT REQUEST FOR ANOTHER MODEL that cannot be a guest (a title, a summary an agent asks of a small model)
        // is served by the model there, when it was used lately: a switch is a reload and the conversation's prefixes
        // out of memory (236 loads of a 4B beside Qwen4 in a week, 0 guests); a heavy one is a real choice of model
        // (a model made in the workshop is asked for on purpose: never swapped for another)
        val stays = c0 != null && (w != c0.name || a != c0.adapter) && !heavy && Switching.lightStays &&
          !Workshop.made(w, a) &&
          System.nanoTime() - used < Switching.recent
        if stays then Metrics.lightStays.incrementAndGet()
        if stays then
          System.err.println(s"[Info] a light request for $w${a.fold("")("+" + _)} (client: $client) is served by " +
            s"${c0.name}: it was used lately, a switch would unload it")
        def ready(): MlxBackend = if stays then ensure(c0.name, c0.adapter) else ensure(w, a)
        val b = ready()
        val on = b.adapter
        if reserve then
          // a heavy request waits only while the room for another generation is short, rather than page
          // with those running (two 117k-token streams on Qwen4 without the room: 0.3 tok/s each; one: 31)
          awaitRoom(client, key, b, heavy)
          // the wait gives the lock up: another request may have switched the model, or an unload freed it, meanwhile
          if (current ne b) || b.adapter != on then ready()
        val r = Running(name, client, heavy = heavy, key = key)
        if reserve then
          if running.isEmpty then fitMemory(Memory.contextBytes(ask))
          used = System.nanoTime(); trimmed = false
          begin(r)
          if running.size > 1 then running.foreach(_.crowded = true)
        (current.nn, r)
  }

  /** A LIGHT REQUEST GIVES WAY to a heavy one that has waited long for the room: light ones never wait for it, so a
   * script asking them one after another kept something running always, and an agent's prompt started only at the
   * gate's 300 s (62 times in the log, 2026-12-28). Held until the heavy one starts, `Switching.yieldSeconds` at most.
   * Called holding the lock, before the request holds anything */
  private def giveWay(client: String): Unit =
    val batch = Switching.batch.get == java.lang.Boolean.TRUE
    val deadline = System.nanoTime() + Switching.yieldSeconds * 1000000000L
    var said = false
    def due = nextWaiter.filter(w => Switching.givesWay(System.nanoTime() - w.since, w.batch, batch,
      running.exists(_.heavy)))
    var waiter = due
    while waiter.nonEmpty && System.nanoTime() < deadline do
      if Option(Switching.token.get).exists(_.cancelled) then
        Metrics.dropped.incrementAndGet()
        throw new java.util.concurrent.CancellationException("the client is gone")
      if !said then
        said = true
        Metrics.gaveWay.incrementAndGet()
        System.err.println(s"[Info] $client gives way to ${waiter.get.client}, waiting for room")
      used = System.nanoTime()
      wait(1000)
      waiter = due

  /** THE ROOM WAIT: a heavy request (`Memory.heavy`) waits while the room is short for another generation
   * (`Memory.roomFor`); when it is not, it can share the batch with other heavy requests. The head of the queue first —
   * two heavy requests arriving together both passed the room test at the same moment when waiting was not counted,
   * and ran batched at 0.3 tok/s on a model without the room (2026-12-04). A light request never waits (a title
   * between an agent's steps), nor does a heavy one alone; `OKAY_MLX_GATE_SECONDS` (300) and it starts anyway,
   * logged. Called holding the lock: `wait` gives it up, a released generation wakes this one. */
  private def awaitRoom(client: String, key: String, model: MlxBackend, heavy: Boolean): Unit =
    if heavy then
      // the same request asked again (its client timed out and retried) means the older one is abandoned: one still
      // waiting is dropped, one still prefilling stopped — else the retries queue behind their own ghosts (a request
      // waits 300 s for a ghost, its own client gone by then, and a ghost's prefill runs for minutes). Not the other
      // answers of this very request (`n`): they have its token
      val mine = Switching.token.get
      heavyWaiters.filter(_.key == key).foreach { w =>
        System.err.println(s"[Info] $client: the same request, waiting, is dropped (asked again)")
        w.superseded = true
        Metrics.dropped.incrementAndGet()
      }
      running.filter(r => r.key == key && !r.onGuest && (mine == null || (r.token ne mine))).foreach { r =>
        System.err.println(s"[Info] $client: the same request, running, is stopped (asked again)")
        Metrics.cancelled.incrementAndGet()
        r.cancel()
      }
      notifyAll()
      val ticket = Waiter(key, client, Switching.batch.get == java.lang.Boolean.TRUE)
      heavyWaiters.enqueue(ticket)
      waitingCount.incrementAndGet()
      val deadline = System.nanoTime() + Switching.gateSeconds * 1000000000L
      var said = 0L
      def blocked = running.nonEmpty && !Memory.roomFor(Memory.room, running.size, Memory.reserve)
      try
        while ticket.superseded || controlOf(client).paused || !nextWaiter.exists(_ eq ticket) || blocked do
          if ticket.superseded then
            throw new java.util.concurrent.CancellationException("asked again by the same client")
          if Option(Switching.token.get).exists(_.cancelled) then
            Metrics.dropped.incrementAndGet()
            throw new java.util.concurrent.CancellationException("the client is gone")
          if System.nanoTime() >= deadline && !controlOf(client).paused then
            Metrics.gateTimeouts.incrementAndGet()
            System.err.println(f"[Warn] $client starts with ${Memory.room / 1e9}%.1f GB free, " +
              f"${running.size} generation(s) on ${model.name}, ${heavyWaiters.size} waiting: " +
              f"${Switching.gateSeconds} s passed")
            return
          if said == 0L then Metrics.waits.incrementAndGet()
          used = System.nanoTime() // waiting is being asked for: the idle unload must not take the model from under it
          if System.nanoTime() - said > 15L * 1000000000L then
            said = System.nanoTime()
            System.err.println(f"[Info] $client waits for room: ${Memory.room / 1e9}%.1f GB free, " +
              f"${running.size} generation(s) on ${model.name}, ${heavyWaiters.size} waiting")
          wait(1000)
      finally
        heavyWaiters.dequeueFirst(_ eq ticket)
        waitingCount.decrementAndGet()

  /** a model (`<repo>` or `<repo>+<adapter>`) in memory now — or loaded again (`reload`: its settings read anew) */
  def switchTo(model: String, reload: Boolean): Either[String, String] =
    val (m, a) = Adapters.split(model)
    if !Models.cached().contains(m) then Left(s"$m is not in the HuggingFace cache")
    else if model.contains('+') && a.isEmpty then Left(s"no adapter ${model.drop(model.lastIndexOf('+') + 1)} for $m")
    else synchronized {
      try { ensure(m, a, reload); used = System.nanoTime(); trimmed = false; Right(name) }
      catch case e: Exception => Left(s"$m did not load: ${e.getMessage}")
    }

  /** every generation stopped and every request waiting dropped (a client gone that the gateway cannot see): how many
   * generations were running */
  def cancelAll(): Int = synchronized {
    heavyWaiters.foreach(_.superseded = true)
    val n = running.size
    Metrics.cancelled.addAndGet(n)
    running.toVector.foreach(_.cancel())
    notifyAll()
    n
  }

  /** the hot experts a layer set by hand (0: all of them) — in place when the model can, else reloaded (its prefixes
   * written to disk first, read back after); refused while a generation runs. Until the memory changes: the idle
   * fitting moves it again by the ladder. `layers`: on that many layers alone; `hold`: the
   * ladder leaves them so until the model is loaded again or they are
   * set without it (a measurement: the ladder moved 32 to 16 at its first request) */
  def setSlots(n: Int, layers: Option[Int] = None, hold: Boolean = false): Either[String, Int] = synchronized {
    while switching do wait(1000)
    val c = current
    if c == null then Left("no model loaded")
    else if !c.mixture then Left(s"${c.name} is not a mixture of experts")
    else if running.nonEmpty then Left(s"${running.size} generation(s) running")
    else if layers.nonEmpty && !c.reslot(n, layers) then Left(s"${c.name} cannot keep hot experts by layers")
    else
      held = hold
      if layers.nonEmpty || c.reslot(n) then snapshot = snapshot.nn.copy(slots = c.slots, layers = c.hotLayers)
      else if c.slots != n then
        val (name, a) = (c.name, c.adapter)
        free()
        current = load(name, Some(n))
        current.nn.use(a)
        snapshot = snapshot.nn.copy(adapter = a)
      changed = System.nanoTime()
      Right(current.nn.slots)
  }

  /** requests being answered now, and those waiting: a job beside them waits until there are none (`Bits`) */
  def runningCount: Int = synchronized(running.size) + (if switching then 1 else 0)

  /** the model loaded now (not a guest), for a job that works on it beside the requests (`PleTrain`) */
  def loadedNow: Either[String, MlxBackend] = synchronized {
    while switching do wait(1000)
    Option(current).toRight("no model loaded")
  }

  /** the router's lean on the hot cache set by hand (0: off), at once — every following decode step; Qwen4 only */
  def setFavour(alpha: Float): Either[String, Float] = synchronized {
    while switching do wait(1000)
    val c = current
    if c == null then Left("no model loaded")
    else if alpha < 0f || alpha > 4f then Left("favour is between 0 (off) and 4")
    else if !c.setFavour(alpha) then Left(s"${c.name} has no router to lean (not Qwen4)")
    else
      snapshot = snapshot.nn.copy(favour = alpha)
      Right(alpha)
  }

  /** the prefix cache: written to disk now, or the memory's copies dropped */
  def prefixes(action: String): Either[String, String] = synchronized {
    val c = current
    if c == null then Left("no model loaded")
    else action match
      case "persist" => Right(s"${c.persist()} written")
      case "clear" => c.clearCache(); Right("memory cleared")
      case other => Left(s"persist or clear, not $other")
  }

  /** a job of this process works on the model, with no request: not idle, so neither unloaded nor fitted under it */
  def working(): Unit = synchronized { used = System.nanoTime() }

  /** the model out of memory, its memory given back — unless a generation runs (`force`: they are closed) */
  def unload(force: Boolean): Either[String, Unit] = synchronized {
    while switching do wait(1000)
    if running.nonEmpty && !force then Left(s"${running.size} generation(s) running")
    else
      running.toVector.foreach(_.abandon())
      freeGuest()
      free()
      Weft.stop(all = true, force = force)
      Right(())
  }

  /** unloaded by itself: nothing asked for `Settings.unloadAfter` minutes (0: never) */
  private val idle = Thread(() =>
    while true do
      Thread.sleep(30000)
      try HeapBack.tick(math.max(used, changed), running.nonEmpty || Weft.busy(HeapBack.every * 1_000_000_000L))
      catch case e: Exception => System.err.println(s"[Warn] the heap not given back: ${e.getMessage}")
      try Learning.ofUser.tick(synchronized(running.isEmpty && !switching) &&
        System.nanoTime() - math.max(used, changed) > 600_000_000_000L)
      catch case e: Exception => System.err.println(s"[Warn] learning by night: ${e.getMessage}")
      // THE KV BUDGET, SHARED: how many gateways are alive; a change (one started or stopped) resizes the snapshots'
      // budget now — alone, the whole configured one (mlx-scala's PrefixCache.trim drops the excess)
      val peers = math.max(1, Peers.live)
      if peers != kvPeers then
        kvPeers = peers
        val c = synchronized { if switching then null else current }
        if c != null then
          try
            val freed = c.nn.setKvPeers(peers)
            System.err.println(f"[Info] KV budget: $peers gateway(s) alive, " +
              f"${Peers.share(c.nn.kvBase, peers) / 1e9}%.1f GB for snapshots" +
              (if freed > 0 then f" (${freed / 1e9}%.1f GB given back)" else ""))
          catch case e: Exception => System.err.println(s"[Warn] KV budget: ${e.getMessage}")
      // a generation whose client is gone (the gateway failed to write to it: its stream never closed) holds the
      // model forever — "1 generation running", no unload, no memory fitting: closed after a minute of silence,
      // unless it is inside a step (a long prompt's prefill takes minutes)
      synchronized {
        val now = System.nanoTime()
        running.filter(silent(_, now)).toVector.foreach { r =>
          System.err.println(s"[Warn] a generation on ${r.model} silent for a minute (its client gone): closed")
          r.abandon()
        }
        notifyAll()
      }
      // a pause: nothing generating for a minute — MLX's buffers kept for reuse given back (a model loaded keeps
      // up to OKAY_MLX_CACHE_GB of them between requests); once a pause
      synchronized {
        if running.isEmpty && !switching && current != null && !trimmed &&
            System.nanoTime() - used > Switching.pause then
          trimmed = true
          val freed = current.nn.trim()
          if freed > (64L << 20) then
            System.err.println(f"[Info] a pause: ${freed / 1e9}%.2f GB of MLX's buffers given back")
          // the conversation's prefixes to disk now, not when the memory forces a reload: a reload, an unload, a crash
          // or a restart then finds them there
          try current.nn.persist()
          catch case e: Exception => System.err.println(s"[Warn] prefixes not written: ${e.getMessage}")
      }
      // KEPT WARM: idle, the model's GPU buffers are read again every OKAY_MLX_WARM_MINUTES (5; 0: never) — the system
      // pages them out after a while idle and the next request read them back itself (prefill 8.75 s, not 0.34). Not a
      // request: the unload clock, the pause and the interactive heartbeat stay as they are. Only at a normal pressure:
      // under pressure it would page a batch job out to page itself in, the two fighting over the same memory
      synchronized {
        val now = System.nanoTime()
        val every = Switching.warmEvery
        if every > 0 && running.isEmpty && !switching && current != null && now - used > every &&
            now - warmedAt > every && Memory.pressure == 1 then
          warmedAt = now
          try
            val took = current.nn.warm()
            Metrics.warms.incrementAndGet(); Metrics.warmMillis.addAndGet((took * 1000).toLong)
            if took > 1.0 then
              Metrics.warmsSlow.incrementAndGet()
              System.err.println(f"[Info] kept warm: $took%.1f s (paged out while idle)")
          catch case e: Exception => System.err.println(s"[Warn] keeping warm: ${e.getMessage}")
      }
      // a generation running beats the heartbeat that tells a batch process a gateway is in use (BigLock)
      if running.nonEmpty then BigLock.beat()
      if current != null then try BigLock.publish(mlx(_root_.mlx.Mlx.activeMemory)) catch case _: Exception => ()
      // the room shrank while requests ran (fitMemory runs only when a request arrives and nothing runs): fitted at
      // the first quiet second, no request needed — 64 hot experts of a 35 GB model on a 36 GB machine leave the room
      // to nobody, and the next two requests page each other (2026-12-04)
      synchronized {
        if running.isEmpty && !switching && current != null && current.nn.mixture &&
            System.nanoTime() - used > Switching.pause then
          try fitMemory() catch case e: Exception => System.err.println(s"[Warn] fitting memory: ${e.getMessage}")
      }
      val after = Option(current).fold(Settings.unloadAfter)(c => Settings.unloadAfter(c.name))
      synchronized {
        val guestAfter = Option(guest).fold(0)(g => Settings.unloadAfter(g.name))
        if guest != null && guestAfter > 0 && !switching && !running.exists(_.onGuest) &&
            System.nanoTime() - guestUsed > guestAfter * 60L * 1000 * 1000 * 1000 then
          System.err.println(s"[Info] nothing asked of the guest ${guest.nn.name} for $guestAfter min: it is unloaded")
          freeGuest()
      }
      if after > 0 && current != null && System.nanoTime() - used > after * 60L * 1000 * 1000 * 1000 then
        synchronized {
          if running.isEmpty && !switching && current != null then
            System.err.println(s"[Info] nothing asked for $after min: the model unloaded")
            val model = current.nn.name
            free()
            // the heap given back too: Scala Native's GC never returns it (a model's load leaves ~0.5 GB), so the
            // service process exits and launchd starts it afresh (~10 MB), with no model — only under launchd
            // — and not while Weft's models (in this process) are generating or were asked lately: the clock above is
            // the gateway's own model's, and every request of a `weft/` model passes it by (2026-12-13: a restart
            // killed four generations of the orchestra; its clients waited them out)
            if Switching.recycles then
              if Weft.busy(after * 60L * 1000 * 1000 * 1000) then
                System.err.println("[Info] not restarting: a Weft model is in use")
              else
                Switching.markIdle(model)
                System.err.println("[Info] restarting afresh to give the memory back")
                System.err.flush()
                System.exit(0)
        }
  , "okay-mlx-idle")
  idle.setDaemon(true)
  idle.start()

  /** the gateway's model and guest, for the memory ceiling */
  private def holders(): Vector[Ceiling.Holder] =
    val busy = running.nonEmpty || switching || loading.nonEmpty
    val s = snapshot
    val c = if s == null then Vector.empty else Vector(Ceiling.Holder("gateway", s.model,
      Models.snapshot(s.model).fold(s.model)(_.toString), s.bytes, System.nanoTime() - used, busy))
    val g = guest
    c ++ (if g == null then Vector.empty else Vector(Ceiling.Holder("guest", g.name,
      Models.snapshot(g.name).fold(g.name)(_.toString), g.bytes, System.nanoTime() - guestUsed, busy)))
  Ceiling.register(() => holders(), h => h.kind == "gateway" && synchronized {
    running.isEmpty && !switching && { free(); true } })

  /** THE STATE, read at once (never waiting for a load or a switch) */
  def state: Switching.State =
    val t = lastTiming
    // read without the lock (a load holds it): a copy taken as it changes is good enough for a view
    val now = try running.toVector catch case _: RuntimeException => Vector.empty
    val going = now.map { r =>
      val (done, total) = r.progress
      Switching.Going(r.model, r.client, r.prompt, r.cached, r.tokens, (System.nanoTime() - r.started) / 1000000L,
        done, total, (System.nanoTime() - r.last) / 1000000L, r.stateBytes,
        if r.tokens == 0 then 0L else (System.nanoTime() - r.first) / 1000000L)
    }
    Switching.State(Option(snapshot), last._1, loading, switching, going,
      // MLX's counter read where we are, not through the MLX thread: a long prefill step (seconds, minutes at depth)
      // held the status — and the panel and the events with it — until it ended
      if loading.nonEmpty || switching then -1L else _root_.mlx.Mlx.activeMemory,
      (System.nanoTime() - used) / 1000000000L, t, waitingCount.get(),
      Option(current).filter(_ => !switching).map(_.cacheStats),
      controls.asScala.toVector.map((c, k) => (c, k.paused, k.priority)).sortBy(_._1),
      try heavyWaiters.toVector.map(w => (w.client, controlOf(w.client).paused))
        catch case _: RuntimeException => Vector.empty,
      Option(current).filter(_ => !switching).fold(0L)(_.hotBytes),
      Option(current).filter(_ => !switching).fold(-1L)(_.weightsBytes))

  /** MEMORY AS IT IS NOW, before a request: a mixture of experts whole under pressure put on its hot experts alone;
   * hot, and memory easy again for ten minutes, whole again — IN PLACE (mlx-scala's reslot: no reload, the prefixes
   * kept), a reload only for a model that cannot — unless the owner set its hot experts. A dense model under
   * pressure: a warning (nothing to keep apart) */
  private def fitMemory(extra: Long = 0L): Unit =
    val c = current.nn
    val p = Memory.pressure
    // the model's own memory counted as its room (a reload frees it first)
    val room = Memory.roomWith(Memory.room, mlx(_root_.mlx.Mlx.activeMemory), c.bytes)
    val tight = p >= 2 || room < c.bytes + c.bytes / 10
    if !c.mixture then
      if tight && !warned then
        System.err.println(f"[Warn] memory: room ${room / 1e9}%.1f GB for ${c.bytes / 1e9}%.1f, pressure $p: " +
          s"${c.name} may page")
      warned = tight
    else if BigLock.coHolders(Models.snapshot(c.name).map(_.toString).getOrElse("")) > 0 && c.slots == 0 then
      settle(30) // (what is read back meanwhile is the two processes', not a sign for `Layered`)
      // beside another process on the same weights: they stay shared, all experts from the mapped pages
    else if held || Settings.expertSlotsSet(c.name).nonEmpty then ()
    else if Models.snapshot(c.name).exists(Memory.layered) then fitLayers(c, extra)
    else
      // use real room (not roomWith) to decide slots — the model's own memory shouldn't count as available
      val realRoom = Memory.room
      // a model whole in memory: its own pages are its room (the free room beside it is small by construction), else a
      // fitting model would be cut to hot experts at the first tick after it loaded
      // what the last generation measured, once: a hot set that pages its own experts decodes at 0.4 tok/s, and the
      // same measurement must not walk the ladder down again at the next tick
      // and only one that ran ALONE: in a batch of four each one's speed is a quarter of the steps (all35, 2026-12-15)
      val judged = lastTiming.filter((t, at) => at > judgedAt && t.tokens >= 8 && !lastConcurrent)
      val speed = judged.map(_._1.decodePerSecond).getOrElse(0.0)
      // minus what the request about to run will hold itself: a 150k-token agent on a whole model paged (the weights
      // and 3.6 GB of KV did not fit beside the apps), the ladder is walked with that room, not the idle machine's
      val seen = math.max(0L, (if c.slots == 0 then room else realRoom) - extra)
      val want = Memory.slotsWanted(c.slots, c.bytes, seen, p, System.nanoTime() - changed, speed,
        free = { val f = Memory.free; if f < 0 then -1L else math.max(0L, f - extra) })
      // used once, moved or not: a middling decode (squeezed by a neighbour) must not hold the model from growing back
      // when the room returns — it only said "not slow, not fast"
      judged.foreach((_, at) => judgedAt = at)
      if want != c.slots then
        // in place when the model can (mlx-scala's reslot: the weights stay mapped, the prefixes and the adapter
        // hold — seconds, not a reload of 20 GB and the cache lost); else reloaded
        val t = System.nanoTime()
        if c.reslot(want) then
          Metrics.slotMoves.incrementAndGet()
          changed = System.nanoTime()
          snapshot = snapshot.nn.copy(slots = c.slots)
          System.err.println(f"[Warn] memory: room ${room / 1e9}%.1f GB (free ${Memory.free / 1e9}%.1f) " +
            f"for ${c.bytes / 1e9}%.1f, pressure $p" +
            (if judged.nonEmpty then f", last decode ${speed}%.1f tok/s" else "") + ": " +
            s"${c.name} " + (if want > 0 then s"on $want hot experts a layer" else "on all its experts") +
            f", in place (${(System.nanoTime() - t) / 1e9}%.1f s): MLX holds " +
            f"${mlx(_root_.mlx.Mlx.activeMemory) / 1e9}%.1f GB")
        else
          System.err.println(f"[Warn] memory: room ${room / 1e9}%.1f GB for ${c.bytes / 1e9}%.1f, pressure $p: " +
            s"${c.name} " + (if want > 0 then s"reloaded with $want hot experts a layer" else "reloaded whole"))
          Metrics.reloads.incrementAndGet()
          val (name, a) = (c.name, c.adapter)
          free()
          current = load(name, Some(want))
          current.nn.use(a)
          snapshot = snapshot.nn.copy(adapter = a)

  private def begin(r: Running): Unit =
    if running.isEmpty then busySince = System.nanoTime()
    running += r
  private def end(r: Running): Unit =
    if running.remove(r) && running.isEmpty then busyNanos += System.nanoTime() - busySince

  /** Qwen4's hot experts moved along the layers (`Layered`), nothing running: by what its work read back from the disk
   * and by the context about to run */
  private def fitLayers(c: MlxBackend, context: Long): Unit =
    val now = System.nanoTime()
    if context > 0 && now - used > 120_000_000_000L then settle(30)   // idle for minutes: its pages are read back once
    val total = Layered.pageins
    val worked = if pageinsThen < 0 || now < settled then 0.0 else busyNanos / 1e9
    val back = if worked > 0 then (total - pageinsThen) / 1e9 / worked else 0.0
    val promptsNow = mlx.timeline.promptNanos
    val reading = (promptsNow - promptsThen) / 1e9
    // work that was mostly prompts is no evidence for copies
    val judged = !Layered.prompts(worked, reading)
    val (busy, read) = if judged then (worked, back) else (0.0, math.min(back, Layered.paging))
    if pageinsThen < 0 || now < settled || worked >= Layered.enough then
      pageinsThen = total; promptsThen = promptsNow; busyNanos = 0L
    if !judged && reading >= Layered.long && back > Layered.paging then settle(30)
    val at = if c.slots == 0 then 0 else if c.hotLayers == 0 then Layered.rungs.last else c.hotLayers
    val least = Layered.forContext(Ceiling.physicalBytes, c.bytes, context)
    val want = Layered.wanted(at, least, read, busy, Memory.pressure, now - changed, quiet)
    if want != at && c.reslot(if want == 0 then 0 else Layered.slots, Some(want)) then
      if want > at then quiet = Layered.nextQuiet(quiet, steppedBack && now - changed < quiet)
      steppedBack = want < at
      changed = System.nanoTime()
      Metrics.slotMoves.incrementAndGet()
      snapshot = snapshot.nn.copy(slots = c.slots, layers = c.hotLayers)
      System.err.println(f"[Info] memory: ${c.name} on copies of its hot experts in $want layers (were $at): " +
        f"$read%.2f GB/s read back over $busy%.1f s of work, pressure ${Memory.pressure}, " +
        f"${context / 1e9}%.1f GB of context coming")

  /** a generation going on: its model and client, its prompt (and how much a cache gave), its tokens so far */
  private final class Waiter(val key: String, val client: String, val batch: Boolean = false):
    @volatile var superseded = false
    val since: Long = System.nanoTime()

  private final class Running(val model: String, val client: String, val onGuest: Boolean = false,
      val heavy: Boolean = false, val key: String = ""):
    val started: Long = System.nanoTime()
    val token: Switching.Token | Null = Switching.token.get
    @volatile var tokens = 0
    @volatile var prompt = -1
    @volatile var cached = 0
    @volatile var last: Long = System.nanoTime()
    /** when its first piece came: its decode runs from there */
    @volatile var first = 0L
    /** inside a step now (a prefill may take minutes): not silent */
    @volatile var inside = false
    /** ran beside another generation at some point: its speed is the batch's, not a sign of paging */
    @volatile var crowded = false
    @volatile var generation: Llm.Generation | Null = null
    def release(): Unit = Switching.this.synchronized {
      end(this)
      // the next answer to the same request begins now: its minute of silence runs from here
      if token != null then running.foreach(o => if o.token eq token then o.last = System.nanoTime())
      if onGuest then guestUsed = System.nanoTime()
      else { used = System.nanoTime(); trimmed = false }
      Switching.this.notifyAll() }
    /** stop its prefill and decode at the next step (its next piece is the end) */
    def cancel(): Unit = generation match
      case c: MlxBackend.Cancellable => c.cancel()
      case _ => ()
    def progress: (Int, Int) = generation match
      case c: MlxBackend.Cancellable => c.progress
      case _ => (0, 0)
    def stateBytes: _root_.mlx.llm.Model.Bytes = generation match
      case c: MlxBackend.Cancellable => c.stateBytes
      case _ => _root_.mlx.llm.Model.Bytes(0L, 0L, 0L)
    def abandon(): Unit =
      val g = generation
      if g != null then g.close()
      end(this)

  /** the model a name asks for (else the one there) held while `f` uses it, as a generation holds it: a guest beside
   * the one loaded when small, the one loaded when a light request would only unload it */
  def using[A](model: Option[String])(f: MlxBackend => A): A =
    val (b, r) = hold(Ask(Vector.empty, model = model), inner = true)
    try f(b) finally r.release()

  def count(ask: Ask): Int =
    if Weft.handles(ask.model) then return Weft.count(ask)
    val (b, _) = hold(ask, reserve = false)
    b.count(ask)

  def start(ask: Ask): Llm.Generation =
    // a model named weft/<repo> runs on Weft, in a process of its own (Weft.scala)
    if Weft.handles(ask.model) then return Weft.start(ask)
    BigLock.beat()
    val (b, r) = hold(ask, inner = Switching.inner.get == java.lang.Boolean.TRUE)
    val g = try b.start(ask) catch case e: Throwable => { r.release(); throw e }
    r.generation = g
    // the client leaving stops it: every answer of the request (n of them: only the last was stopped, the others were
    // written to their ends for nobody), a guest's too; at once if it has left already
    val detach = Option(Switching.token.get).fold(() => ())(_.attach(() => r.cancel()))
    val wrapped: Llm.Generation = new Llm.Generation:
      private val closed = MlxBackend.Once()
      def next(): Option[String] =
        r.last = System.nanoTime()
        r.inside = true
        val piece = try g.next() finally { r.inside = false; r.last = System.nanoTime() }
        if piece.nonEmpty then
          if r.tokens == 0 then r.first = r.last
          r.tokens += 1
          // the prompt's size once its prefill is done (read on this thread, between tokens)
          if r.prompt < 0 then
            try { val t = g.timing; r.prompt = t.promptTokens; r.cached = t.cachedTokens }
            catch case _: Exception => r.prompt = 0
        piece
      def text: String = g.text
      def timing: Timing = g.timing
      def byStop: Boolean = g.byStop
      def close(): Unit = closed {
        try { lastConcurrent = r.crowded; lastTiming = Some((g.timing, System.currentTimeMillis())) }
        catch case _: Exception => ()
        try
          val t = g.timing
          if t.promptTokens > 0 then
            Metrics.finished(Metrics.Done(System.currentTimeMillis(), r.model, r.client, t.promptTokens, t.cachedTokens,
              t.tokens, t.prefillNanos / 1000000, t.decodePerSecond, t.decodeNanos / 1000000))
        catch case _: Exception => ()
        try g.close() finally { detach(); r.release() }
      }
    Option(Switching.token.get).foreach(t => t.onEnd(() => { r.cancel(); wrapped.close() }))
    wrapped

object Switching:
  /** a request's session, as far as a gateway can tell: its client and the head of its conversation (the system prompt
   * and the first message: an agent resends them, and no other session of the agent has the same) */
  def sessionKey(client: String, ask: Ask): String = keyOf(client, ask.messages.take(2).map(_.toString))

  /** THE SAME REQUEST ASKED AGAIN (a client that timed out and retries): the client and ALL it asks. By the session's
   * head alone two agents begun with one task, or an agent and its parallel step, stopped each other; a client that
   * went away is seen by its connection (`Server.watched`), whatever it asks next */
  def requestKey(client: String, ask: Ask): String = keyOf(client, ask.messages.map(_.toString) :+
    ask.copy(messages = Vector.empty[okay.effects.json.Json]).toString)

  private def keyOf(client: String, parts: Vector[String]): String =
    // the WHOLE head, by its SHA-256: a collision would cancel a live generation of another session — a 32-bit hash
    // could collide, and the first 4000 characters did (two opencode sessions' system prompts differ further in:
    // the working directory, the date, the tools)
    val sha = _root_.mlx.Sha256()
    sha.update(parts.mkString("\u0000").getBytes("UTF-8"))
    s"$client:${sha.digest().map(b => f"${b & 0xff}%02x").mkString}"

  /** OKAY_MLX_GUESTS=0: a request for another model always takes the place of the one loaded (no guest beside it) */
  def guestsOff: Boolean = sys.env.get("OKAY_MLX_GUESTS").contains("0")
  /** the room a guest leaves free (OKAY_MLX_GUEST_MARGIN_GB, 2 GB): its weights are mapped, a page cache's worth */
  def guestMargin: Long = Memory.gigabytes("OKAY_MLX_GUEST_MARGIN_GB", 2.0)

  /** OKAY_MLX_LIGHT_STAYS=0: a light request for another model always switches (or is a guest), as before */
  /** A REQUEST'S TOKEN: set on the thread that serves it (`Main`), cancelled when its client is found gone (a heartbeat
   * that cannot write): a request still waiting for the room stops waiting, one still prefilling stops */
  final class Token:
    @volatile var cancelled = false
    private var onCancel: List[() => Unit] = Nil
    def cancel(): Unit =
      val fs = synchronized { cancelled = true; onCancel }
      fs.foreach(_())
    /** `f` when the client leaves (now, if it has): with all those attached before; gives what takes it off again */
    def attach(f: () => Unit): () => Unit =
      val late = synchronized { onCancel ::= f; cancelled }
      if late then f()
      () => synchronized { onCancel = onCancel.filterNot(_ eq f) }
    @volatile private var ends: List[() => Unit] = Nil
    /** to run when the request's thread is done (its generations closed if it left them open: a write to a client
     * gone threw out of the stream, nothing will ask for the next piece) */
    def onEnd(f: () => Unit): Unit = synchronized { ends ::= f }
    def end(): Unit =
      val fs = synchronized { val l = ends; ends = Nil; l }
      fs.foreach(f => try f() catch case _: Throwable => ())
  val token: ThreadLocal[Token] = ThreadLocal()

  def lightStays: Boolean = !sys.env.get("OKAY_MLX_LIGHT_STAYS").contains("0")
  /** a model was used lately: within this (10 minutes) */
  val recent: Long = 10L * 60 * 1000 * 1000 * 1000
  /** the cache's model list is kept this long (a client polls /v1/models; Models.cached walks the whole cache) */
  val modelsKept: Long = 5L * 1000 * 1000 * 1000

  /** a generation with no token asked for this long: its client gone */
  val abandoned: Long = 60L * 1000 * 1000 * 1000
  /** whether a generation is abandoned at `now`: neither it nor its `siblings` (the other answers to the same request:
   * inside a step, the last one's time) has moved for `abandoned` */
  def silent(now: Long, inside: Boolean, last: Long, siblings: Iterator[(Boolean, Long)]): Boolean =
    def still(in: Boolean, at: Long) = !in && now - at > abandoned
    still(inside, last) && siblings.forall(still(_, _))
  /** nothing generating for this long: a pause, MLX's buffers kept for reuse given back */
  val pause: Long = 60L * 1000 * 1000 * 1000
  /** idle, the model kept warm this often (nanoseconds): OKAY_MLX_WARM_MINUTES, 5; 0 never */
  val warmEvery: Long = (sys.env.get("OKAY_MLX_WARM_MINUTES").flatMap(_.toDoubleOption).getOrElse(5.0) * 60e9).toLong
  /** a heavy request waits for the room this long, then starts anyway (OKAY_MLX_GATE_SECONDS, 300) */
  def gateSeconds: Long = sys.env.get("OKAY_MLX_GATE_SECONDS").flatMap(_.toLongOption).getOrElse(300L)

  /** a heavy request that has waited this long (seconds) is given way to by light ones */
  val yieldAfter: Long = 10L
  /** a light request gives way for this long at most (OKAY_MLX_YIELD_SECONDS, 60; 0: never) */
  def yieldSeconds: Long = sys.env.get("OKAY_MLX_YIELD_SECONDS").flatMap(_.toLongOption).getOrElse(60L)
  /** whether a light request waits for the heavy one next in the queue: it has waited long, no heavy one runs (its end
   * is far: light ones go beside it as ever), and it is not a batch job's before a person's */
  def givesWay(waited: Long, waiterBatch: Boolean, lightBatch: Boolean, heavyRuns: Boolean): Boolean =
    waited > yieldAfter * 1000000000L && !heavyRuns && (lightBatch || !waiterBatch)

  /** THE IDLE RESTART: whether this process gives its memory back by exiting after an idle unload — when launchd
   * runs it as the service (it starts it again at once: KeepAlive), or OKAY_MLX_RECYCLE=1; OKAY_MLX_RECYCLE=0 never */
  def recycles: Boolean = sys.env.get("OKAY_MLX_RECYCLE") match
    case Some(v) => v == "1"
    case None => sys.env.get("XPC_SERVICE_NAME").exists(service)

  /** launchd's name of one of the gateways: the stable one's, or another channel's (`…okay-mlx-next`, `-small`) */
  private[mlx] def service(name: String): Boolean =
    name == "io.github.okay-effects.okay-mlx" || name.startsWith("io.github.okay-effects.okay-mlx-")

  /** the mark's file, one per service: two gateways on one machine (:8090 and :8091, both under launchd) must not
   * read and delete each other's */
  private def idleFile: java.nio.file.Path = idleFileFor(java.nio.file.Path.of(sys.props("user.home")),
    sys.env.get("XPC_SERVICE_NAME").filter(_.nonEmpty).getOrElse("okay-mlx"))

  private[mlx] def idleFileFor(home: java.nio.file.Path, service: String): java.nio.file.Path =
    home.resolve(".cache").resolve("okay-mlx")
      .resolve("idle-restart-" + service.filter(c => c.isLetterOrDigit || c == '-' || c == '.'))

  /** the model unloaded for idleness, written before the exit: the next start loads none */
  def markIdle(model: String): Unit =
    try
      java.nio.file.Files.createDirectories(idleFile.getParent)
      java.nio.file.Files.writeString(idleFile, model)
    catch case _: Exception => ()

  /** the model of an idle restart, if this start is one (the mark read and removed: one start only) */
  def afterIdle(): Option[String] =
    try
      if !java.nio.file.Files.exists(idleFile) then None
      else
        val m = java.nio.file.Files.readString(idleFile).trim
        java.nio.file.Files.delete(idleFile)
        Some(m).filter(_.nonEmpty)
    catch case _: Exception => None

  /** the model in memory: its name, adapter, weights' bytes, whether a mixture of experts and its hot experts a
   * layer (0: whole; on `layers` layers, 0: all), when it loaded (ms since the epoch) */
  final case class Loaded(model: String, adapter: Option[String], bytes: Long, mixture: Boolean, slots: Int,
      since: Long, favour: Float = 0f, layers: Int = 0)
  /** `loaded`: none when unloaded; `last`: the model the next request loads by default; `loading`: one loading now;
   * `held`: MLX's active memory (bytes, -1 when the MLX thread is busy); the last generation's timing and when */
  /** the client of the request this thread serves (`Main` sets it from the request's User-Agent): the gateway runs a
   * request on the thread that accepted it */
  val client: ThreadLocal[String] = ThreadLocal()
  /** whether the request this thread serves is a batch job's: its prompt read after interactive ones */
  val batch: ThreadLocal[java.lang.Boolean] = ThreadLocal()
  /** whether what this thread asks is a part of a request already served (`Inside`): it never gives way, the request it
   * belongs to may be what the waiting one waits for */
  val inner: ThreadLocal[java.lang.Boolean] = ThreadLocal()
  /** clients whose requests are batch jobs (OKAY_MLX_BATCH_CLIENTS, comma separated: the product names of their
   * User-Agent, as the log shows them), besides any request saying `X-Okay-Class: batch` */
  val batchClients: Set[String] = sys.env.get("OKAY_MLX_BATCH_CLIENTS").toSeq.flatMap(_.split(',')).map(_.trim)
    .filter(_.nonEmpty).toSet
  def isBatch(client: String, header: Option[String]): Boolean =
    header.exists(_.trim.equalsIgnoreCase("batch")) || batchClients(client.takeWhile(_ != '@'))

  /** a generation going on, as the panel shows it: prompt -1 while its prefill runs; `sinceTokenMs`: how long since it
   * last produced a token (a prefill or a stall) */
  final case class Going(model: String, client: String, prompt: Int, cached: Int, tokens: Int, millis: Long,
      prefillDone: Int = 0, prefillTotal: Int = 0, sinceTokenMs: Long = 0,
      state: _root_.mlx.llm.Model.Bytes = _root_.mlx.llm.Model.Bytes(0L, 0L, 0L), decodeMs: Long = 0L):
    /** of the decode alone: a minute of prefill counted in read as 1 tok/s of a model writing 50 */
    def perSecond: Double = if decodeMs <= 0 then 0 else (tokens - 1) * 1000.0 / decodeMs
    /** the prompt fed: all of it once a token came — its last token is fed by the first step, so the session's own
     * count stays one short, and a generation read as in its prefill to its end */
    def fed: Int = if tokens > 0 then prefillTotal else prefillDone

  final case class State(loaded: Option[Loaded], last: String, loading: Option[String], switching: Boolean,
      going: Vector[Going], held: Long, idleSeconds: Long, lastTiming: Option[(Timing, Long)], waiting: Int = 0,
      cache: Option[MlxBackend.CacheStats] = None, controls: Vector[(String, Boolean, Int)] = Vector.empty,
      waiters: Vector[(String, Boolean)] = Vector.empty, hot: Long = 0L, weights: Long = -1L)
  /** what is said of a client: held, and a priority (0 is none) */
  final case class Control(paused: Boolean = false, priority: Int = 0)
  /** the waiter to go next, oldest first: not held, the highest priority, of those an interactive one before a batch
   * one (`batch`: a queue of a benchmark's requests never holds the room against an agent's), the oldest of those */
  def pick[W](waiters: Seq[W], client: W => String, control: String => Control,
      batch: W => Boolean = (_: W) => false): Option[W] =
    def rank(w: W) = (control(client(w)).priority, if batch(w) then 0 else 1)
    waiters.filterNot(w => control(client(w)).paused).reduceOption((a, b) =>
      if summon[Ordering[(Int, Int)]].gt(rank(b), rank(a)) then b else a)
