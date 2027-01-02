package okay.mlx

/** HOT EXPERTS ON SOME LAYERS ALONE — Qwen4's ladder (mlx-scala's `reslot(slots, layers)`): 0 layers (every expert read
 * from the mapped file, all ~18 GB of them wanted in memory) to all 40 (each layer's 32 experts copied, its ~0.45 GB
 * of pages free to go, the CPU waited for at every layer). Each layer put on copies gives ~0.4 GB back and costs ~0.7
 * ms a token. Measured on the 36 GB Mac with its usual apps (2026-12-23), a 200-token answer: 0 layers 45 tok/s, 5:
 * 39, 10: 36, 20: 30, 40: 18-20 — and the 40 read MORE from the disk than the 0 (a prompt runs on the mapped file
 * whatever the copies, so with short requests the copies are added to it, not in its place).
 *
 * What moves it is what the machine reads back while the model works (`vm_stat`'s pageins), not the free memory (macOS
 * keeps that near 0: a rule asking for 6 GB free never went back up) nor the room (the model's own pages leave the
 * file cache while the GPU holds them: the rule before stepped down on the model's own weights) */
object Layered:
  val slots = 32
  val rungs: Vector[Int] = Vector(0, 5, 10, 20, 40)
  /** what a layer on copies gives back, bytes: its experts' pages less the copies */
  val layerBytes: Long = 400_000_000L

  /** what the system and the apps have beside the model (OKAY_MLX_APPS_GB, 12) */
  def apps: Long = Memory.gigabytes("OKAY_MLX_APPS_GB", 12.0)
  /** read back faster than this (GB/s) while it works, the model does not fit (OKAY_MLX_PAGING_GBPS, 0.3) */
  def paging: Double = sys.env.get("OKAY_MLX_PAGING_GBPS").flatMap(_.toDoubleOption).getOrElse(0.3)
  /** two easy minutes before a step back to fewer copies; doubled when such a step had to be undone, up to half an
   * hour */
  val easy: Long = 120L * 1000 * 1000 * 1000
  val longest: Long = 1800L * 1000 * 1000 * 1000
  /** work seen before it is judged, seconds */
  val enough = 3.0

  /** whether the work seen was mostly PROMPTS: what it read back says nothing for copies, a prompt runs on the mapped
   * file whatever the copies. A read of 130k tokens (784 s at 1.1 GB/s, 2027-01-02) took the model from 10 layers to
   * 20 and 40, and the short answers after it were written at 4-20 tok/s */
  def prompts(busy: Double, reading: Double): Boolean = reading > busy / 2
  /** prompts read this long and paging, seconds: they pushed the weights out, which come back once (`settle`) */
  val long = 10.0

  private def atLeast(n: Int): Int = rungs.find(_ >= n).getOrElse(rungs.last)
  def more(now: Int): Int = atLeast(now + 1)
  def fewer(now: Int): Int = rungs.takeWhile(_ < now).lastOption.getOrElse(0)

  /** the layers a context of `context` bytes needs on copies: what the machine lacks for it beside the weights and the
   * apps. The context counted once: no copy of it is held while it is read (mlx-scala's `Session.cutLeast`). Twice,
   * as before, it moved the model for 12 contexts of a night (2.1 GB and more) with nothing read back from the disk */
  def forContext(ram: Long, bytes: Long, context: Long, apps: Long = apps): Int =
    val short = bytes + apps + context - ram
    if short <= 0 then 0 else atLeast(math.ceil(short.toDouble / layerBytes).toInt)

  /** the layers on copies wanted: `least` for the context about to run; `read` GB/s over `busy` seconds of work since
   * the last look. Less than `enough` is too little for a step to more copies, but reading fast in it holds the step
   * back: it would be undone at once (2026-12-30: 2.43 GB/s over 2.4 s, back to 0 layers, on 5 again 7 s later) */
  def wanted(now: Int, least: Int, read: Double, busy: Double, pressure: Int, since: Long, quiet: Long = easy): Int =
    val calm = read < paging / 3 || (busy < enough && read <= paging)
    if pressure >= 4 || (busy >= enough && read > paging) then math.max(more(now), least)
    else if now < least then least
    else if since > quiet && pressure < 2 && calm then math.max(fewer(now), least)
    else now

  /** the wait before the next step back, after a step to more copies `since` the last move: doubled when that undoes a
   * step back just made */
  def nextQuiet(quiet: Long, undone: Boolean): Long = if undone then math.min(quiet * 2, longest) else easy

  /** the bytes read back from the disk since the machine started; -1: unknown */
  def pageins: Long =
    try
      val p = ProcessBuilder("/usr/bin/vm_stat").redirectErrorStream(true).start()
      val out = String(p.getInputStream.readAllBytes())
      p.waitFor()
      pageinsFrom(out)
    catch case _: Exception => -1L

  def pageinsFrom(out: String): Long =
    val page = """page size of (\d+) bytes""".r.findFirstMatchIn(out).map(_.group(1).toLong)
    val n = """Pageins:\s+(\d+)""".r.findFirstMatchIn(out).map(_.group(1).toLong)
    page.zip(n).fold(-1L)(_ * _)
