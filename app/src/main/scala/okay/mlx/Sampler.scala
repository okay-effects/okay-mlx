package okay.mlx

import okay.effects.json.Json
import scala.collection.mutable

/** THE GATEWAY'S OWN HISTORY: every `period` seconds one sample of the LLM (what `/admin/status` says: generations
 * running and waiting, tokens a second, MLX's memory, the prefix cache) and of the machine (macOS's own tools: CPU
 * user/system/idle, the GPU's device utilization, memory by kind, swap, page-outs a second, the load), kept in a ring
 * of the last `keep` samples and served at `/admin/history`. One shell child a sample (about a second of iostat). A
 * page draws the charts from it; no database, nothing on disk: a restart starts the history over. */
object Sampler:
  val period = 3
  val keep = 1200 // an hour

  final case class Sample(at: Long, values: Vector[(String, Double)])

  private val ring = mutable.ArrayDeque.empty[Sample]
  @volatile private var started = false
  private var lastPageouts = -1.0
  private var lastAt = 0L

  def since(from: Long): Vector[Sample] = ring.synchronized(ring.filter(_.at > from).toVector)

  def json(from: Long): Json = Json.obj("period" -> Json.num(period), "samples" -> Json.Arr(since(from).map(s =>
    Json.obj((("at" -> Json.num(s.at.toDouble)) +: s.values.map((k, v) => k -> Json.num(v)))*))))

  def start(status: () => Json): Unit = if !started then
    started = true
    val t = Thread(() =>
      while true do
        try take(status())
        catch case e: Exception => System.err.println(s"[Warn] sampler: ${e.getMessage}")
        Thread.sleep(period * 1000L - 1100L)) // iostat's own second is in the sample
    t.setDaemon(true); t.setName("sampler"); t.start()

  private def num(j: Json, k: String): Double = j.field(k) match
    case Some(Json.Num(d)) => d.toDouble
    case _ => 0.0

  /** the prompts being read, by client and length, with the tokens read so far */
  private def reading(status: Json): Map[(String, Double), Double] = arr(status, "generations").collect {
    case g if num(g, "prefill_done") < num(g, "prefill_total") =>
      (str(g, "client"), num(g, "prefill_total")) -> num(g, "prefill_done") }.toMap

  /** TOKENS OF PROMPTS READ A SECOND between two samples, `before` (taken at `since`, ms) and `now` (at `at`): of the
   * prompts being read in both, what was added; with none such, of the answers ended between them, whose reading fell
   * between two samples, the tokens read (not the cached) over the time it took. Pure: tested without a model */
  def readRate(before: Json, since: Long, now: Json, at: Long): Double =
    val (was, is) = (reading(before), reading(now))
    val live = is.toVector.flatMap((k, done) => was.get(k).map(d => math.max(0.0, done - d)))
    if live.nonEmpty then live.sum * 1000.0 / math.max(1L, at - since)
    else
      val ended = arr(now, "recent").filter(r => num(r, "at") > since && num(r, "prefill_ms") > 0 &&
        num(r, "prefill_ms") < 2000.0 * period)
      val ms = ended.map(num(_, "prefill_ms")).sum
      if ms == 0 then 0.0
      else ended.map(r => math.max(0.0, num(r, "prompt_tokens") - num(r, "cached_tokens"))).sum * 1000.0 / ms

  private def arr(j: Json, k: String): Vector[Json] =
    j.field(k).collect { case Json.Arr(xs) => xs.toVector }.getOrElse(Vector.empty)
  private def str(j: Json, k: String): String = j.field(k).collect { case Json.Str(s) => s }.getOrElse("")
  private var lastStatus: Option[(Json, Long)] = None

  private def take(status: Json): Unit =
    val at = System.currentTimeMillis()
    val llm = status.field("generations").collect { case Json.Arr(gs) => gs }.getOrElse(Vector.empty)
    val decoding = llm.filter(g => num(g, "prefill_total") == 0 || num(g, "prefill_done") >= num(g, "prefill_total"))
    val prefilling = llm.filterNot(decoding.contains)
    val read = lastStatus.fold(0.0)((was, when) => readRate(was, when, status, at))
    lastStatus = Some((status, at))
    val cache = status.field("prefix_cache").collect { case c @ Json.Obj(_) => c }
    val mine = Vector(
      "llm_running" -> num(status, "running"), "llm_waiting" -> num(status, "waiting"),
      "llm_decode_tps" -> decoding.map(g => num(g, "per_second")).sum,
      "llm_prefill_tps" -> read,
      "llm_prefill_pct" -> (if prefilling.isEmpty then 0.0 else
        prefilling.map(g => 100.0 * num(g, "prefill_done") / math.max(1.0, num(g, "prefill_total"))).max),
      "mlx_active_gb" -> num(status, "mlx_active_bytes") / 1e9,
      "cache_mem_gb" -> cache.map(c => num(c, "memory_bytes") / 1e9).getOrElse(0.0),
      "pressure" -> num(status, "memory_pressure"))
    ring.synchronized {
      ring += Sample(at, mine ++ system(at))
      while ring.size > keep do ring.removeHead()
    }

  private val script =
    "echo SWAP; sysctl -n vm.swapusage; echo VM; vm_stat; echo GPU; " +
    "ioreg -r -d 1 -c IOAccelerator | grep -o '\"Device Utilization %\"=[0-9]*' | head -1; echo CPU; " +
    "iostat -c 2 -w 1 | tail -1"

  /** the machine's numbers from `script`'s output (empty if the child fails) */
  private def system(at: Long): Vector[(String, Double)] =
    try
      val p = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
      val out = String(p.getInputStream.readAllBytes()); p.waitFor()
      parse(out, at)
    catch case _: Exception => Vector.empty

  /** `parse` is pure on the text: tested without a machine */
  def parse(out: String, at: Long): Vector[(String, Double)] =
    val lines = out.linesIterator.toVector
    def after(tag: String) = lines.dropWhile(_ != tag).drop(1)
    val swap = after("SWAP").headOption.getOrElse("")
    def swapMb(key: String) = swap.split("\\s+").sliding(3).collectFirst {
      case a if a(0) == key => a(2).stripSuffix("M").toDoubleOption.getOrElse(0.0) }.getOrElse(0.0)
    val vm = after("VM").takeWhile(_ != "GPU")
    val pageSize = vm.headOption.flatMap(l => "page size of (\\d+)".r.findFirstMatchIn(l).map(_.group(1).toDouble))
      .getOrElse(16384.0)
    def pages(label: String) = vm.collectFirst {
      case l if l.startsWith(label) => l.dropWhile(_ != ':').drop(1).trim.stripSuffix(".").toDoubleOption.getOrElse(0.0)
    }.getOrElse(0.0)
    def gb(label: String) = pages(label) * pageSize / 1e9
    val pageouts = pages("Pageouts")
    val rate = if lastPageouts < 0 || at <= lastAt then 0.0 else math.max(0.0, pageouts - lastPageouts) * 1000.0 / (at - lastAt)
    lastPageouts = pageouts; lastAt = at
    val gpu = after("GPU").headOption.flatMap(l => "=(\\d+)".r.findFirstMatchIn(l).map(_.group(1).toDouble)).getOrElse(0.0)
    val cpu = after("CPU").headOption.map(_.trim.split("\\s+").toVector).getOrElse(Vector.empty)
    val (us, sy, id, load) = if cpu.length >= 7 then
      (cpu(cpu.length - 6).toDoubleOption.getOrElse(0.0), cpu(cpu.length - 5).toDoubleOption.getOrElse(0.0),
        cpu(cpu.length - 4).toDoubleOption.getOrElse(0.0), cpu(cpu.length - 3).toDoubleOption.getOrElse(0.0))
      else (0.0, 0.0, 0.0, 0.0)
    Vector("cpu_user" -> us, "cpu_sys" -> sy, "cpu_idle" -> id, "load1" -> load, "gpu_pct" -> gpu,
      "mem_active_gb" -> gb("Pages active"), "mem_inactive_gb" -> gb("Pages inactive"),
      "mem_wired_gb" -> gb("Pages wired down"), "mem_compressed_gb" -> gb("Pages occupied by compressor"),
      "mem_free_gb" -> gb("Pages free"), "swap_used_gb" -> swapMb("used") / 1000.0,
      "swap_total_gb" -> swapMb("total") / 1000.0, "pageouts_s" -> rate)
